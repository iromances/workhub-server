package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.service.ai.AiCredentialSnapshot;
import cn.aslight.workhub.service.ai.AiKeyResolver;
import cn.aslight.workhub.service.ai.AiProviderConfigService;
import cn.aslight.workhub.service.ai.ResolvedAiKey;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 对话轮次的短事务持久化（REQ-c051a911）：领取、租约、心跳、外部句柄与收尾。数据库锁从不跨越 AI、CLI 或企业工具调用。
 * 每次领取同时签发执行器租约（ownerToken）与本轮工具令牌（toolToken）；令牌只用于定位轮次，不能用于租约操作，随轮次结束失效。
 */
@Service
public class AgentRunStore {
    public static final int LEASE_SECONDS = 60;
    private static final Set<String> END_STATES = Set.of("COMPLETED", "FAILED", "CANCELLED", "WAITING_INPUT", "WAITING_RESOURCE");
    private static final Set<String> EXECUTING = Set.of("RUNNING", "CANCELLING");
    private static final Set<String> ACTIVE = Set.of("RUNNING", "CANCELLING", "WAITING_RESOURCE");
    /** API 调用有超时上限：超过“超时 + 宽限”仍无回执，执行器已失联，调用不会再有结果。 */
    private static final long API_LOST_GRACE_SECONDS = 120;

    private final AgentMapper mapper;
    private final ObjectMapper json;
    private final AgentAccessService access;
    private final AgentToolData data;
    private final AiProviderConfigService providers;
    private final AgentCliProcessProbe probe;
    private final Clock clock;
    private AiKeyResolver aiKeyResolver;
    /** REQ-d3447596：进程内的本轮密钥，解析一次后这一轮内不再变，轮次收尾或回到排队时移除。库里只存来源与版本快照。 */
    private final Map<String, ResolvedAiKey> credentials = new ConcurrentHashMap<>();

    @Autowired
    public AgentRunStore(AgentMapper mapper, ObjectMapper json, AgentAccessService access, AgentToolData data,
                         AiProviderConfigService providers, AgentCliProcessProbe probe) {
        this(mapper, json, access, data, providers, probe, Clock.systemUTC());
    }

    AgentRunStore(AgentMapper mapper, ObjectMapper json, AgentAccessService access, AgentToolData data,
                  AiProviderConfigService providers, AgentCliProcessProbe probe, Clock clock) {
        this.mapper = mapper;
        this.json = json;
        this.access = access;
        this.data = data;
        this.providers = providers;
        this.probe = probe;
        this.clock = clock;
    }

    /** REQ-d3447596：按需装配；未装配（测试与裁剪组装）时三处注入都不生效，行为与本需求之前一致。 */
    @Autowired(required = false)
    public void setAiKeyResolver(AiKeyResolver aiKeyResolver) {
        this.aiKeyResolver = aiKeyResolver;
    }

    /**
     * 同一员工最多同时执行的轮次数，配置 workhub.agent.concurrent-runs-per-employee，默认 5（REQ-d3447596：超过 5 个再排队）。
     * 同一会话、带记忆的轮次与定时任务各自仍然串行，见 AgentMapper#findQueuedRunIds。
     */
    @Value("${workhub.agent.concurrent-runs-per-employee:5}")
    int concurrentRunsPerEmployee = 5;

    /** 领取一个排队轮次；每个员工的并发上限与三处串行规则由查询保证。 */
    @Transactional
    public AgentRunEntity claim() {
        mapper.lockDispatcher();
        var now = now();
        for (String id : mapper.findQueuedRunIds(Math.max(1, concurrentRunsPerEmployee))) {
            var initial = mapper.findRun(id);
            var agent = mapper.lockAgent(initial.agentId());
            var run = mapper.lockRun(id);
            if (agent == null || !agent.enabled() || !"QUEUED".equals(run.status()) || run.ownerToken() != null || run.externalHandle() != null) continue;
            var memory = mapper.memoryHead(agent.id());
            if (memory != null && "MIGRATING".equals(memory.state()) && mapper.memoryContext(id) != null) continue;
            String token = UUID.randomUUID().toString();
            changed(mapper.claimRun(id, token, UUID.randomUUID().toString(), now.plusSeconds(LEASE_SECONDS), now));
            append(id, "claim:" + token, "RUNNING", Map.of("recoveredStepCount", run.stepCount(), "elapsedMillis", run.elapsedMillis()));
            return mapper.findRun(id);
        }
        return null;
    }

