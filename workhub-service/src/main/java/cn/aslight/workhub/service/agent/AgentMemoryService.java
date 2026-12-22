package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.model.agent.AgentMemoryData.*;
import cn.aslight.workhub.model.agent.AgentMemoryRequests.*;
import cn.aslight.workhub.service.agent.AgentMemoryFiles.Body;
import cn.aslight.workhub.service.agent.AgentMemoryStore.*;
import org.springframework.stereotype.Service;

import java.util.*;

import static cn.aslight.workhub.service.agent.AgentMemoryException.*;
import static cn.aslight.workhub.service.agent.AgentMemoryFiles.*;

/** 管理接口、已完成对话的显式保存与内部工具共用版本库。 */
@Service
public class AgentMemoryService {
    private final AgentMemoryStore store;
    private final AgentMapper mapper;
    private final AgentMemoryRuntime runtime;

    public AgentMemoryService(AgentMemoryStore store, AgentMemoryRuntime runtime) {
        this.store = store;
        this.mapper = store.mapper;
        this.runtime = runtime;
    }

    AgentMemoryRuntime runtime() { return runtime; }

    public List<AgentMemoryEntryResponse> list(String agentId, String user) {
        return list(agentId, user, null);
    }

    public List<AgentMemoryEntryResponse> list(String agentId, String user, AgentScope scope) {
        store.authorize(agentId, user, scope);
        return store.current(agentId).visible(scope).stream().map(store::response)
                .sorted(Comparator.comparing(AgentMemoryEntryResponse::name)).toList();
    }

    public record State(long generation, String versionId, String state, List<Summary> entries) {}
    public record Summary(String name, String entryId, String entryRevision, java.time.LocalDateTime updatedAt) {
        static Summary from(Item item) {
            var e = item.entry();
            return new Summary(e.name(), e.entryId(), e.entryRevision(), e.updatedAt());
        }
    }

    public State state(String agentId, String user, AgentScope scope) {
        store.authorize(agentId, user, scope);
        var h = store.head(agentId);
        return new State(h.generation(), h.currentVersionId(), h.state(), "READY".equals(h.state())
                ? store.snapshot(h).visible(scope).stream().map(Summary::from).toList() : List.of());
    }

    public AgentMemoryEntryResponse create(String agentId, AgentMemoryEntryResponse.CreateRequest input, String user) {
        return create(agentId, input, user, null, null, null);
    }

    public AgentMemoryEntryResponse create(String agentId, AgentMemoryEntryResponse.CreateRequest input, String user,
                                           AgentScope scope, Long generation, String requestKey) {
        Body b = new Body(input.name(), input.description(), input.type(), input.content());
        return change(agentId, user, scope, "CREATE", b.name(), b, generation, requestKey);
    }

    public AgentMemoryEntryResponse update(String agentId, String name, AgentMemoryEntryResponse.UpdateRequest input, String user) {
        return update(agentId, name, input, user, null, null, null);
    }

    public AgentMemoryEntryResponse update(String agentId, String name, AgentMemoryEntryResponse.UpdateRequest input,
                                           String user, AgentScope scope, Long generation, String requestKey) {
        Body b = new Body(name, input.description(), input.type(), input.content());
        return change(agentId, user, scope, "UPDATE", b.name(), b, generation, requestKey);
    }

    public void delete(String agentId, String name, String user) {
        delete(agentId, name, user, null, null, null);
    }

    public void delete(String agentId, String name, String user, AgentScope scope, Long generation, String requestKey) {
        change(agentId, user, scope, "DELETE", name(name), null, generation, requestKey);
    }

