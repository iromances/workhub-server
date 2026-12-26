package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.model.agent.AgentMemoryData.*;
import cn.aslight.workhub.service.runtime.HostTools;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionOperations;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.*;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.function.Supplier;

import static cn.aslight.workhub.service.agent.AgentMemoryException.*;
import static cn.aslight.workhub.service.agent.AgentMemoryFiles.*;

/** 一个不可变目录对应一个版本。先在事务外写完，所有读者只认数据库已提交的指针。 */
@Component
public class AgentMemoryStore implements AutoCloseable {
    static final int MAX_MANIFEST = 16 * 1024 * 1024;
    final AgentMapper mapper;
    final AgentAccessService access;
    final ObjectMapper json;
    final Path root;
    private final Clock clock;
    private final AgentMemoryStorageProbe storage;
    private final TransactionOperations transactions;

    @Autowired
    public AgentMemoryStore(AgentMapper mapper, AgentAccessService access, AgentWorkspaceService workspaces,
                            ObjectMapper json, PlatformTransactionManager manager) {
        this(mapper, access, workspaces, json, Clock.systemUTC(), tx(manager));
    }

    private static TransactionOperations tx(PlatformTransactionManager manager) {
        var template = new TransactionTemplate(manager);
        template.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        return template;
    }

    AgentMemoryStore(AgentMapper mapper, AgentAccessService access, AgentWorkspaceService workspaces,
                     ObjectMapper json, Clock clock, TransactionOperations transactions) {
        this.mapper = mapper;
        this.access = access;
        this.json = json;
        this.clock = clock;
        this.root = workspaces.configuredRoot();
        this.storage = new AgentMemoryStorageProbe(mapper, root);
        this.transactions = transactions;
    }