    public AgentRunEntity get(String runId) {
        var run = mapper.findRun(runId);
        if (run == null) throw new IllegalArgumentException("对话轮次不存在");
        return run;
    }

    public AgentToolContext context(AgentRunEntity run) {
        return new AgentToolContext(run.id(), run.agentId(), run.requestedBy(), run.ownerToken(),
                json.readValue(run.configurationJson(), AgentConfiguration.class),
                json.readValue(run.specificationJson(), AgentRunSpec.class));
    }

    public List<AgentEventEntity> events(String runId) { return mapper.listEvents(runId); }

    /** 与 finish 共用运行行锁，只在独立短事务中写展示事件。返回后才通知订阅者。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED, timeout = 2)
    public AgentEventEntity recordProgress(String runId, String owner, String attempt, AgentProcessEvent update) {
        var run = owned(mapper.lockRun(runId), owner, true);
        if (attempt != null) requireHandle(run, "CLI", attempt);
        var conversation = mapper.findConversation(run.conversationId());
        if (conversation == null || conversation.isSystem() || !run.agentId().equals(conversation.agentId())) return null;
        var message = mapper.findMessage(run.conversationId(), run.messageId());
        if (message == null || !runId.equals(message.runId()) || !"ASSISTANT".equals(message.role())
                || !run.agentId().equals(message.agentId())) return null;
        var agent = mapper.findAgent(run.agentId());
        if (agent == null || !agent.enabled()) return null;
        access.requireProcessScope(agent, run);
        String prefix = "proc:" + update.stepId() + ":";
        boolean running = "RUNNING".equals(update.status());
        var first = mapper.findEventByKey(runId, prefix + "start");
        if ((running && first != null) || mapper.findEventByKey(runId, prefix + "ok") != null
                || mapper.findEventByKey(runId, prefix + "issue") != null
                || mapper.findEventByKey(runId, prefix + "denied") != null) return null;
        boolean ok = "SUCCEEDED".equals(update.status()) && !("TOOL".equals(update.kind()) && update.truncated());
        String key = prefix + (running ? "start" : ok ? "ok" : "DENIED".equals(update.status()) ? "denied" : "issue");
        if (first != null) {
            update = update.ordered(first.ordinal());
        } else if ("incomplete".equals(update.stepId()) || mapper.processCount(runId) >= AgentProcessEvent.LIMIT) {
            if (mapper.findEventByKey(runId, AgentProcessEvent.INCOMPLETE) != null) return null;
            key = AgentProcessEvent.INCOMPLETE;
            update = AgentProcessEvent.incomplete();
        }
        String payload = json.writeValueAsString(update);
        if (payload.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 4096) {
            throw new IllegalArgumentException("过程摘要过长");
        }
        return insertWithOrdinal(new AgentEventEntity(UUID.randomUUID().toString(), runId, key, 0,
                AgentProcessEvent.KIND, payload, "agent-runtime", now()));
    }

    /** 对话内工具在自身事务内留痕（事件键幂等）：须在工具的事务中调用；同键事件已存在时返回它。 */
    public AgentEventEntity recordToolEvent(String runId, String key, String kind, Object payload) {
        var existing = mapper.findEventByKey(runId, key);
        if (existing != null) return existing;
        return insertWithOrdinal(new AgentEventEntity(UUID.randomUUID().toString(), runId, key, 0,
                kind, json.writeValueAsString(eventPayload(kind, payload)), "agent-runtime", now()));
    }