    private AgentMemoryEntryResponse change(String agentId, String user, AgentScope scope, String action, String name,
                                             Body body, Long generation, String requestKey) {
        store.authorize(agentId, user, scope);
        if (scope != null && (generation == null || requestKey == null)) throw bad("范围写入需要版本和请求键");
        Operation op = requestKey == null ? null : store.request(agentId, user, action, requestKey, generation,
                Arrays.asList(scope, name, body));
        var previous = op == null ? null : store.previous(op);
        if (previous != null) {
            if (body == null) return null;
            var receipt = store.json.readValue(previous.resultRef(), Receipt.class);
            var item = store.current(agentId).byId(receipt.entryId());
            if (item == null || !item.entry().entryRevision().equals(receipt.entryRevision())
                    || !Objects.equals(item.entry().scope(), scope)) throw conflict("STALE_VERSION");
            return store.response(item);
        }
        if (mapper.countActiveRuns(agentId) != 0) throw conflict("ACTIVE_RUN");
        var snapshot = store.current(agentId);
        if (generation != null && generation != snapshot.head().generation()) throw conflict("STALE_VERSION");
        var existing = snapshot.find(scope, name);
        if ("CREATE".equals(action) && existing != null) throw conflict("DUPLICATE_ENTRY");
        if (!"CREATE".equals(action) && existing == null) throw missing();
        Item replacement = body == null ? null : Item.changed(existing, scope, body, store.now());
        persist(snapshot, user, scope, existing, replacement, action, op, () -> {});
        return replacement == null ? null : store.response(replacement);
    }

    private Receipt persist(Snapshot snapshot, String user, AgentScope scope, Item old, Item next,
                            String action, Operation op, Runnable check) {
        String agentId = snapshot.head().agentId();
        var items = new ArrayList<>(snapshot.items());
        if (old != null) items.remove(old);
        if (next != null) items.add(next);
        Candidate candidate = store.prepare(snapshot.head(), items, action, user, null);
        return store.transaction(() -> {
            store.lockIdle(agentId);
            store.authorize(agentId, user, scope);
            check.run();
            var prior = op == null ? null : store.previous(op);
            if (prior != null) return store.json.readValue(prior.resultRef(), Receipt.class);
            var entry = next != null ? next.entry() : Objects.requireNonNull(old).entry();
            String operationId = op == null ? id() : op.operationId();
            long generation = store.publish(candidate, Map.of("operationId", operationId, "source", action,
                    "requestKeyHash", op == null ? "" : op.requestKey(), "scope", scopeKey(scope),
                    "entryId", entry.entryId(), "entryRevision", entry.entryRevision(), "changedCount", 1));
            var receipt = new Receipt(operationId, entry.entryId(), entry.entryRevision(),
                    generation, candidate.version().versionId(), "COMMITTED");
            if (op != null) store.complete(op, receipt.versionId(), null, receipt.status(), receipt);
            return receipt;
        });
    }

    public Receipt saveMessage(String agentId, String conversationId, Save input, String user) {
        AgentScope scope = requireSave(agentId, conversationId, input.messageId(), user);
        var op = store.request(agentId, user, "SAVE_MESSAGE", input.requestKey(), input.expectedGeneration(),
                List.of(conversationId, input));
        var prior = store.previous(op);
        if (prior != null) return store.json.readValue(prior.resultRef(), Receipt.class);
        var snapshot = store.current(agentId);
        if (snapshot.head().generation() != op.expectedGeneration()) throw conflict("STALE_VERSION");
        Body body = new Body(input.name(), input.description(), input.type(), input.content());
        if (snapshot.find(scope, body.name()) != null) throw conflict("DUPLICATE_ENTRY");
        Item item = Item.changed(null, scope, body, store.now());
        return persist(snapshot, user, scope, null, item, "SAVE_MESSAGE", op, () -> {
            if (!Objects.equals(scope, requireSave(agentId, conversationId, input.messageId(), user))) throw denied();
        });
    }