    LocalDateTime now() { return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC); }
    <T> T transaction(Supplier<T> action) { return transactions.execute(status -> action.get()); }

    record Entry(String entryId, String entryRevision, AgentScope scope, String name,
                 String digest, long sizeBytes, LocalDateTime updatedAt) {
        String identity() { return scopeKey(scope) + "/" + name.toLowerCase(Locale.ROOT); }
    }
    record Manifest(List<Entry> entries, Map<String, String> indexes) {}

    /** 只在授权和选取后才读文件正文。pending 仅用于尚未发布的内容。 */
    record Item(Entry entry, Path file, Body pending) {
        static Item changed(Item previous, AgentScope scope, Body body, LocalDateTime now) {
            byte[] data = body.markdown(body.name());
            String id = previous == null ? id() : previous.entry.entryId();
            return new Item(new Entry(id, id(), scope, body.name(), hash(data), data.length, now), null, body);
        }
        String identity() { return entry.identity(); }
        String reference() { return entry.entryId() + "/" + entry.entryRevision(); }
    }

    record Snapshot(Head head, List<Item> items) {
        List<Item> visible(AgentScope scope) {
            return items.stream().filter(i -> Objects.equals(scope, i.entry.scope())).toList();
        }
        Item byId(String id) {
            return items.stream().filter(i -> i.entry.entryId().equals(id)).findFirst().orElse(null);
        }
        Item find(AgentScope scope, String name) {
            return items.stream().filter(i -> Objects.equals(scope, i.entry.scope()) && name.equals(i.entry.name()))
                    .findFirst().orElse(null);
        }
    }
    record Candidate(Head base, String storeId, Version version, List<Item> items) {}

    AgentDefinitionEntity authorize(String agentId, String user, AgentScope scope) {
        var actor = access.actor(user);
        actor.require("agent:task:view");
        var agent = mapper.findAgent(agentId);
        access.requireAgentManage(actor, agent);
        access.requireMemoryScope(agent, scope);
        return agent;
    }

    AgentDefinitionEntity lockIdle(String agentId) {
        var agent = mapper.lockAgent(agentId);
        if (agent == null) throw missing();
        if (mapper.countActiveRuns(agentId) != 0) throw conflict("ACTIVE_RUN");
        return agent;
    }

    Path agentDirectory(String agentId) {
        return checked(root, root.resolve(".memory-store").resolve(key(agentId)));
    }

    private Path versionPath(String agentId, String version) {
        return checked(root, agentDirectory(agentId).resolve("versions").resolve(key(version)));
    }

    Head head(String agentId) {
        var head = mapper.memoryHead(agentId);
        if (head == null) throw unavailable();
        return head;
    }

    Snapshot current(String agentId) {
        var head = head(agentId);
        if (!"READY".equals(head.state())) throw conflict("MIGRATION_CONFLICT");
        return snapshot(head);
    }

    Snapshot snapshot(Head head) {
        if (head.currentVersionId() == null) {
            if (head.generation() != 0 || head.storeId() != null) throw unavailable();
            if (mapper.storageProbe() != null || !mapper.committedMemoryStores().isEmpty()) storeId(false);
            return new Snapshot(head, List.of());
        }
        if (!Objects.equals(storeId(false), head.storeId())) throw unavailable();
        return new Snapshot(head, versionItems(head.agentId(), head.currentVersionId()));
    }

    private String storeId(boolean create) {
        return storage.identity(create);
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 15_000)
    public void renewStorageProbe() { storage.renew(); }

    /** 核验没通过时的存储状态，只含固定词和计数，供服务端日志区分原因。 */
    String storageState() { return storage.state(); }

    /** 只建立新的版本链。旧工位留给管理员盘点和归属人归类，不能据此认定旧库为空或已迁移。 */
    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 30_000)
    public void initializeWindowsMemory() {
        if (HostTools.windows()) initializeIdleAgents();
    }

    void initializeIdleAgents() {
        for (Head head : mapper.idleInitialMemoryHeads()) {
            try {
                initializeIsolated(head);
            } catch (RuntimeException ex) {
                String reason = ex instanceof AgentMemoryException memory ? memory.code() : ex.getClass().getSimpleName();
                org.slf4j.LoggerFactory.getLogger(getClass()).warn(
                        "员工新记忆版本初始化未确认，员工={}，原因码={}", head.agentId(), reason);
            }
        }
    }

    boolean initializeIsolated(Head head) {
        if (!"BLOCKED".equals(head.state()) || head.generation() != 0
                || head.currentVersionId() != null || head.storeId() != null) return false;
        // 存储标识、活锁和正式清单均由原版本库核验。准备期间不占用员工锁。
        var candidate = prepare(head, List.of(), "INITIALIZE_ISOLATED", "system", null);
        Path version = versionPath(head.agentId(), candidate.version().versionId());
        boolean published = transaction(() -> {
            // 定时重试前回收已确认回滚的候选。提交结果不明时保留文件。
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCompletion(int status) {
                    if (status == STATUS_ROLLED_BACK) clean(version);
                }
            });
            // 与入队、迁移预检和创建共享保持相同的锁顺序，锁内重新检查所有资格。
            if (mapper.lockAgent(head.agentId()) == null
                    || !head.equals(mapper.lockIdleInitialMemoryHead(head.agentId()))) return false;
            publish(candidate, Map.of("source", "WINDOWS", "legacyState", "ISOLATED_PENDING_REVIEW"));
            return true;
        });
        if (!published) clean(version);
        return published;
    }

    @jakarta.annotation.PreDestroy
    @Override public void close() { storage.close(); }

    List<Item> versionItems(String agentId, String versionId) {
        var version = mapper.memoryVersion(agentId, versionId);
        if (version == null) throw unavailable();
        return verified(versionPath(agentId, versionId), version);
    }

    private List<Item> verified(Path directory, Version v) {
        byte[] data = read(root, directory.resolve("manifest.json"), MAX_MANIFEST);
        if (!hash(data).equals(v.manifestSha256())) throw unavailable();
        var manifest = json.readValue(data, Manifest.class);
        if (manifest.entries().size() != v.entryCount()) throw unavailable();
        for (var index : manifest.indexes().entrySet()) {
            Path path = directory.resolve(key(index.getKey())).resolve(INDEX);
            if (!hash(read(root, path, MAX_MANIFEST)).equals(index.getValue())) throw unavailable();
        }
        return manifest.entries().stream().map(e -> {
            String scope = scopeKey(e.scope());
            if (!manifest.indexes().containsKey(scope)) throw unavailable();
            return new Item(e, directory.resolve(scope).resolve(name(e.name()) + ".md"), null);
        }).toList();
    }

    Body body(Item item) {
        if (item.pending() != null) return item.pending();
        byte[] data = read(root, item.file(), MAX_FILE);
        if (!hash(data).equals(item.entry.digest())) throw unavailable();
        return parse(item.entry.name(), data);
    }

    AgentMemoryEntryResponse response(Item item) {
        Body b = body(item);
        return new AgentMemoryEntryResponse(b.name(), b.description(), b.type(), b.content(),
                item.entry.sizeBytes(), item.entry.updatedAt());
    }

    Candidate prepare(Head base, Collection<Item> proposed, String action, String actor, String runId) {
        String store = storeId(base.currentVersionId() == null);
        if (base.storeId() != null && !base.storeId().equals(store)) throw unavailable();
        String versionId = id();
        Path dest = versionPath(base.agentId(), versionId);
        Path temporary = directory(root, dest.resolveSibling(".pending-" + versionId));
        var indexes = new TreeMap<String, StringBuilder>();
        var entries = new ArrayList<Entry>();
        var names = new HashSet<String>();
        var ids = new HashSet<String>();
        boolean moved = false;
        try {
            for (var item : proposed.stream().sorted(Comparator.comparing(Item::identity)).toList()) {
                Entry e = item.entry;
                if (!names.add(e.identity()) || !ids.add(e.entryId())) throw conflict("DUPLICATE_ENTRY");
                String group = scopeKey(e.scope());
                StringBuilder index = indexes.computeIfAbsent(group, k -> {
                    directory(root, temporary.resolve(k));
                    return new StringBuilder("# Memory Index\n");
                });
                Body b = body(item);
                byte[] data = b.markdown(e.name());
                if (!hash(data).equals(e.digest())) throw unavailable();
                write(root, temporary.resolve(group).resolve(e.name() + ".md"), data);
                index.append(b.indexLine(e.name()));
                entries.add(e);
            }
            var hashes = new TreeMap<String, String>();
            for (var index : indexes.entrySet()) {
                byte[] data = bytes(index.getValue() + "\n");
                if (data.length > MAX_MANIFEST) throw bad("记忆索引过大");
                write(root, temporary.resolve(index.getKey()).resolve(INDEX), data);
                hashes.put(index.getKey(), hash(data));
            }
            byte[] manifest = json.writeValueAsBytes(new Manifest(entries, hashes));
            if (manifest.length > MAX_MANIFEST) throw bad("记忆清单过大");
            write(root, temporary.resolve("manifest.json"), manifest);
            var version = new Version(versionId, base.agentId(), base.currentVersionId(), hash(manifest),
                    entries.size(), action, actor, runId, now());
            for (Item item : verified(temporary, version)) body(item);
            Files.move(temporary, dest, StandardCopyOption.ATOMIC_MOVE);
            moved = true;
            return new Candidate(base, store, version, verified(dest, version));
        } catch (IOException ex) {
            throw unavailable();
        } finally {
            if (!moved) clean(temporary);
        }
    }

    void clean(Path path) {
        try {
            removeTree(checked(root, path));
        } catch (IOException | RuntimeException ex) {
            org.slf4j.LoggerFactory.getLogger(AgentMemoryStore.class).warn(
                    "Memory cleanup pending. object={}, reason={}", hash(path.toString()), ex.getClass().getSimpleName());
        }
    }

    /** 调用方已锁定员工和必要的轮次，本方法与审计、运行收尾共用提交边界。 */
    long publish(Candidate candidate) {
        return publish(candidate, Map.of());
    }

    long publish(Candidate candidate, Map<String, Object> attributes) {
        var base = candidate.base;
        var current = mapper.lockMemoryHead(base.agentId());
        if (!Objects.equals(current, base)) throw conflict("STALE_VERSION");
        if (!candidate.storeId.equals(storeId(false))) throw unavailable();
        var v = candidate.version;
        mapper.insertMemoryVersion(v);
        var next = new Head(base.agentId(), candidate.storeId, v.versionId(), base.generation(), base.state(), now());
        if (mapper.publishMemory(next) != 1) throw conflict("STALE_VERSION");
        var alive = new HashSet<String>();
        for (Item item : candidate.items) alive.add(item.reference());
        for (var grant : mapper.outgoingMemoryGrants(base.agentId())) {
            if (("PENDING".equals(grant.status()) || "ACTIVE".equals(grant.status()))
                    && !alive.contains(grant.entryId() + "/" + grant.entryRevision())) {
                var locked = mapper.lockMemoryGrant(grant.grantId());
                if (locked != null && ("PENDING".equals(locked.status()) || "ACTIVE".equals(locked.status()))) {
                    if (mapper.changeMemoryGrant(locked, "REVOKED", locked.reviewerId(), "来源修订失效") != 1) {
                        throw conflict("STALE_VERSION");
                    }
                    invalidate(locked);
                    audit(base.agentId(), "REVOKE", v.actor(), Map.of("grantId", locked.grantId(),
                            "grantVersion", locked.version() + 1, "reasonCode", "SOURCE_CHANGED",
                            "versionId", v.versionId()));
                }
            }
        }
        var evidence = new LinkedHashMap<>(attributes);
        evidence.put("versionId", v.versionId());
        evidence.put("parentId", v.parentId());
        evidence.put("previousGeneration", base.generation());
        evidence.put("generation", base.generation() + 1);
        evidence.put("entryCount", v.entryCount());
        if (v.runId() != null) evidence.put("runId", v.runId());
        audit(base.agentId(), v.origin(), v.actor(), evidence);
        return base.generation() + 1;
    }

    void invalidate(Grant grant) { invalidate(mapper, grant); }

    static void invalidate(AgentMapper mapper, Grant grant) {
        for (Context ctx : mapper.activeMemoryContexts(grant.targetAgentId())) {
            if (ctx.consumedRefs() != null && ctx.consumedRefs().contains(grant.grantId())) {
                mapper.finishMemoryContext(ctx.runId(), ctx.executionId(), "REVOKED");
            }
        }
    }

    void audit(String agentId, String action, String actor, Object data) {
        mapper.insertAudit(id(), "MEMORY", agentId, action, actor, json.writeValueAsString(data), now());
    }

    Operation request(String agentId, String user, String action, String requestKey, Long expected, Object payload) {
        if (expected == null || expected < 0 || requestKey == null || requestKey.isBlank() || requestKey.length() > 64) {
            throw bad("需要有效请求键和非负预期版本");
        }
        return new Operation(id(), agentId, access.accountId(user), action, hash(requestKey),
                hash(json.writeValueAsBytes(payload)), expected, "COMMITTED", null, null, null, now());
    }

    Operation previous(Operation op) {
        var previous = mapper.memoryOperation(op.agentId(), op.actorId(), op.operation(), op.requestKey());
        if (previous != null && (!op.payloadHash().equals(previous.payloadHash())
                || op.expectedGeneration() != previous.expectedGeneration())) throw conflict("REQUEST_CONFLICT");
        return previous;
    }

    void complete(Operation op, String versionId, String planId, String state, Object result) {
        mapper.insertMemoryOperation(new Operation(op.operationId(), op.agentId(), op.actorId(), op.operation(),
                op.requestKey(), op.payloadHash(), op.expectedGeneration(), state, versionId, planId,
                json.writeValueAsString(result), now()));
    }
}
