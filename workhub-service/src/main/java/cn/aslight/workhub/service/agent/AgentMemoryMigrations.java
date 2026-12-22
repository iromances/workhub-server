package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.model.agent.AgentMemoryData.*;
import cn.aslight.workhub.model.agent.AgentMemoryRequests.*;
import cn.aslight.workhub.service.agent.AgentMemoryImport.*;
import cn.aslight.workhub.service.agent.AgentMemoryStore.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import java.nio.file.*;
import java.util.*;

import static cn.aslight.workhub.service.agent.AgentMemoryException.*;
import static cn.aslight.workhub.service.agent.AgentMemoryFiles.*;

/** 管理员盘点与切换，归属人归类。旧文件和每次决定均保留可核对的清单。 */
@Service
public class AgentMemoryMigrations {
    private static final int MAX_PLAN = 32 * 1024 * 1024;
    private static final String PLAN = "MIGRATION_PLAN";
    private final AgentMemoryStore store;
    private final AgentMapper mapper;
    private final AgentMemoryImport legacy;

    @Autowired
    public AgentMemoryMigrations(AgentMemoryStore store, Environment environment) {
        this(store, registered(store.root, Binder.get(environment)
                .bind("workhub.agent.memory-import-roots", Bindable.mapOf(String.class, String.class)).orElse(Map.of())));
    }

    AgentMemoryMigrations(AgentMemoryStore store) {
        this(store, Map.of("LOCAL", store.root));
    }

    /** 仅允许运维预登记的绝对路径。登记本身不创建、不扫描、不写入旧目录。 */
    private static Map<String, Path> registered(Path root, Map<String, String> configured) {
        var sources = new LinkedHashMap<String, Path>();
        sources.put("LOCAL", root.toAbsolutePath().normalize());
        for (var entry : configured.entrySet()) {
            String source = key(entry.getKey().toUpperCase(Locale.ROOT));
            Path path = Path.of(entry.getValue());
            if (Set.of("LOCAL", "CONFIRMED_EMPTY").contains(source) || sources.containsKey(source)
                    || !path.isAbsolute() || path.getParent() == null || !path.equals(path.normalize())
                    || sources.values().stream().anyMatch(p -> p.startsWith(path) || path.startsWith(p))) {
                throw bad("旧工位根必须有独立的标识和绝对路径");
            }
            sources.put(source, path);
        }
        return sources;
    }

    AgentMemoryMigrations(AgentMemoryStore store, Map<String, Path> sources) {
        this.store = store;
        this.mapper = store.mapper;
        this.legacy = new AgentMemoryImport(store, sources);
    }

    private record Plan(String agentId, long generation, String previous, String baseState, Scan scan,
                        Map<String, Classification> decisions, List<String> seen) {}
    private record Archive(String artifact, String digest, Plan plan) {}
    private record Loaded(Operation row, Archive archive, View view) {}
    private record Target(String name, AgentScope scope) {
        String identity() { return scopeKey(scope) + "/" + name.toLowerCase(Locale.ROOT); }
    }

    public record View(String planId, String planHash, Map<String, Integer> counts, List<String> conflicts,
                       List<String> pendingItems, String state, String reasonCode, Result receipt) {}
    public record Pending(String planHash, List<PendingItem> items) {}
    public record PendingItem(String itemId, String name, AgentScope scope, String action, String conflict) {}
    public record Result(String operationId, String state, Map<String, Integer> counts, String versionId,
                         long generation, List<String> conflicts) {}

    private void admin(String agentId, String user) {
        store.access.actor(user).require("agent:manage");
        store.authorize(agentId, user, null);
    }

    private AgentDefinitionEntity owner(String agentId, String user) {
        var agent = store.authorize(agentId, user, null);
        store.access.actor(user).require("agent:task:operate");
        if (!agent.ownerName().equals(user)) throw denied();
        return agent;
    }

    private Path folder(String agentId, String planId) {
        return store.agentDirectory(agentId).resolve("plans").resolve(key(planId));
    }