    /**
     * 按该轮次当前最大的序号加一写入事件。对话活动与对话内工具会同时给同一个轮次留痕，两边各自事务里读到的最大值可能已经过期
     * （事务里的普通读停在开事务时的快照），后插入的撞上 uk_agent_event_order，整笔工具事务回滚：2026-12-20 两次让 submit_report
     * 提交不了。撞上后改用加锁读取最新已提交的序号重试，最多再试两次；数据库只回滚这一条插入语句，事务还能继续用。
     */
    private AgentEventEntity insertWithOrdinal(AgentEventEntity event) {
        for (int attempt = 0; ; attempt++) {
            var next = new AgentEventEntity(event.id(), event.runId(), event.eventKey(),
                    attempt == 0 ? mapper.nextEventOrdinal(event.runId()) : mapper.nextEventOrdinalForUpdate(event.runId()),
                    event.kind(), event.payloadJson(), event.actor(), event.createdAt());
            try {
                mapper.insertEvent(next);
                return next;
            } catch (DuplicateKeyException ex) {
                if (attempt >= 2) throw ex;
            }
        }
    }

    /** 与场景提交共用事务锁，租约变化不能穿过提交边界。 */
    @Transactional
    public AgentToolContext lockActiveContext(String runId, String owner) {
        var run = owned(mapper.lockRun(runId), owner, true);
        access.requireRunAuthorization(context(run));
        requireProvider(run);
        return context(run);
    }

    public AgentToolContext contextForOwner(String runId, String owner) {
        return context(owned(get(runId), owner, false));
    }

    public AgentEventEntity event(String runId, String key) { return mapper.findEventByKey(runId, key); }

    /**
     * 对话内工具（MCP 请求线程，无租约凭据）取运行上下文：轮次须仍在执行，授权与 AI 接入按当前状态复核。
     * 工具调用由 CLI 进程发起，不受执行器租约约束，但轮次结束后令牌即失效，这里再校验一次状态。
     */
    public AgentToolContext toolContext(String runId) {
        var run = mapper.findRun(runId);
        if (run == null || !EXECUTING.contains(run.status())) {
            throw new IllegalArgumentException("当前对话轮次已结束，工具只能在轮次进行中使用");
        }
        access.requireRunAuthorization(context(run));
        requireProvider(run);
        return context(run);
    }

    public void requireActive(String runId, String owner) {
        var run = owned(get(runId), owner, false);
        access.requireRunAuthorization(context(run));
        requireProvider(run);
    }

    /** 仅交给本轮受控出口，不对 CLI 或会话返回接入凭据。REQ-d3447596：本轮解析出个人密钥时用它，其余照旧取接入配置的密钥。 */
    String cliApiKey(String runId) {
        var run = get(runId);
        var credential = aiCredential(runId);
        if (credential != null && credential.overrides()) return credential.key();
        var provider = requireProvider(run);
        if (!"CLI".equals(provider.getChannelType()) || provider.getApiKey() == null) throw AgentMemoryException.isolation();
        return providers.resolveApiKey(provider.getId());
    }