    private AgentScope requireSave(String agentId, String chatId, String messageId, String user) {
        var agent = store.authorize(agentId, user, null);
        store.access.actor(user).require("agent:task:operate");
        var chat = mapper.findConversation(chatId);
        if (!user.equals(agent.ownerName()) || chat == null || !user.equals(chat.createdBy())
                || !agentId.equals(chat.agentId()) || !AgentConversationEntity.USER.equals(chat.source())) throw denied();
        var message = mapper.findMessage(chatId, messageId);
        if (message == null || !"ASSISTANT".equals(message.role()) || message.runId() == null) throw missing();
        var run = mapper.findRun(message.runId());
        var ctx = mapper.memoryContext(message.runId());
        var binding = mapper.memoryBinding(chatId);
        if (run == null || ctx == null || binding == null || !ctx.canRead() || !agentId.equals(ctx.agentId())
                || !chatId.equals(ctx.conversationId()) || !user.equals(run.requestedBy())
                || !messageId.equals(run.messageId()) || !message.agentId().equals(agentId)
                || !Objects.equals(binding.scope(), ctx.scope()) || ctx.actorId() != store.access.accountId(user)
                || !"COMPLETED".equals(run.status()) || !"COMMITTED".equals(ctx.status())) throw denied();
        store.access.requireMemoryScope(agent, ctx.scope());
        runtime.requireActiveSources(ctx);
        return ctx.scope();
    }

    public record Revision(String entryId, String entryRevision, java.time.LocalDateTime updatedAt,
                           String origin, String status) {}
    private record HistoryItem(Item item, Revision revision) {}

    public AgentPage<Revision> history(String agentId, String entryId, int page, int pageSize, String user) {
        int size = Math.clamp(pageSize, 1, 100);
        long start = (long) (Math.max(1, page) - 1) * size;
        var revisions = versions(agentId, entryId, user);
        return new AgentPage<>(revisions.size(), revisions.stream().skip(start).limit(size).map(HistoryItem::revision).toList());
    }

    private List<HistoryItem> versions(String agentId, String entryId, String user) {
        var agent = store.authorize(agentId, user, null);
        var active = store.current(agentId);
        var current = active.byId(entryId);
        String versionId = active.head().currentVersionId();
        var history = new LinkedHashMap<String, HistoryItem>();
        var seen = new HashSet<String>();
        while (versionId != null) {
            if (!seen.add(versionId)) throw unavailable();
            var version = mapper.memoryVersion(agentId, versionId);
            if (version == null) throw unavailable();
            for (var item : store.versionItems(agentId, versionId)) {
                var e = item.entry();
                if (!e.entryId().equals(entryId)) continue;
                store.access.requireMemoryScope(agent, e.scope());
                String status = current != null && item.reference().equals(current.reference()) ? "CURRENT" : "HISTORICAL";
                history.put(e.entryRevision(), new HistoryItem(item,
                        new Revision(entryId, e.entryRevision(), e.updatedAt(), version.origin(), status)));
            }
            versionId = version.parentId();
        }
        if (history.isEmpty()) throw missing();
        return List.copyOf(history.values());
    }

    public Receipt restore(String agentId, String entryId, Restore request, String user) {
        var agent = store.authorize(agentId, user, null);
        if (!user.equals(agent.ownerName())) throw denied();
        store.access.actor(user).require("agent:task:operate");
        checkContent(request.reason());
        Item source = versions(agentId, entryId, user).stream().map(HistoryItem::item)
                .filter(i -> i.entry().entryRevision().equals(request.entryRevision())).findFirst()
                .orElseThrow(AgentMemoryException::missing);
        var op = store.request(agentId, user, "RESTORE", request.requestKey(), request.expectedGeneration(),
                List.of(entryId, request));
        var prior = store.previous(op);
        if (prior != null) return store.json.readValue(prior.resultRef(), Receipt.class);
        var snapshot = store.current(agentId);
        if (snapshot.head().generation() != op.expectedGeneration()) throw conflict("STALE_VERSION");
        var old = snapshot.byId(entryId);
        var scope = source.entry().scope();
        if (old != null && !Objects.equals(scope, old.entry().scope())) throw denied();
        var restored = Item.changed(source, scope, store.body(source), store.now());
        return persist(snapshot, user, scope, old, restored, "RESTORE", op, () -> {
            if (!user.equals(store.authorize(agentId, user, scope).ownerName())) throw denied();
            store.access.actor(user).require("agent:task:operate");
        });
    }

    public Map<String, Object> saveForChatRun(String name, String description, String type, String content) {
        return runtime.stage(name, () -> new Body(name, description, type, content));
    }

    public Map<String, Object> deleteForChatRun(String name) {
        return runtime.stage(name, null);
    }
}