    private Archive archive(String planId, Plan plan) {
        byte[] data = store.json.writeValueAsBytes(plan);
        if (data.length > MAX_PLAN) throw bad("迁移清单超过上限");
        String artifact = id();
        Path dir = directory(store.root, folder(plan.agentId(), planId));
        write(store.root, dir.resolve(artifact + ".json"), data);
        return new Archive(artifact, hash(data), plan);
    }

    private Loaded load(String agentId, String planId) {
        var row = mapper.memoryOperationById(agentId, planId);
        if (row == null || !PLAN.equals(row.operation())) throw missing();
        View view = store.json.readValue(row.resultRef(), View.class);
        byte[] data = read(store.root, folder(agentId, planId).resolve(key(row.planRef()) + ".json"), MAX_PLAN);
        if (!hash(data).equals(view.planHash()) || !planId.equals(view.planId()) || !row.state().equals(view.state())) {
            throw unavailable();
        }
        var plan = store.json.readValue(data, Plan.class);
        if (!agentId.equals(plan.agentId())) throw denied();
        return new Loaded(row, new Archive(row.planRef(), view.planHash(), plan), view);
    }

    private void update(Loaded loaded, Archive archive, View view) {
        var row = loaded.row();
        var next = new Operation(row.operationId(), row.agentId(), row.actorId(), PLAN, row.requestKey(),
                row.payloadHash(), row.expectedGeneration(), view.state(), view.receipt() == null ? row.versionId()
                : view.receipt().versionId(), archive.artifact(), store.json.writeValueAsString(view), row.createdAt());
        if (mapper.updateMemoryOperation(next) != 1) throw conflict("STALE_VERSION");
    }

    private static void expected(Head head, long generation) {
        if (generation != head.generation()) throw conflict("STALE_VERSION");
    }

    private static void unchanged(Loaded loaded, String digest) {
        if (!loaded.archive().digest().equals(digest)) throw conflict("MIGRATION_CONFLICT");
    }

    private void rescan(Plan plan) {
        if (!plan.scan().equals(legacy.scan(plan.agentId(), plan.scan().sources()))) throw conflict("MIGRATION_CONFLICT");
    }

    public View preview(String agentId, Preview input, String user) {
        admin(agentId, user);
        var op = store.request(agentId, user, "PREVIEW", input.requestKey(), input.expectedGeneration(), input);
        var previous = store.previous(op);
        if (previous != null) return store.json.readValue(previous.resultRef(), View.class);
        Head head = store.head(agentId);
        expected(head, op.expectedGeneration());
        if ("MIGRATING".equals(head.state())) throw conflict("MIGRATION_CONFLICT");
        var scan = legacy.scan(agentId, input.sourceIds());
        Set<String> seen = new TreeSet<>();
        View completed = null;
        for (var prior : mapper.appliedMemoryPlans(agentId)) {
            var loaded = load(agentId, prior.operationId());
            var imported = loaded.archive().plan();
            for (FileRef file : imported.scan().files()) {
                if (target(imported, file) != null) seen.add(file.signature());
            }
            if (completed == null && scan.equals(imported.scan()) && "APPLIED".equals(prior.state())
                    && imported.decisions().values().stream().noneMatch(c -> "KEEP_ISOLATED".equals(c.action()))) {
                completed = loaded.view();
            }
        }
        String planId = id();
        Plan plan = new Plan(agentId, head.generation(), head.currentVersionId(), head.state(), scan, Map.of(), List.copyOf(seen));
        var evidence = completed == null ? archive(planId, plan) : null;
        var view = completed == null ? describe(planId, evidence, store.snapshot(head)) : completed;
        return store.transaction(() -> {
            if (mapper.lockAgent(agentId) == null) throw missing();
            admin(agentId, user);
            var replay = store.previous(op);
            if (replay != null) return store.json.readValue(replay.resultRef(), View.class);
            if (!head.equals(mapper.lockMemoryHead(agentId))) throw conflict("STALE_VERSION");
            if (evidence != null) {
                mapper.insertMemoryOperation(new Operation(planId, agentId, op.actorId(), PLAN, hash(planId),
                        evidence.digest(), head.generation(), view.state(), null, evidence.artifact(),
                        store.json.writeValueAsString(view), store.now()));
            }
            record(op, view.planId(), view.state(), null, view, user);
            return view;
        });
    }