    /**
     * REQ-d3447596：本轮实际使用的密钥来源。第一次要调模型时解析一次（只看员工的类型与归属人，与发起人是谁无关），
     * 把来源、掩码与版本写入 pm_agent_run.ai_credential_json 并记一条事件，这一轮内复用同一把。
     * 失联后回到排队的轮次再次执行时重新解析。未装配解析器时返回空，三处注入都不生效。
     * 返回值里的密钥只在服务端内存与中继进程里使用：不进日志、事件、审计与响应。
     */
    ResolvedAiKey aiCredential(String runId) {
        if (aiKeyResolver == null) return null;
        if (credentials.size() > 512) credentials.clear();
        return credentials.computeIfAbsent(runId, id -> {
            var run = mapper.findRun(id);
            var agent = run == null ? null : mapper.findAgent(run.agentId());
            if (run == null || agent == null) return null;
            var binding = json.readValue(run.providerBindingJson(), AgentProviderBinding.class);
            var provider = providers.getEnabledById(binding.providerConfigId());
            String channel = !"CLI".equalsIgnoreCase(provider.getChannelType()) ? AiKeyResolver.CHANNEL_API
                    : cn.aslight.workhub.service.ai.AiCliType.is(provider, "ZCODE") ? AiKeyResolver.CHANNEL_ZCODE : AiKeyResolver.CHANNEL_CODEX;
            var resolved = aiKeyResolver.resolve(agent, channel);
            mapper.updateAiCredential(id, json.writeValueAsString(AiCredentialSnapshot.of(resolved)));
            append(id, "ai-key:" + UUID.randomUUID(), "AI_KEY_RESOLVED", Map.of("source", resolved.source(),
                    "label", resolved.label(), "version", resolved.version()));
            // ZCode 通道必须有对应密钥：来源 NONE 时让本轮失败，原因按员工类型写进轮次，供聊天页与定时任务排查
            if (ResolvedAiKey.NONE.equals(resolved.source())) {
                throw new IllegalStateException(AgentDefinitionEntity.PLATFORM.equals(agent.agentType())
                        ? "公共 AI 密钥尚未填写，平台数字员工无法执行；管理员在「我的」的公共 AI 密钥区或系统配置里填写后即可使用"
                        : "归属人未登记个人 AI 密钥（AIServer Key），私有数字员工无法执行；归属人在「我的」的 AI 配置里登记后即可使用");
            }
            return resolved;
        });
    }

    public AiProviderConfigEntity requireProvider(AgentRunEntity run) {
        var binding = json.readValue(run.providerBindingJson(), AgentProviderBinding.class);
        var provider = providers.getEnabledById(binding.providerConfigId());
        if (!binding.equals(AgentProviderBinding.from(provider))) throw new IllegalStateException("AI 接入配置已变化，请按新配置重新运行；未切换本次轮次的 AI");
        return provider;
    }

    @Transactional
    public AgentRunEntity heartbeat(String runId, String owner, long elapsedMillis) {
        var run = owned(mapper.lockRun(runId), owner, true);
        changed(mapper.heartbeat(runId, owner, now().plusSeconds(LEASE_SECONDS), Math.max(elapsedMillis, run.elapsedMillis()), now()));
        return mapper.findRun(runId);
    }

    /** 持久化调用意图后才能发出请求；未知回执不会被重启或重试隐式重发。 */
    @Transactional
    public int beginModel(String runId, String owner, Object providerMetadata) {
        var run = owned(mapper.lockRun(runId), owner, false);
        access.requireRunAuthorization(context(run));
        requireNoExternal(run);
        requireProvider(run);
        changed(mapper.incrementStep(runId, owner, now()));
        int step = run.stepCount() + 1;
        String key = "step:" + step;
        changed(mapper.setExternalHandle(runId, owner, json.writeValueAsString(Map.of("kind", "API", "key", key)), now()));
        append(runId, key + ":request", "MODEL_REQUEST", providerMetadata);
        return step;
    }

    @Transactional
    public void endModel(String runId, String owner, int step, Object response) {
        var run = receiptOwner(mapper.lockRun(runId), owner);
        requireHandle(run, "API", "step:" + step);
        appendReceipt(runId, "step:" + step + ":response", "MODEL_RESPONSE", response);
        if (liveReceipt(run)) changed(mapper.setExternalHandle(runId, owner, null, now()));
    }

    @Transactional
    public void record(String runId, String owner, String key, String kind, Object payload) {
        owned(mapper.lockRun(runId), owner, true);
        append(runId, key, kind, payload);
    }

    @Transactional
    public void beginNative(String runId, String owner, String attempt, String host) {
        var run = owned(mapper.lockRun(runId), owner, false);
        requireNoExternal(run);
        access.requireRunAuthorization(context(run));
        requireProvider(run);
        changed(mapper.incrementStep(runId, owner, now()));
        changed(mapper.setExternalHandle(runId, owner, json.writeValueAsString(Map.of("kind", "CLI", "key", attempt, "host", host, "phase", "STARTING")), now()));
        append(runId, attempt + ":request", "CLI_REQUEST", Map.of("providerConfigId", context(run).configuration().providerConfigId(), "model", context(run).configuration().model()));
    }

