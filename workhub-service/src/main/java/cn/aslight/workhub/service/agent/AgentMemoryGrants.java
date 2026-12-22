package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.model.agent.AgentMemoryData.*;
import cn.aslight.workhub.model.agent.AgentMemoryRequests.*;
import cn.aslight.workhub.service.agent.AgentMemoryStore.Item;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

import static cn.aslight.workhub.service.agent.AgentMemoryException.*;
import static cn.aslight.workhub.service.agent.AgentMemoryFiles.*;

/** 授权引用来源条目的修订，不向目标员工复制永久文件。 */
@Service
public class AgentMemoryGrants {
    private final AgentMemoryStore store;

    public AgentMemoryGrants(AgentMemoryStore store) { this.store = store; }

    record Shared(Grant grant, Item item, Head sourceHead) {}

    public record View(String grantId, String kind, String entryId, String entryRevision, String targetAgentId,
                       AgentScope scope, String status, java.time.Instant expiresAt, long grantVersion,
                       String reason, AgentMemoryEntryResponse reviewMaterial) {}

    public GrantReceipt create(String sourceId, Share input, String user) {
        var source = owner(sourceId, user);
        String targetId = input.targetAgentId();
        if (sourceId.equals(targetId)) throw bad("共享目标必须为另一名数字员工");
        checkContent(input.reason());
        var op = store.request(sourceId, user, "SHARE", input.requestKey(), input.expectedGeneration(), input);
        var prior = store.previous(op);
        if (prior != null) {
            var result = receipt(prior);
            requireEligible(grant(sourceId, result.grantId()));
            return result;
        }
        var snapshot = store.current(sourceId);
        if (snapshot.head().generation() != input.expectedGeneration()) throw conflict("STALE_VERSION");
        var item = snapshot.byId(input.entryId());
        if (item == null || !item.entry().entryRevision().equals(input.entryRevision())) throw missing();
        if (!Objects.equals(item.entry().scope(), input.scope())) throw denied();
        boolean personal = "PERSONAL".equals(input.kind());
        if (personal) {
            if (input.scope() != null || !"preference".equals(store.body(item).type())) throw denied();
        } else if (!"KNOWLEDGE".equals(input.kind()) || input.scope() == null || input.expiresAt() == null) {
            throw bad("企业知识需要单一业务范围和有效期");
        }
        var expiry = input.expiresAt() == null ? null : LocalDateTime.ofInstant(input.expiresAt(), ZoneOffset.UTC);
        var grant = new Grant(id(), input.kind(), source.id(), item.entry().entryId(), item.entry().entryRevision(),
                targetId, op.actorId(), input.scope() == null ? null : input.scope().businessLineCode(),
                input.scope() == null ? null : input.scope().environmentCode(), personal ? "ACTIVE" : "PENDING",
                null, expiry, 0, input.reason().strip(), store.now());
        return store.transaction(() -> {
            lockPair(grant);
            owner(sourceId, user);
            var replay = store.previous(op);
            if (replay != null) {
                requireEligible(grant(sourceId, receipt(replay).grantId()));
                return receipt(replay);
            }
            if (!store.head(sourceId).equals(snapshot.head())) throw conflict("STALE_VERSION");
            requireEligible(grant);
            if (store.mapper.outgoingMemoryGrants(sourceId).stream().anyMatch(g ->
                    g.entryRevision().equals(input.entryRevision()) && g.targetAgentId().equals(targetId)
                    && Set.of("ACTIVE", "PENDING").contains(status(g)))) throw conflict("DUPLICATE_GRANT");
            store.mapper.insertMemoryGrant(grant);
            return record(grant, op, grant.status(), 0, user);
        });
    }