    public View detail(String agentId, String planId, String user) {
        admin(agentId, user);
        return load(agentId, planId).view();
    }

    public Pending pending(String agentId, String planId, String user) {
        var agent = owner(agentId, user);
        var loaded = load(agentId, planId);
        Plan plan = loaded.archive().plan();
        var items = new ArrayList<PendingItem>();
        for (var file : plan.scan().files()) {
            if (file.index() || file.error() != null || plan.seen().contains(file.signature())) continue;
            var decision = plan.decisions().get(file.itemId());
            AgentScope scope = decision == null ? null : decision.scope();
            store.access.requireMemoryScope(agent, scope);
            var problem = loaded.view().conflicts().stream().filter(c -> c.endsWith("/" + file.itemId())).findFirst();
            items.add(new PendingItem(file.itemId(), file.name(), scope, decision == null ? "UNCLASSIFIED" : decision.action(),
                    problem.map(c -> c.substring(0, c.indexOf('/'))).orElse(null)));
        }
        return new Pending(loaded.view().planHash(), items);
    }

    public View classify(String agentId, String planId, Classify input, String user) {
        var agent = owner(agentId, user);
        var op = store.request(agentId, user, "CLASSIFY", input.requestKey(), input.expectedGeneration(), List.of(planId, input));
        var prior = store.previous(op);
        if (prior != null) return store.json.readValue(prior.resultRef(), View.class);
        var loaded = load(agentId, planId);
        unchanged(loaded, input.planHash());
        if (!Set.of("PREVIEWED", "CONFLICT", "READY").contains(loaded.view().state())) throw conflict("INVALID_STATE");
        Plan original = loaded.archive().plan();
        var head = store.head(agentId);
        expected(head, op.expectedGeneration());
        expected(head, original.generation());
        rescan(original);
        var decisions = new TreeMap<>(original.decisions());
        Set<String> allowed = new HashSet<>();
        for (FileRef file : original.scan().files()) {
            if (!file.index() && file.error() == null && !original.seen().contains(file.signature())) allowed.add(file.itemId());
        }
        for (Classification choice : input.decisions()) {
            if (!allowed.remove(choice.itemId())) throw bad("条目不在本清单内或决定重复");
            switch (choice.action()) {
                case "KEEP_ISOLATED", "PRIVATE" -> {
                    if (choice.scope() != null || choice.newName() != null) throw bad("通用或隔离项不能附加业务范围和新名称");
                }
                case "SCOPED" -> {
                    if (choice.scope() == null || choice.newName() != null) throw bad("业务记忆必须归入单一范围");
                }
                case "RENAME" -> name(choice.newName());
                default -> throw bad("未知的归类动作");
            }
            store.access.requireMemoryScope(agent, choice.scope());
            decisions.put(choice.itemId(), choice);
        }
        var next = new Plan(agentId, original.generation(), original.previous(), original.baseState(), original.scan(), decisions, original.seen());
        var evidence = archive(planId, next);
        var view = describe(planId, evidence, store.snapshot(head));
        return store.transaction(() -> {
            mapper.lockAgent(agentId);
            var current = owner(agentId, user);
            for (var choice : decisions.values()) store.access.requireMemoryScope(current, choice.scope());
            var replay = store.previous(op);
            if (replay != null) return store.json.readValue(replay.resultRef(), View.class);
            if (!head.equals(mapper.lockMemoryHead(agentId)) || !loaded.row().equals(mapper.memoryOperationById(agentId, planId))) {
                throw conflict("STALE_VERSION");
            }
            update(loaded, evidence, view);
            record(op, planId, view.state(), null, view, user);
            return view;
        });
    }