    @Transactional
    public void nativeStarted(String runId, String owner, String attempt, long pid, String startedAt) {
        var run = owned(mapper.lockRun(runId), owner, true);
        requireHandle(run, "CLI", attempt);
        var handle = (tools.jackson.databind.node.ObjectNode) json.readTree(run.externalHandle());
        handle.put("phase", "RUNNING").put("pid", pid).put("startedAt", startedAt);
        changed(mapper.setExternalHandle(runId, owner, json.writeValueAsString(handle), now()));
        append(runId, attempt + ":started", "CLI_STARTED", Map.of("pid", pid, "startedAt", startedAt));
    }

    /** 本机已确认整个进程树停止才登记；活动企业工具需独立回执，不能因进程退出清除。 */
    @Transactional
    public void endNative(String runId, String owner, String attempt, Object receipt) {
        var run = receiptOwner(mapper.lockRun(runId), owner);
        requireHandle(run, "CLI", attempt);
        if (!json.valueToTree(receipt).path("processTreeStopped").asBoolean()) throw new IllegalArgumentException("缺少 CLI 进程树已停止的确认，不能解除外部句柄");
        appendReceipt(runId, attempt + ":result", "CLI_RESULT", receipt);
        if (liveReceipt(run)) changed(mapper.setExternalHandle(runId, owner, null, now()));
    }

    /** 失败、取消、等待输入与资源不可用的收尾；对话回复完成只走 {@link #finishChat}。 */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void finish(String runId, String owner, String status, String result, String error) {
        if ("COMPLETED".equals(status) || !END_STATES.contains(status)) throw new IllegalArgumentException("不支持的结束状态");
        var run = owned(mapper.lockRun(runId), owner, true);
        requireNoExternal(run);
        String actual = run.cancelRequested() ? "CANCELLED" : status;
        String safeResult = result == null ? null : data.sanitizeReport(result).asText();
        String safeError = error == null ? null : data.sanitize(error).asText();
        var block = mapper.findEventByKey(runId, AgentChatControl.BLOCK);
        if (block != null) {
            actual = "FAILED";
            safeError = json.readTree(block.payloadJson()).path("notice").asText("访问校验未通过");
        }
        long elapsed = elapsedSinceClaim(run, owner);
        if (safeError != null && safeError.length() > 2000) safeError = safeError.substring(0, 2000);
        if (run.stepCount() > 0) append(runId, "step:" + run.stepCount() + ":handled", "STEP_COMPLETED", Map.of("status", actual));
        append(runId, "finish:" + owner, actual, Map.of("result", safeResult == null ? "" : safeResult, "reason", safeError == null ? "" : safeError));
        changed(mapper.finishRun(runId, owner, actual, safeResult, safeError, elapsed, now()));
        credentials.remove(runId);
    }