    public GrantReceipt decide(String sourceId, String grantId, Decision request, boolean revoke, String user) {
        store.authorize(sourceId, user, null);
        var grant = grant(sourceId, grantId);
        authorizeDecision(grant, revoke, user);
        String action = revoke ? "REVOKE" : "REVIEW";
        var op = store.request(sourceId, user, action, request.requestKey(), request.expectedGrantVersion(),
                List.of(grantId, request));
        checkContent(request.reason());
        return store.transaction(() -> {
            lockPair(grant);
            Grant locked = store.mapper.lockMemoryGrant(grantId);
            if (locked == null) throw missing();
            authorizeDecision(locked, revoke, user);
            var prior = store.previous(op);
            if (prior != null) return receipt(prior);
            if (locked.version() != op.expectedGeneration()) throw conflict("STALE_VERSION");
            if (!"PENDING".equals(status(locked)) && !(revoke && "ACTIVE".equals(status(locked)))) {
                throw conflict("INVALID_STATE");
            }
            String state;
            if (revoke) state = "REVOKED";
            else if ("APPROVE".equals(request.decision())) {
                requireEligible(locked);
                var source = store.current(sourceId).byId(locked.entryId());
                if (!matches(locked, source)) throw conflict("STALE_VERSION");
                store.body(source);
                state = "ACTIVE";
            } else if ("REJECT".equals(request.decision())) state = "REJECTED";
            else throw bad("审核结论须为 APPROVE 或 REJECT");
            Long reviewer = revoke ? locked.reviewerId() : Long.valueOf(op.actorId());
            if (store.mapper.changeMemoryGrant(locked, state, reviewer, request.reason().strip()) != 1) {
                throw conflict("STALE_VERSION");
            }
            if (revoke) store.invalidate(locked);
            return record(locked, op, state, locked.version() + 1, user);
        });
    }

    private void lockPair(Grant grant) {
        for (String id : List.of(grant.sourceAgentId(), grant.targetAgentId()).stream().sorted().toList()) {
            if (store.mapper.lockAgent(id) == null) throw missing();
        }
    }

    private GrantReceipt record(Grant grant, Operation op, String status, long version, String user) {
        var receipt = new GrantReceipt(grant.grantId(), version, status);
        store.complete(op, null, null, status, receipt);
        store.audit(op.agentId(), op.operation(), user, Map.of("grantId", grant.grantId(),
                "targetAgentId", grant.targetAgentId(), "version", version, "status", status,
                "operationId", op.operationId(), "requestKeyHash", op.requestKey(),
                "entryRevision", grant.entryRevision(), "scope", scopeKey(grant.scope())));
        return receipt;
    }

    private GrantReceipt receipt(Operation op) {
        return store.json.readValue(op.resultRef(), GrantReceipt.class);
    }

    private AgentDefinitionEntity owner(String sourceId, String user) {
        var source = store.authorize(sourceId, user, null);
        if (!source.ownerName().equals(user)) throw denied();
        store.access.actor(user).require("agent:task:operate");
        return source;
    }

    private void authorizeDecision(Grant grant, boolean revoke, String user) {
        var source = store.authorize(grant.sourceAgentId(), user, null);
        var actor = store.access.actor(user);
        long actorId = store.access.accountId(user);
        if (revoke) {
            actor.require("agent:task:operate");
            if (grant.ownerId() == actorId && source.ownerName().equals(user)) return;
        }
        if (!"KNOWLEDGE".equals(grant.kind()) || !actor.has("agent:manage") || grant.ownerId() == actorId) throw denied();
        store.access.requireMemoryScope(source, grant.scope());
    }

    private Grant grant(String sourceId, String id) {
        Grant grant = store.mapper.memoryGrant(id);
        if (grant == null || !sourceId.equals(grant.sourceAgentId())) throw missing();
        return grant;
    }

    private String status(Grant grant) {
        if (Set.of("ACTIVE", "PENDING").contains(grant.status()) && grant.expiresAt() != null
                && !grant.expiresAt().isAfter(store.now())) return "EXPIRED";
        return grant.status();
    }

    private void requireEligible(Grant grant) {
        if ("EXPIRED".equals(status(grant))) throw conflict("INVALID_STATE");
        var source = store.mapper.findAgent(grant.sourceAgentId());
        var target = store.mapper.findAgent(grant.targetAgentId());
        if (source == null || target == null || !source.enabled() || !target.enabled()
                || store.access.accountId(source.ownerName()) != grant.ownerId()) throw denied();
        var owner = store.access.actor(source.ownerName());
        owner.require("agent:task:view");
        owner.require("agent:task:operate");
        store.access.requireMemoryScope(source, grant.scope());
        store.access.requireMemoryScope(target, grant.scope());
        if ("PERSONAL".equals(grant.kind())) {
            if (grant.scope() != null || !target.ownerName().equals(source.ownerName())) throw denied();
        } else if (!"KNOWLEDGE".equals(grant.kind()) || grant.scope() == null || grant.expiresAt() == null
                || "ACTIVE".equals(grant.status()) && (grant.reviewerId() == null || grant.reviewerId() == grant.ownerId())) {
            throw denied();
        }
    }