    private static Target target(Plan plan, FileRef file) {
        if (file.index() || file.error() != null || plan.seen().contains(file.signature())) return null;
        var c = plan.decisions().get(file.itemId());
        if (c == null || "KEEP_ISOLATED".equals(c.action())) return null;
        return new Target(c.newName() == null ? file.name() : name(c.newName()), c.scope());
    }

    private View describe(String planId, Archive archive, Snapshot baseline) {
        var plan = archive.plan();
        var issues = new LinkedHashSet<>(plan.scan().errors());
        var pending = new ArrayList<String>();
        var names = new HashMap<String, String>();
        var first = new HashMap<String, String>();
        for (Item item : baseline.items()) names.put(item.identity(), item.entry().digest());
        int isolated = 0, duplicates = 0, added = 0;
        for (FileRef file : plan.scan().files()) {
            if (file.index() || file.error() != null) continue;
            if (plan.seen().contains(file.signature())) { duplicates++; continue; }
            var target = target(plan, file);
            String identity;
            if (target == null) {
                if (plan.decisions().containsKey(file.itemId())) { isolated++; continue; }
                pending.add(file.itemId());
                identity = "unknown/" + file.name().toLowerCase(Locale.ROOT);
            } else identity = target.identity();
            String previous = names.putIfAbsent(identity, file.canonicalDigest());
            if (previous == null) {
                first.put(identity, file.itemId());
                if (target != null) added++;
            } else if (previous.equals(file.canonicalDigest())) {
                if (target != null) duplicates++;
            } else {
                if (first.containsKey(identity)) issues.add("NAME_CONFLICT/" + first.get(identity));
                issues.add("NAME_CONFLICT/" + file.itemId());
            }
        }
        String state = !issues.isEmpty() ? "CONFLICT" : pending.isEmpty() ? "READY" : "PREVIEWED";
        var counts = Map.of("files", plan.scan().files().size(), "directories", plan.scan().directories().size(),
                "pending", pending.size(), "isolated", isolated, "duplicates", duplicates, "added", added,
                "rebuildIndexes", plan.scan().missingIndexes(), "conflicts", issues.size());
        return new View(planId, archive.digest(), counts, List.copyOf(issues), pending, state,
                issues.isEmpty() ? null : "MIGRATION_CONFLICT", null);
    }

    private static View state(View view, String next, String reason, Result receipt) {
        return new View(view.planId(), view.planHash(), view.counts(), view.conflicts(),
                view.pendingItems(), next, reason, receipt);
    }

    private void record(Operation op, String planId, String state, String versionId, Object receipt, String user) {
        store.complete(op, versionId, planId, state, receipt);
        store.audit(op.agentId(), op.operation(), user, Map.of("operationId", op.operationId(),
                "planId", planId, "requestKeyHash", op.requestKey(), "generation", op.expectedGeneration(),
                "state", state, "versionId", Objects.toString(versionId, "")));
    }

    private record Reservation(Head frozen, Loaded loaded, Result existing) {}