    /**
     * 对话轮次成功收尾——员工消息内容落库（经 data.sanitize 脱敏）、本轮交付物挂接消息、会话回填原生会话标识/通道/
     * 配置版本与最近活动时间、运行置 COMPLETED 并写 finish 事件。
     * 失败/取消/超时仍走 {@link #finish} 的对应状态。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void finishChat(String runId, String owner, String text, String nativeSessionId, String cliType, String usageJson) {
        var run = owned(mapper.lockRun(runId), owner, true);
        requireNoExternal(run);
        if (run.cancelRequested()) {
            // 竞态下收到停止请求：按取消收尾，回复不落员工消息（前端可重发）。
            finish(runId, owner, "CANCELLED", null, null);
            return;
        }
        String safeText = data.sanitize(text).asText();
        if (safeText == null || safeText.isBlank()) throw new IllegalArgumentException("对话回复为空，不能标记完成");
        if (run.messageId() == null || run.conversationId() == null) throw new IllegalArgumentException("对话轮次缺少消息与会话关联");
        long elapsed = elapsedSinceClaim(run, owner);
        // 员工消息内容回填（此时消息为空文占位）。
        changed(mapper.updateMessageContent(run.messageId(), safeText));
        // 本轮交付物回填消息关联（submit_deliverable 落库时 message_id 为空，收尾统一挂接）。
        mapper.updateDeliverablesMessageId(runId, run.messageId());
        // 会话回填原生会话标识与通道：nativeSessionId 为 null（API 通道）时清空绑定，通道更换后下一轮自然回放重建。
        bindConversation(run, nativeSessionId, cliType);
        if (usageJson != null && !usageJson.isBlank()) append(runId, "chat:usage:" + owner, "CHAT_USAGE", json.readTree(usageJson));
        if (run.stepCount() > 0) append(runId, "step:" + run.stepCount() + ":handled", "STEP_COMPLETED", Map.of("status", "COMPLETED"));
        // 回复保存在受控的消息和运行结果中，避免将可能引用的记忆正文复制到过程事件。
        append(runId, "finish:" + owner, "COMPLETED", Map.of("resultCharacters", safeText.length(), "reason", ""));
        changed(mapper.finishRun(runId, owner, "COMPLETED", safeText, null, elapsed, now()));
        credentials.remove(runId);
    }

    /** 会话绑定幂等：同值不重写；(agent_id, native_session_id) 唯一键冲突且为同值时忽略（另一会话已绑定同一原生会话）。 */
    private void bindConversation(AgentRunEntity run, String nativeSessionId, String cliType) {
        var conversation = mapper.lockConversation(run.conversationId());
        if (conversation == null || !run.agentId().equals(conversation.agentId())) return;
        var agent = mapper.findAgent(run.agentId());
        long contextVersion = agent == null ? conversation.contextVersion() : agent.version();
        if (Objects.equals(conversation.nativeSessionId(), nativeSessionId)
                && Objects.equals(conversation.cliType(), cliType)
                && conversation.contextVersion() == contextVersion) {
            changed(mapper.touchConversation(conversation.id(), now()));
            return;
        }
        try {
            changed(mapper.bindConversationSession(conversation.id(), nativeSessionId, cliType, contextVersion, now()));
        } catch (org.springframework.dao.DuplicateKeyException ex) {
            // 唯一键冲突只可能来自另一会话绑定了同一 native_session_id（同值），按幂等忽略。
        }
    }