    private static boolean matches(Grant grant, Item item) {
        return item != null && grant.entryId().equals(item.entry().entryId())
                && grant.entryRevision().equals(item.entry().entryRevision())
                && Objects.equals(grant.scope(), item.entry().scope());
    }

    void requireCurrent(Shared shared) {
        var current = store.mapper.memoryGrant(shared.grant().grantId());
        if (!shared.grant().equals(current) || !"ACTIVE".equals(status(current))
                || !shared.sourceHead().equals(store.head(current.sourceAgentId()))) throw denied();
        requireEligible(current);
    }

    List<Shared> active(Context ctx) {
        if (!ctx.canRead()) return List.of();
        var allowed = new ArrayList<Shared>();
        Map<String, AgentMemoryStore.Snapshot> sources = new HashMap<>();
        for (Grant grant : store.mapper.incomingMemoryGrants(ctx.agentId())) {
            if (!"ACTIVE".equals(status(grant)) || !Objects.equals(ctx.scope(), grant.scope())) continue;
            if ("PERSONAL".equals(grant.kind())
                    && (ctx.memoryMode() != Mode.PRIVATE || grant.ownerId() != ctx.actorId())) continue;
            try {
                requireEligible(grant);
            } catch (IllegalArgumentException | org.springframework.security.access.AccessDeniedException invalid) {
                // 当前账号或业务范围失效，旧授权不得进入本轮。正式文件校验错误则中断整轮。
                continue;
            }
            var snapshot = sources.computeIfAbsent(grant.sourceAgentId(), store::current);
            Item item = snapshot.byId(grant.entryId());
            if (matches(grant, item)) allowed.add(new Shared(grant, item, snapshot.head()));
        }
        return List.copyOf(allowed);
    }

    public AgentPage<View> list(String agentId, String state, int page, int pageSize, String user) {
        var source = store.authorize(agentId, user, null);
        var actor = store.access.actor(user);
        long actorId = store.access.accountId(user);
        var visible = store.mapper.outgoingMemoryGrants(agentId).stream()
                .filter(g -> state == null || state.equals(status(g)))
                .filter(g -> visible(source, actor, actorId, g)).toList();
        int size = Math.clamp(pageSize, 1, 100);
        return new AgentPage<>(visible.size(), visible.stream().skip((long) (Math.max(page, 1) - 1) * size)
                .limit(size).map(g -> view(g, false)).toList());
    }

    public View detail(String agentId, String grantId, String user) {
        var source = store.authorize(agentId, user, null);
        var grant = grant(agentId, grantId);
        if (!visible(source, store.access.actor(user), store.access.accountId(user), grant)) throw missing();
        return view(grant, true);
    }

    private boolean visible(AgentDefinitionEntity source, AgentAccessService.Actor actor, long actorId, Grant grant) {
        boolean owner = grant.ownerId() == actorId && actor.name().equals(source.ownerName());
        if (!owner && !("KNOWLEDGE".equals(grant.kind()) && actor.has("agent:manage"))) return false;
        try {
            store.access.requireMemoryScope(source, grant.scope());
            return true;
        } catch (IllegalArgumentException | org.springframework.security.access.AccessDeniedException denied) {
            return false;
        }
    }

    private View view(Grant grant, boolean detail) {
        AgentMemoryEntryResponse material = null;
        String state = status(grant);
        if (detail && "PENDING".equals(state) && "KNOWLEDGE".equals(grant.kind())) {
            requireEligible(grant);
            var item = store.current(grant.sourceAgentId()).byId(grant.entryId());
            if (matches(grant, item)) material = store.response(item);
        }
        return new View(grant.grantId(), grant.kind(), grant.entryId(), grant.entryRevision(),
                grant.targetAgentId(), grant.scope(), state, grant.expiresAt() == null ? null
                : grant.expiresAt().toInstant(ZoneOffset.UTC), grant.version(), grant.reason(), material);
    }
}