    private Reservation reserve(String planId, Operation op, String digest, String user, boolean rollback) {
        String agentId = op.agentId();
        var loaded = load(agentId, planId);
        if (!rollback) unchanged(loaded, digest);
        return store.transaction(() -> {
            var agent = store.lockIdle(agentId);
            admin(agentId, user);
            var prior = store.previous(op);
            if (prior != null) return new Reservation(null, null, store.json.readValue(prior.resultRef(), Result.class));
            if (!loaded.row().equals(mapper.memoryOperationById(agentId, planId))) throw conflict("STALE_VERSION");
            var head = mapper.lockMemoryHead(agentId);
            var plan = loaded.archive().plan();
            var view = loaded.view();
            String completed = rollback ? "ROLLED_BACK" : "APPLIED";
            if (completed.equals(view.state())) {
                var result = view.receipt();
                record(op, planId, result.state(), result.versionId(), result, user);
                return new Reservation(null, null, result);
            }
            expected(head, op.expectedGeneration());
            if (!rollback) {
                expected(head, plan.generation());
                if (!Objects.equals(head.currentVersionId(), plan.previous())) throw conflict("STALE_VERSION");
                for (var decision : plan.decisions().values()) store.access.requireMemoryScope(agent, decision.scope());
            }
            String transition = rollback ? "ROLLING_BACK" : "APPLYING";
            boolean reclaim = transition.equals(view.state()) && "MIGRATING".equals(head.state())
                    && !head.updatedAt().plusMinutes(10).isAfter(store.now());
            if (!reclaim && ("MIGRATING".equals(head.state())
                    || !(rollback ? "APPLIED" : "READY").equals(view.state()))) throw conflict("MIGRATION_CONFLICT");
            if (mapper.changeMemoryState(head, "MIGRATING", store.now()) != 1) throw conflict("STALE_VERSION");
            // 处理进程意外退出后，超时重试领取新围栏。旧执行器须同时匹配时间与操作标识才能发布。
            update(loaded, loaded.archive(), state(view, transition, op.operationId(), view.receipt()));
            return new Reservation(mapper.lockMemoryHead(agentId), loaded, null);
        });
    }

    public Result apply(String agentId, String planId, Apply input, String user) {
        admin(agentId, user);
        var op = store.request(agentId, user, "APPLY", input.requestKey(), input.expectedGeneration(), List.of(planId, input));
        var reservation = reserve(planId, op, input.planHash(), user, false);
        if (reservation.existing() != null) return reservation.existing();
        var loaded = reservation.loaded();
        Plan plan = loaded.archive().plan();
        try {
            rescan(plan);
            var baseline = store.snapshot(reservation.frozen());
            if (!"READY".equals(describe(planId, loaded.archive(), baseline).state())) throw conflict("MIGRATION_CONFLICT");
            var backup = legacy.backup(agentId, planId, op.operationId(), plan.scan());
            var merged = new LinkedHashMap<String, Item>();
            for (var item : baseline.items()) merged.put(item.identity(), item);
            Path materialized = directory(store.root, backup.resolve("normalized"));
            for (FileRef file : plan.scan().files()) {
                var target = target(plan, file);
                if (target == null) continue;
                Body body = legacy.body(backup, file);
                if (!body.name().equals(target.name())) {
                    body = new Body(target.name(), body.description(), body.type(), body.content());
                }
                var item = Item.changed(null, target.scope(), body, store.now());
                var existing = merged.get(target.identity());
                if (existing != null) {
                    if (!existing.entry().digest().equals(item.entry().digest())) throw conflict("MIGRATION_CONFLICT");
                    continue;
                }
                // 流式处理旧库。候选持有磁盘引用，不把所有 Markdown 堆在一起。
                Path normalized = materialized.resolve(file.itemId() + ".md");
                write(store.root, normalized, body.markdown(body.name()));
                merged.put(target.identity(), new Item(item.entry(), normalized, null));
            }
            var candidate = store.prepare(reservation.frozen(), merged.values(), "MIGRATE", user, null);
            rescan(plan);
            return publish(op, user, reservation, candidate, "APPLIED");
        } catch (RuntimeException ex) {
            reject(reservation, op, user, ex, false);
            throw ex;
        }
    }

    private void requireFence(Reservation reservation, Operation op) {
        var row = mapper.memoryOperationById(op.agentId(), reservation.loaded().row().operationId());
        if (row == null || !reservation.frozen().equals(mapper.lockMemoryHead(op.agentId()))
                || !op.operationId().equals(store.json.readValue(row.resultRef(), View.class).reasonCode())) {
            throw conflict("STALE_VERSION");
        }
    }