    /**
     * 租约过期后的恢复（Design §3.7）：先看执行器是否已确定失联——CLI 进程在本机已不存在，或 API 调用超过超时宽限时，
     * 登记“已停止、无结果”并按失败（或已请求的取消）收尾；
     * 否则回到排队（无未决外部调用）或保持待确认（保留持有者、租约与未结束的外部句柄，下一轮再探测）。
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public void recoverExpired(String runId) {
        var initial = get(runId);
        mapper.lockAgent(initial.agentId());
        var run = mapper.lockRun(runId);
        if (run.ownerToken() == null || run.leaseUntil() == null || run.leaseUntil().isAfter(now())
                || !ACTIVE.contains(run.status())) return;
        if (settleLostExecutor(run)) return;
        String remainingHandle = unresolvedHandle(run);
        boolean unresolved = remainingHandle != null;
        String status = unresolved ? "WAITING_RESOURCE" : run.cancelRequested() ? "CANCELLED" : "QUEUED";
        String error = unresolved ? "执行器失去租约，外部执行结果待核实；保留执行句柄，未自动重发或宣告停止" : null;
        if (status.equals(run.status()) && Objects.equals(remainingHandle, run.externalHandle())) return;
        changed(mapper.recoverRun(runId, run.version(), status, unresolved ? run.ownerToken() : null,
                unresolved ? run.leaseUntil() : null, unresolved ? run.toolToken() : null, remainingHandle, error, run.elapsedMillis(), now()));
        append(runId, "recovery:" + run.ownerToken() + ":" + run.version(), "RECOVERY", Map.of("status", status, "unresolvedExternalCall", unresolved));
        credentials.remove(runId);
    }

    /** @return true=已按终态收尾。收尾后令牌与句柄一并清空，失联进程迟到的工具调用会被拒绝。 */
    private boolean settleLostExecutor(AgentRunEntity run) {
        if (run.externalHandle() == null) return false;
        var handle = json.readTree(run.externalHandle());
        String kind = handle.path("kind").asText(), key = handle.path("key").asText();
        if (key.isBlank()) return false;
        // 调用已有回执（执行器在回执之后失联）：没有未决的外部调用，按原逻辑回到排队或取消，不按“没有取得回复”收尾。
        if (unresolvedHandle(run) == null) return false;
        String reason;
        if ("CLI".equals(kind)) {
            if (!handle.hasNonNull("pid")) return false;
            String observation = probe.observe(handle.path("host").asText(null), handle.path("pid").asLong(), handle.path("startedAt").asText(null));
            if (!"PARENT_NOT_FOUND".equals(observation) && !"PID_REUSED".equals(observation)) {
                // 进程仍在本机运行，或取不到进程身份：不按时间推断，保持待确认，下一轮再探测。
                return false;
            }
            append(run.id(), key + ":result", "CLI_RESULT", Map.of("processTreeStopped", true, "started", true,
                    "resultAvailable", false, "executorLost", true, "processObservation", observation));
            finishLost(run, "执行器失联，CLI 进程已结束但没有取得回复；过程记录保留");
            return true;
        } else if ("API".equals(kind)) {
            var request = mapper.findEventByKey(run.id(), key + ":request");
            long timeout = request == null ? 300 : json.readTree(request.payloadJson()).path("timeoutSeconds").asLong(300);
            if (!exceeded(run, key, timeout + API_LOST_GRACE_SECONDS)) return false;
            reason = "执行器失联，AI 调用已超时，没有取得回复";
        } else return false;
        // 按时间收尾：没有取得进程树停止的确认，如实记录。
        append(run.id(), key + ":result", kind + "_RESULT", Map.of("processTreeStopped", false, "started", true,
                "resultAvailable", false, "executorLost", true, "processObservation", "TIME_SETTLED"));
        finishLost(run, reason);
        return true;
    }

    /** 调用意图登记至今是否已超过“超时 + 宽限”。 */
    private boolean exceeded(AgentRunEntity run, String key, long budgetSeconds) {
        var request = mapper.findEventByKey(run.id(), key + ":request");
        return request != null && Duration.between(request.createdAt(), now()).getSeconds() > budgetSeconds;
    }

    /** 失联收尾：不经过租约校验（租约已过期），直接清空持有者、租约、工具令牌与外部句柄。 */
    private void finishLost(AgentRunEntity run, String reason) {
        String status = run.cancelRequested() ? "CANCELLED" : "FAILED";
        long elapsed = elapsedSinceClaim(run, run.ownerToken());
        if (run.stepCount() > 0) append(run.id(), "step:" + run.stepCount() + ":handled", "STEP_COMPLETED", Map.of("status", status));
        append(run.id(), "finish:" + run.ownerToken(), status, Map.of("result", "", "reason", reason));
        changed(mapper.recoverRun(run.id(), run.version(), status, null, null, null, null, reason, elapsed, now()));
        credentials.remove(run.id());
    }

    /** 仍有未确认结束的外部调用时返回其句柄（原样或剔除已回执的部分），否则 null。 */
    private String unresolvedHandle(AgentRunEntity run) {
        if (run.externalHandle() == null) return null;
        var handle = json.readTree(run.externalHandle());
        String kind = handle.path("kind").asText(), key = handle.path("key").asText();
        if (key.isBlank()) return run.externalHandle();
        if ("API".equals(kind) && hasReceipt(run.id(), key + ":response", "MODEL_RESPONSE")) return null;
        if ("CLI".equals(kind)) {
            var stopped = mapper.findEventByKey(run.id(), key + ":result");
            if (stopped != null && "CLI_RESULT".equals(stopped.kind())
                    && json.readTree(stopped.payloadJson()).path("processTreeStopped").asBoolean()) return null;
            return run.externalHandle();
        }
        return run.externalHandle();
    }

