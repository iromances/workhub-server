package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.agent.AgentMemoryMapper.Replay;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.model.agent.AgentMemoryData.*;
import cn.aslight.workhub.service.agent.AgentMemoryFiles.Body;
import cn.aslight.workhub.service.agent.AgentMemorySelector.Source;
import cn.aslight.workhub.service.agent.AgentMemoryStore.*;
import cn.aslight.workhub.service.ops.grading.PatrolGradingSettings;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static cn.aslight.workhub.service.agent.AgentMemoryException.*;
import static cn.aslight.workhub.service.agent.AgentMemoryFiles.*;

/** 执行实例只持有本次投影及暂存区。数据库租约、版本、会话边界始终是授权依据。 */
@Service
public class AgentMemoryRuntime {
    /** 写进降级轮次的指引：没有长期记忆可用，也不要尝试保存。 */
    static final String DEGRADED_NOTICE = "本轮记忆存储不可用：不读取也不保存长期记忆，依据任务材料完成本轮。";
    private static final String STORE_UNAVAILABLE = "MEMORY_STORE_UNAVAILABLE";
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AgentMemoryRuntime.class);
    private final AgentMemoryStore store;
    private final AgentMapper mapper;
    private final AgentMemoryGrants grants;
    private final AgentRunStore runs;
    @Autowired
    private PatrolGradingSettings grading;
    private final Map<String, Turn> running = new ConcurrentHashMap<>();

    public AgentMemoryRuntime(AgentMemoryStore store, AgentMemoryGrants grants, AgentRunStore runs) {
        this.store = store;
        this.mapper = store.mapper;
        this.grants = grants;
        this.runs = runs;
    }

    private record Inputs(Snapshot snapshot, List<Source> sources, List<String> refs, List<String> employees,
                          List<AgentMemoryGrants.Shared> shared) {}

    private Inputs inputs(Context ctx) {
        var employees = new TreeSet<String>();
        employees.add(ctx.agentId());
        var sources = new ArrayList<Source>();
        Snapshot snapshot = null;
        var authorized = grants.active(ctx);
        if (ctx.canRead()) {
            snapshot = store.current(ctx.agentId());
            for (Item item : snapshot.visible(ctx.scope())) {
                sources.add(new Source(item.reference(), item.entry().name(), false, () -> store.body(item)));
            }
            for (var shared : authorized) {
                var grant = shared.grant();
                var item = shared.item();
                employees.add(grant.sourceAgentId());
                String ref = grant.grantId() + "/" + grant.version() + "/" + item.reference();
                sources.add(new Source(ref, item.entry().name(), true, () -> store.body(item)));
            }
        }
        return new Inputs(snapshot, List.copyOf(sources), sources.stream().map(Source::ref).toList(),
                List.copyOf(employees), authorized);
    }

    void requireActiveSources(Context ctx) {
        if (ctx.consumedRefs() == null) throw denied();
        var current = new HashSet<>(inputs(ctx).refs());
        for (var ref : store.json.readTree(ctx.consumedRefs())) {
            if (!current.contains(ref.asText())) throw denied();
        }
    }

    private String boundary(AgentRunEntity run, Context ctx, String policy, Inputs inputs) {
        return hash(store.json.writeValueAsBytes(Arrays.asList(ctx.actorId(), ctx.agentId(), ctx.conversationId(),
                ctx.source(), ctx.sourceRef(), ctx.memoryMode(), ctx.scope(), policy, run.configurationJson(),
                run.providerBindingJson(), inputs.refs())));
    }

    private String policy(AgentToolContext tools, String channel, String guide) {
        var actor = store.access.actor(tools.requestedBy());
        return hash(store.json.writeValueAsBytes(List.of(channel, hash(guide), tools.spec().scopes(),
                new TreeSet<>(actor.permissions()), mapper.findAgent(tools.agentId()).configurationJson())));
    }

    private void live(AgentRunEntity run, AgentToolContext tools) {
        if (run == null || tools.ownerToken() == null || !tools.ownerToken().equals(run.ownerToken())
                || run.toolToken() == null || run.toolToken().isBlank()
                || !tools.runId().equals(run.id()) || !tools.agentId().equals(run.agentId())
                || !tools.requestedBy().equals(run.requestedBy()) || run.leaseUntil() == null
                || !run.leaseUntil().isAfter(store.now())) throw new AgentRunStore.LeaseLost("记忆执行租约失效");
        if (run.cancelRequested() || !"RUNNING".equals(run.status())) throw new AgentRunStore.StopRequested("轮次已停止");
    }

    private static String lease(AgentRunEntity run) { return hash(run.ownerToken() + "\0" + run.toolToken()); }

    private void validate(AgentRunEntity run, AgentToolContext tools, Context ctx, Binding binding) {
        live(run, tools);
        if (ctx == null || AgentMemoryData.Mode.CONTROLLED.equals(ctx.memoryMode())
                || !Objects.equals(run.conversationId(), ctx.conversationId())) throw denied();
        AgentMemoryPolicy.validate(store.access, tools, mapper.findConversation(run.conversationId()),
                mapper.findAgent(tools.agentId()), ctx, binding);
        runs.requireProvider(run);
    }

    Turn open(AgentRunEntity run, AgentToolContext tools, String channel, String guide) {
        try {
            return activate(run, tools, channel, guide);
        } catch (RuntimeException ex) {
            if (storageUnavailable(ex)) storageState(run.id());
            // 激活事务已回滚，不把非法请求材料或授权凭证写进失败记录。
            try {
                store.transaction(() -> {
                    var current = mapper.lockRun(run.id());
                    String reason = failureCode(ex);
                    if (current == null) return null;
                    if (Objects.equals(run.ownerToken(), current.ownerToken())) {
                        String operation = id();
                        runs.recordToolEvent(run.id(), "memory:denied:" + operation, "MEMORY_REJECTED",
                                Map.of("operationId", operation, "runId", run.id(), "generation", 0,
                                        "changedCount", 0, "reasonCode", reason));
                    }
                    store.audit(run.agentId(), "MEMORY_REJECTED", tools.requestedBy(),
                            Map.of("runId", run.id(), "reasonCode", reason));
                    return null;
                });
            } catch (RuntimeException ignored) {
                log.warn("记忆拒绝审计未提交，轮次={}", run.id());
            }
            throw ex;
        }
    }

    private static boolean storageUnavailable(RuntimeException error) {
        return error instanceof AgentMemoryException memory && STORE_UNAVAILABLE.equals(memory.code());
    }

    /** 核验没通过时记一条存储状态：只有固定词和计数，用来区分标识缺失、登记未过期还是清单不符。 */
    private void storageState(String runId) {
        try {
            log.warn("记忆存储核验未通过。runId={}, state={}", runId, store.storageState());
        } catch (RuntimeException ex) {
            log.warn("记忆存储核验未通过。runId={}, state=未取到({})", runId, ex.getClass().getSimpleName());
        }
    }

    private static String failureCode(RuntimeException error) {
        if (error instanceof AgentMemoryException memory) return memory.code();
        if (error instanceof AgentRunStore.LeaseLost) return "LEASE_LOST";
        if (error instanceof AgentRunStore.StopRequested) return "CANCELLED";
        if (error instanceof org.springframework.security.access.AccessDeniedException) return "SCOPE_DENIED";
        return "INVALID_STATE";
    }

    private Turn activate(AgentRunEntity run, AgentToolContext tools, String channel, String guide) {
        Context queued = mapper.memoryContext(run.id());
        Binding binding = mapper.memoryBinding(run.conversationId());
        validate(run, tools, queued, binding);
        if (!"QUEUED".equals(queued.status()) && !("ACTIVE".equals(queued.status())
                && !lease(run).equals(queued.leaseHash()))) throw denied();
        var message = mapper.findMessage(run.conversationId(), run.messageId());
        if (message == null || !run.id().equals(message.runId()) || !"ASSISTANT".equals(message.role())
                || !run.agentId().equals(message.agentId())) throw denied();
        // 存储核验不过时降级为不带记忆执行，只发生在启动这一刻；执行中途失效仍按原规则中止。
        Context effective = queued;
        Inputs inputs;
        try {
            inputs = inputs(queued);
        } catch (AgentMemoryException unavailable) {
            if (!queued.canRead() || !STORE_UNAVAILABLE.equals(unavailable.code())) throw unavailable;
            storageState(run.id());
            effective = queued.withoutMemory();
            inputs = inputs(effective);
            guide = guide + "\n\n" + DEGRADED_NOTICE;
        }
        String policy = policy(tools, channel, guide);
        String boundary = boundary(run, effective, policy, inputs);
        Context last = binding.lastRunId() == null ? null : mapper.memoryContext(binding.lastRunId());
        boolean reuse = last != null && "COMMITTED".equals(last.status())
                && binding.conversationId().equals(last.conversationId())
                && boundary.equals(binding.boundaryHash()) && boundary.equals(last.boundaryHash());
        int from = reuse ? binding.safeFromOrdinal() : Math.max(0, message.ordinal() - 1);
        var ctx = new Context(run.id(), run.conversationId(), run.agentId(), effective.actorId(), effective.source(),
                effective.sourceRef(), effective.memoryMode(), effective.lineCode(), effective.envCode(), boundary,
                store.json.writeValueAsString(inputs.refs()), from, effective.canRead() ? inputs.snapshot().head().generation() : 0,
                "ACTIVE", id(), lease(run));
        boolean degraded = effective != queued;
        var turn = new Turn(tools, ctx, binding, inputs, policy, channel, guide, reuse, degraded);
        store.transaction(() -> {
            turn.lock();
            if (!queued.equals(mapper.memoryContext(run.id())) || mapper.activateMemoryContext(ctx) != 1) throw denied();
            turn.check();
            if (degraded) turn.degraded(queued.memoryMode().name());
            return null;
        });
        return turn;
    }

    private record Staged(String operationId, Body body) {}

    private Turn current(String tool) {
        var run = AgentChatRunLocator.requireRunByToken(mapper, tool);
        var turn = running.get(run.id());
        if (turn == null || !Objects.equals(AgentChatRunLocator.singleTurnToken(), run.toolToken())
                || !lease(run).equals(turn.ctx.leaseHash())) throw denied();
        turn.checkAttempt(run);
        return turn;
    }

    record Output(AgentRunEntity run, Path work) {
        Path resolve(String input) {
            if (input == null || input.isBlank()) throw bad("文件路径不能为空");
            Path path = Path.of(input.strip());
            for (var part : path) if ("..".equals(part.toString())) throw bad("路径不在本轮工位目录内");
            path = path.normalize();
            Path file = (path.startsWith("work") ? work.getParent() : work).resolve(path).normalize();
            if (file.startsWith(work)) {
                for (var part : work.relativize(file)) {
                    if (Set.of("storage", ".memory-store", ".agent-turns", ".workhub", "memory.md")
                            .contains(part.toString().toLowerCase(Locale.ROOT))) throw bad("不能提交内部存储或索引");
                }
            }
            if (!file.startsWith(work) || file.getFileName() == null || "MEMORY.md".equalsIgnoreCase(file.getFileName().toString())) {
                throw bad("路径不在本轮工位目录内");
            }
            try {
                checked(work, file);
                if (!java.nio.file.Files.isRegularFile(file, java.nio.file.LinkOption.NOFOLLOW_LINKS)) throw denied();
                if (!java.nio.file.Files.getFileStore(file).equals(java.nio.file.Files.getFileStore(work))) throw denied();
                return file;
            } catch (java.io.IOException | AgentMemoryException ex) {
                throw bad("只能读取本轮工位目录内的普通文件");
            }
        }

        byte[] read(Path file, int max, String limit) {
            try {
                return AgentMemoryFiles.readLive(work, file, max);
            } catch (AgentMemoryException e) {
                if (e.status() == 400) throw bad("文件超过 " + limit + " 上限");
                throw e;
            }
        }
    }

    Output requireTool(String tool) {
        Turn turn = current(tool);
        return turn.output();
    }

    Map<String, Object> stage(String input, java.util.function.Supplier<Body> body) {
        Turn turn = current(body == null ? "memory_delete" : "memory_save");
        try {
            return turn.stage(name(input), body == null ? null : body.get());
        } catch (AgentMemoryException error) {
            turn.refused(error.code());
            throw error;
        }
    }

    final class Turn implements AutoCloseable {
        private final AgentToolContext tools;
        private volatile Context ctx;
        private final Binding binding;
        private final Inputs inputs;
        private final String policy;
        private final String channel;
        private final String guide;
        private final boolean reuse;
        /** 存储核验不过而降级：本轮按 NONE 执行，记忆工具的写入按存储不可用拒绝。 */
        private final boolean degraded;
        private final Map<String, Staged> staged = new LinkedHashMap<>();
        private AgentMemoryWorkspace workspace;
        private volatile String attempt;
        private boolean committed;
        private String pendingSession;
        private boolean sealed;
        private volatile String rejected;

        Turn(AgentToolContext tools, Context ctx, Binding binding, Inputs inputs, String policy, String channel,
             String guide, boolean reuse, boolean degraded) {
            this.tools = tools;
            this.ctx = ctx;
            this.binding = binding;
            this.inputs = inputs;
            this.policy = policy;
            this.channel = channel;
            this.guide = guide;
            this.reuse = reuse;
            this.degraded = degraded;
        }

        /** 本轮实际使用的指引：降级轮次的指引末尾带一句说明。 */
        String guide() { return guide; }

        private void lock() {
            for (String agentId : inputs.employees()) if (mapper.lockAgent(agentId) == null) throw denied();
            live(mapper.lockRun(ctx.runId()), tools);
        }

        List<Replay> history() {
            return reuse ? mapper.memoryHistory(ctx) : List.of();
        }
        boolean canResume() { return reuse && binding.sessionStore() != null; }
        boolean enabled() { return ctx.canRead(); }
        synchronized boolean hasMaterial() { return !inputs.refs().isEmpty() || !staged.isEmpty(); }
        void reject(String code) { rejected = code; }

        /** 每次请求和工具操作都重新验证当前授权。撤销、到期、换租约或版本变化一律中止。 */
        void check() {
            progress();
            var now = inputs(ctx);
            if (!inputs.refs().equals(now.refs())) {
                concurrentSnapshot(now.snapshot());
                if (!inputs.shared().equals(now.shared())) throw denied();
            }
        }

        /** 流式输出仍逐次检查租约、账号、委派、源修订和到期时间，无需按字符重复解析全库清单。 */
        void progress() {
            try {
                validateProgress();
            } catch (RuntimeException ex) {
                if (storageUnavailable(ex)) storageState(ctx.runId());
                rejected = failureCode(ex);
                throw ex;
            }
        }

        private void validateProgress() {
            var run = mapper.findRun(ctx.runId());
            var current = mapper.memoryBinding(ctx.conversationId());
            validate(run, tools, ctx, current);
            if (!ctx.equals(mapper.memoryContext(ctx.runId())) || !lease(run).equals(ctx.leaseHash())
                    || !binding.equals(current) || !policy.equals(policy(tools, channel, guide))) throw denied();
            for (var shared : inputs.shared()) grants.requireCurrent(shared);
            if (ctx.canRead() && !inputs.snapshot().head().equals(store.head(ctx.agentId()))) {
                concurrentSnapshot(store.current(ctx.agentId()));
            }
        }

        /** 只接受同员工普通会话的并发提交。跨代删除、迁移、管理端修订、授权变化仍拒绝。 */
        private void concurrentSnapshot(Snapshot now) {
            if (!AgentConversationEntity.USER.equals(ctx.source()) || now == null || inputs.snapshot() == null)
                throw conflict("STALE_VERSION");
            String version = now.head().currentVersionId();
            String base = inputs.snapshot().head().currentVersionId();
            for (int count = 0; !Objects.equals(version,base); count++) {
                if (version == null || count >= 100) throw conflict("STALE_VERSION");
                var edit = mapper.memoryVersion(ctx.agentId(),version);
                if (edit == null || !"CHAT".equals(edit.origin()) || edit.runId() == null) throw conflict("STALE_VERSION");
                var other = mapper.memoryContext(edit.runId());
                if (other == null || !AgentConversationEntity.USER.equals(other.source())
                        || !ctx.agentId().equals(other.agentId()) || !"COMMITTED".equals(other.status()))
                    throw conflict("STALE_VERSION");
                version = edit.parentId();
            }
            for (var old : inputs.snapshot().visible(ctx.scope())) {
                if (now.byId(old.entry().entryId()) == null) throw denied();
            }
        }

        String selection(String question, int baseLength) {
            var result = AgentMemorySelector.select(inputs.sources(), question, baseLength);
            check();
            // 可见清单决定是否能续接。真正下发的正文以及可信历史引用另行留痕。
            var refs = new LinkedHashSet<>(result.refs());
            if (reuse) {
                Context last = mapper.memoryContext(binding.lastRunId());
                if (last == null || last.consumedRefs() == null) throw denied();
                for (var ref : store.json.readTree(last.consumedRefs())) refs.add(ref.asText());
            }
            if (!new HashSet<>(inputs.refs()).containsAll(refs)) throw denied();
            var selected = ctx.consumed(store.json.writeValueAsString(refs));
            if (!selected.equals(ctx)) {
                if (mapper.recordConsumedMemory(selected) != 1) throw denied();
                ctx = selected;
            }
            runs.record(ctx.runId(), tools.ownerToken(), "memory:select:" + ctx.executionId(), "MEMORY_SELECTION",
                    Map.of("channel", channel, "generation", ctx.generation(), "candidates", result.candidates(),
                            "selected", result.refs().size(), "characters", result.text().isEmpty() ? 0 : result.text().length() + 2,
                            "reasonCode", result.reason(), "micros", result.micros()));
            return result.text();
        }

        boolean workspace(String cliType, boolean resume) {
            check();
            if (attempt != null || sealed) throw isolation();
            if (workspace != null) workspace.discard();
            staged.clear();
            String token = resume && canResume() ? binding.sessionStore() : null;
            boolean useV3 = grading != null && grading.useV3(tools.spec().scopes());
            workspace = new AgentMemoryWorkspace(store, ctx, guide, cliType, inputs.sources(), token, useV3);
            return !resume || workspace.restoreSession(token);
        }

        Path root() { return workspace.root(); }
        Path socketDirectory() throws java.io.IOException { return workspace.socketDirectory(); }

        /** 技能清单由上层在建本轮目录之前解析好，目录建好之后、启动 CLI 之前写进去。 */
        void skills(List<AgentMemoryWorkspace.Skill> skills) { if (!skills.isEmpty()) workspace.skills(skills); }

        synchronized void started(String attempt) {
            check();
            this.attempt = attempt;
            running.put(ctx.runId(), this);
        }

        synchronized void stopped(boolean confirmed) {
            running.remove(ctx.runId(), this);
            attempt = null;
            sealed |= !confirmed;
        }

        private void checkAttempt(AgentRunEntity run) {
            String active = attempt;
            if (active == null || run == null || run.externalHandle() == null) throw denied();
            var handle = store.json.readTree(run.externalHandle());
            if (!"CLI".equals(handle.path("kind").asText()) || !active.equals(handle.path("key").asText())
                    || !"RUNNING".equals(handle.path("phase").asText())) throw denied();
            check();
        }

        String cliApiKey() { check(); return runs.cliApiKey(ctx.runId()); }

        /** REQ-d3447596：本轮实际使用的密钥来源；未装配解析器时为空，沿用通道原有的密钥。 */
        cn.aslight.workhub.service.ai.ResolvedAiKey aiCredential() { check(); return runs.aiCredential(ctx.runId()); }

        void authorizeRequest() { checkAttempt(mapper.findRun(ctx.runId())); }

        synchronized Output output() {
            lock();
            AgentRunEntity run = mapper.findRun(ctx.runId());
            checkAttempt(run);
            return new Output(run, workspace.work());
        }

        private void refused(String reason) {
            String operation = id();
            store.transaction(() -> {
                var run = mapper.lockRun(ctx.runId());
                if (run == null || !lease(run).equals(ctx.leaseHash())) return null;
                var data = Map.of("operationId", operation, "runId", ctx.runId(), "generation", ctx.generation(),
                        "changedCount", 0, "reasonCode", reason);
                runs.recordToolEvent(ctx.runId(), "memory:refused:" + operation, "MEMORY_REJECTED", data);
                store.audit(ctx.agentId(), "MEMORY_REJECTED", tools.requestedBy(), data);
                return null;
            });
        }

        private synchronized Map<String, Object> stage(String name, Body body) {
            checkAttempt(mapper.findRun(ctx.runId()));
            if (degraded) throw unavailable();
            if (!workspace.writable()) throw denied();
            if (body == null && inputs.snapshot().find(ctx.scope(), name) == null) throw missing();
            Staged op = staged.computeIfAbsent(name, key -> new Staged(id(), body));
            if (!Objects.equals(op.body(), body)) throw conflict("REQUEST_CONFLICT");
            return Map.of("agentId", ctx.agentId(), "name", name, "status", "STAGED", "operationId", op.operationId());
        }

        private Map<String, Body> changes() {
            if (workspace == null) return Map.of();
            Set<String> deleted = new HashSet<>();
            staged.forEach((name, op) -> { if (op.body() == null) deleted.add(name); });
            Map<String, Body> changes = workspace.changes(deleted);
            staged.forEach((name, op) -> {
                if (changes.containsKey(name) && !Objects.equals(changes.get(name), op.body())) {
                    throw conflict("WRITE_CONFLICT");
                }
                changes.put(name, op.body());
            });
            return changes;
        }

        private Candidate prepare(Map<String, Body> changes, Snapshot snapshot) {
            if (changes.isEmpty()) return null;
            if (!workspace.writable()) throw denied();
            var next = new ArrayList<>(snapshot.items());
            changes.forEach((name, body) -> {
                Item old = snapshot.find(ctx.scope(), name);
                if (old != null) next.remove(old);
                if (body != null) next.add(Item.changed(old, ctx.scope(), body, store.now()));
            });
            return store.prepare(snapshot.head(), next, "CHAT", tools.requestedBy(), ctx.runId());
        }

        /** 文件准备不占有数据库锁。指针、授权引用、会话和最后的回复一次提交。 */
        void finish(Runnable finishChat) {
            if (attempt != null || sealed || committed) throw denied();
            check();
            try {
                var changes = changes();
                pendingSession = workspace == null || !changes.isEmpty() ? null : workspace.saveSession();
                // 文件准备在事务外。提交时发现指针前移，只重新合并记忆，不重跑模型或业务动作。
                for (int retry = 0; ; retry++) {
                    if (retry > 10) throw conflict("STALE_VERSION");
                    var current = changes.isEmpty() ? inputs.snapshot() : store.current(ctx.agentId());
                    if (!changes.isEmpty() && !current.head().equals(inputs.snapshot().head())) concurrentSnapshot(current);
                    var merged = new LinkedHashMap<>(changes);
                    merged.keySet().removeIf(name -> !Objects.equals(inputs.snapshot().find(ctx.scope(), name),
                            current.find(ctx.scope(),name)));
                    var candidate = prepare(merged, current);
                    boolean saved = store.transaction(() -> {
                        lock();
                        if (!changes.isEmpty() && !current.head().equals(mapper.lockMemoryHead(ctx.agentId()))) return false;
                        check();
                        long generation = candidate == null ? ctx.generation() : store.publish(candidate,
                                Map.of("operationId", ctx.executionId(), "source", ctx.source(), "scope", scopeKey(ctx.scope()),
                                        "changedCount", merged.size()));
                        if (merged.size() != changes.size()) {
                            runs.recordToolEvent(ctx.runId(), AgentChatControl.PARTIAL, "CHAT_PARTIAL",
                                    Map.of("reason","MEMORY_CONFLICT","notice","另一会话更新了同一条记忆。已保留对方版本，本次冲突内容未写入。"));
                        }
                        Binding next = new Binding(binding.conversationId(), binding.agentId(), binding.lineCode(),
                                binding.envCode(), ctx.runId(), ctx.boundaryHash(), ctx.safeFromOrdinal(), pendingSession, binding.version());
                        if (mapper.updateMemoryBinding(next) != 1
                                || mapper.finishMemoryContext(ctx.runId(), ctx.executionId(), "COMMITTED") != 1) {
                            throw conflict("STALE_VERSION");
                        }
                        event("MEMORY_COMMITTED", generation, merged.size(), "OK");
                        finishChat.run();
                        var completed = mapper.findRun(ctx.runId());
                        if (completed == null || !"COMPLETED".equals(completed.status())) throw conflict("INVALID_STATE");
                        return true;
                    });
                    if (saved) break;
                }
                committed = true;
                AgentMemoryWorkspace.removeSession(store, ctx, binding.sessionStore());
            } catch (RuntimeException ex) {
                rejected = ex instanceof AgentMemoryException memory ? memory.code() : "COMMIT_ABORTED";
                throw ex;
            }
        }

        /** 降级留痕：记下入队时的模式和原因码，不带条目名称或正文。 */
        private void degraded(String mode) {
            event("MEMORY_DEGRADED", ctx.generation(), 0, STORE_UNAVAILABLE);
            store.audit(ctx.agentId(), "MEMORY_DEGRADED", tools.requestedBy(),
                    Map.of("runId", ctx.runId(), "reasonCode", STORE_UNAVAILABLE, "mode", mode));
        }

        private void event(String kind, long generation, int count, String reason) {
            runs.recordToolEvent(ctx.runId(), "memory:" + ctx.executionId(), kind,
                    Map.of("operationId", ctx.executionId(), "runId", ctx.runId(), "generation", generation,
                            "changedCount", count, "reasonCode", reason, "mode", ctx.memoryMode().name(),
                            "operations", staged.values().stream().map(Staged::operationId).toList()));
        }

        @Override
        public void close() {
            running.remove(ctx.runId(), this);
            if (workspace != null && !sealed) workspace.discard();
            if (committed) return;
            if (pendingSession != null) {
                // 提交结果不明时先查当前绑定，不能删除提交成功但回执丢失的原生会话。
                var current = mapper.memoryBinding(ctx.conversationId());
                if (current == null || !pendingSession.equals(current.sessionStore())) {
                    AgentMemoryWorkspace.removeSession(store, ctx, pendingSession);
                }
            }
            store.transaction(() -> {
                var active = mapper.memoryContext(ctx.runId());
                if (active == null || !ctx.executionId().equals(active.executionId()) || "COMMITTED".equals(active.status())) return null;
                String reason = sealed ? "PROCESS_UNCONFIRMED" : "REVOKED".equals(active.status())
                        ? "REVOKED" : Objects.requireNonNullElse(rejected, "ABORTED");
                String kind = "ABORTED".equals(reason) ? "MEMORY_DISCARDED" : "MEMORY_REJECTED";
                mapper.finishMemoryContext(ctx.runId(), ctx.executionId(), "DISCARDED");
                event(kind, ctx.generation(), 0, reason);
                store.audit(ctx.agentId(), kind, tools.requestedBy(), Map.of("runId", ctx.runId(), "reasonCode", reason));
                return null;
            });
        }
    }
}