    private Result publish(Operation op, String user, Reservation reservation, Candidate candidate, String next) {
        var loaded = reservation.loaded();
        return store.transaction(() -> {
            var agent = store.lockIdle(op.agentId());
            admin(op.agentId(), user);
            requireFence(reservation, op);
            if ("APPLIED".equals(next)) {
                for (var c : loaded.archive().plan().decisions().values()) store.access.requireMemoryScope(agent, c.scope());
            }
            long generation = store.publish(candidate);
            String version = candidate.version().versionId();
            var result = new Result(op.operationId(), next, loaded.view().counts(), version, generation, List.of());
            update(loaded, loaded.archive(), state(loaded.view(), next, null, result));
            record(op, loaded.view().planId(), next, version, result, user);
            return result;
        });
    }

    public Result rollback(String agentId, String planId, Rollback input, String user) {
        admin(agentId, user);
        checkContent(input.reason());
        var op = store.request(agentId, user, "ROLLBACK", input.requestKey(), input.expectedGeneration(), List.of(planId, input));
        var reservation = reserve(planId, op, null, user, true);
        if (reservation.existing() != null) return reservation.existing();
        try {
            var loaded = reservation.loaded();
            var plan = loaded.archive().plan();
            var current = store.snapshot(reservation.frozen());
            String applied = loaded.view().receipt().versionId();
            String cursor = current.head().currentVersionId();
            var visited = new HashSet<String>();
            while (!Objects.equals(applied, cursor)) {
                var v = cursor == null ? null : mapper.memoryVersion(agentId, cursor);
                if (v == null || !visited.add(cursor) || Set.of("MIGRATE", "ROLLBACK").contains(v.origin())) {
                    throw conflict("ROLLBACK_CONFLICT");
                }
                cursor = v.parentId();
            }
            var version = mapper.memoryVersion(agentId, applied);
            if (version == null || !Objects.equals(version.parentId(), plan.previous())) throw conflict("ROLLBACK_CONFLICT");
            Set<String> baseline = new HashSet<>();
            if (plan.previous() != null) {
                for (var item : store.versionItems(agentId, plan.previous())) baseline.add(item.reference());
            }
            Set<String> imported = new HashSet<>();
            for (var item : store.versionItems(agentId, applied)) imported.add(item.reference());
            if (!imported.containsAll(baseline)) throw conflict("ROLLBACK_CONFLICT");
            // 导入不覆盖原有条目。只去掉此次新增且其后从未修改的修订，保留后续新增、更新和删除。
            imported.removeAll(baseline);
            var keep = current.items().stream().filter(item -> !imported.contains(item.reference())).toList();
            var candidate = store.prepare(reservation.frozen(), keep, "ROLLBACK", user, null);
            return publish(op, user, reservation, candidate, "ROLLED_BACK");
        } catch (RuntimeException ex) {
            reject(reservation, op, user, ex, true);
            throw ex;
        }
    }

    private void reject(Reservation reservation, Operation op, String user, RuntimeException failure, boolean rollback) {
        String reason = failure instanceof AgentMemoryException memory ? memory.code() : "STORAGE_ERROR";
        boolean conflict = "MIGRATION_CONFLICT".equals(reason);
        var loaded = reservation.loaded();
        store.transaction(() -> {
            mapper.lockAgent(op.agentId());
            // 提交已完成但回执丢失或已有新执行器时不得覆盖成功状态。
            if (store.previous(op) != null || !reservation.frozen().equals(mapper.lockMemoryHead(op.agentId()))) return null;
            requireFence(reservation, op);
            String head = rollback ? "BLOCKED" : loaded.archive().plan().baseState();
            if (mapper.changeMemoryState(reservation.frozen(), head, store.now()) != 1) throw conflict("STALE_VERSION");
            String state = conflict ? "CONFLICT" : "BLOCKED";
            update(loaded, loaded.archive(), state(loaded.view(), state, reason, loaded.view().receipt()));
            store.audit(op.agentId(), "MIGRATION_REJECTED", user, Map.of("operationId", op.operationId(),
                    "planId", loaded.view().planId(), "reasonCode", reason, "state", state));
            return null;
        });
    }
}