    private boolean hasReceipt(String runId, String key, String kind) {
        var event = mapper.findEventByKey(runId, key);
        return event != null && kind.equals(event.kind());
    }

    private long elapsedSinceClaim(AgentRunEntity run, String owner) {
        var claim = mapper.findEventByKey(run.id(), "claim:" + owner);
        if (claim == null) return run.elapsedMillis();
        return Math.max(run.elapsedMillis(), json.readTree(claim.payloadJson()).path("elapsedMillis").asLong()
                + Math.max(0, Duration.between(claim.createdAt(), now()).toMillis()));
    }

    private AgentRunEntity receiptOwner(AgentRunEntity run, String owner) {
        if (run == null || owner == null || !owner.equals(run.ownerToken()) || run.externalHandle() == null
                || !ACTIVE.contains(run.status())) {
            throw new LeaseLost("回执不属于仍待核对的原执行者，不能更改新运行");
        }
        return run;
    }

    private boolean liveReceipt(AgentRunEntity run) {
        return run.leaseUntil() != null && run.leaseUntil().isAfter(now()) && EXECUTING.contains(run.status());
    }

    private void appendReceipt(String runId, String key, String kind, Object payload) {
        var prior = mapper.findEventByKey(runId, key);
        if (prior != null && (!kind.equals(prior.kind()) || !json.readTree(prior.payloadJson()).equals(json.readTree(json.writeValueAsString(eventPayload(kind, payload)))))) {
            throw new IllegalArgumentException("同一调用的回执内容不一致，原回执不可改写");
        }
        append(runId, key, kind, payload);
    }

    private AgentRunEntity owned(AgentRunEntity run, String owner, boolean stoppingAllowed) {
        if (run == null || owner == null || !owner.equals(run.ownerToken()) || run.leaseUntil() == null || !run.leaseUntil().isAfter(now())) {
            throw new LeaseLost("执行租约失效，旧执行器不能继续更新运行");
        }
        if (!stoppingAllowed && run.cancelRequested()) throw new StopRequested("轮次已请求停止");
        if (!("RUNNING".equals(run.status()) || stoppingAllowed && "CANCELLING".equals(run.status()))) throw new LeaseLost("轮次已不处于执行状态");
        return run;
    }

    private static void requireNoExternal(AgentRunEntity run) {
        if (run.externalHandle() != null) throw new IllegalStateException("存在尚未确认结束的外部调用");
    }

    private void requireHandle(AgentRunEntity run, String kind, String key) {
        if (run.externalHandle() == null) throw new IllegalStateException("缺少调用意图");
        var handle = json.readTree(run.externalHandle());
        if (!kind.equals(handle.path("kind").asText()) || !key.equals(handle.path("key").asText())) throw new IllegalStateException("调用回执与当前执行句柄不符");
    }

    private void append(String runId, String key, String kind, Object payload) {
        if (mapper.findEventByKey(runId, key) != null) return;
        insertWithOrdinal(new AgentEventEntity(UUID.randomUUID().toString(), runId, key, 0,
                kind, json.writeValueAsString(eventPayload(kind, payload)), "agent-runtime", now()));
    }

    private JsonNode eventPayload(String kind, Object payload) {
        return Set.of("CLI_RAW_RESULT", "CLI_RESULT", "REPORT_SUBMITTED", "DELIVERY_VERIFIED", "BUSINESS_MONITOR_RESULT", "CHAT_THINKING").contains(kind)
                ? data.sanitizeReport(payload) : data.sanitize(payload);
    }

    private LocalDateTime now() { return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC); }

    private static void changed(int count) { if (count != 1) throw new LeaseLost("运行状态已改变"); }
    public static class LeaseLost extends IllegalStateException { public LeaseLost(String message) { super(message); } }
    public static class StopRequested extends IllegalStateException { public StopRequested(String message) { super(message); } }
}
