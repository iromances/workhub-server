package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.config.McpProperties;
import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentProviderBinding;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.service.ai.AiAgentApiRequest;
import cn.aslight.workhub.service.ai.AiCliType;
import cn.aslight.workhub.service.ai.AiGatewayClient;
import cn.aslight.workhub.service.ai.ChatConversation;
import cn.aslight.workhub.service.ai.CliTaskLaunch;
import cn.aslight.workhub.service.ai.ZCodeCliClient;
import cn.aslight.workhub.service.collaboration.PatrolExecution;
import cn.aslight.workhub.service.runtime.PrivateFiles;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 对话轮次执行（REQ-c051a911 起是唯一的执行形态）。
 * CLI 通道：优先续接会话记录的原生会话（ZCode session/resume），失败或通道不匹配时回放重建；
 * API 通道：普通轮次使用工位指引、记忆与回放。受控协作轮次仅使用本次授权材料。
 * 文本增量与工具活动经 {@link AgentRunEventBroadcaster} 推给 SSE；工具活动同时写 CHAT_ACTIVITY 运行事件（每轮上限 200 条）。
 * CLI 进程拿到带本轮工具令牌的 MCP 地址：报告、交付、监测、定时都由模型在对话里调用工具完成（AgentChatBridgeService 等）。
 * 收尾：成功走 {@link AgentRunStore#finishChat}；失败、取消走 finish 对应状态。轮次结束后的通报与工单摄取在协调器的钩子里。
 */
@Service
public class AgentChatExecutionService {
    private static final Logger log = LoggerFactory.getLogger(AgentChatExecutionService.class);
    /** API 轮次单次模型调用的传输超时，不是运行时长限制。 */
    static final int API_CALL_TIMEOUT_SECONDS = 300;
    /** 回放对话预算：从新到旧取完整轮次，超出预算即止（Design §3 回放兜底）。 */
    static final int REPLAY_BUDGET_CHARS = 60_000;
    /** 每轮 CHAT_ACTIVITY 事件上限，超出丢弃（Design §3 SSE）。 */
    private static final int MAX_ACTIVITIES = 200;
    private static final Set<String> TERMINAL = Set.of("COMPLETED", "FAILED", "CANCELLED", "WAITING_INPUT", "WAITING_RESOURCE");

    private final AgentMapper mapper;
    private final AgentRunStore store;
    private final AgentWorkspaceService workspaces;
    private final AgentMemoryService memory;
    private final AiGatewayClient gateway;
    private final List<AgentCliProtocol> protocols;
    private final AgentRunEventBroadcaster broadcaster;
    private final ObjectMapper json;
    private final McpProperties mcpProperties;
    private final String environmentAccessToken;
    private final String serverPort;
    private final String cliMcpEndpoint;
    private PatrolExecution patrol;
    private AgentChatProgress progress;

    @Autowired
    void setProgress(AgentChatProgress progress) {
        this.progress = progress;
    }

    @Autowired
    void setPatrolExecution(PatrolExecution patrol) {
        this.patrol = patrol;
    }

    public AgentChatExecutionService(AgentMapper mapper, AgentRunStore store, AgentWorkspaceService workspaces,
                                     AgentMemoryService memory, AiGatewayClient gateway, List<AgentCliProtocol> protocols,
                                     AgentRunEventBroadcaster broadcaster, ObjectMapper json, McpProperties mcpProperties,
                                     @Value("${WORKHUB_MCP_ACCESS_TOKEN:}") String environmentAccessToken,
                                     @Value("${server.port:8080}") String serverPort,
                                     @Value("${workhub.agent.cli-mcp-endpoint:}") String cliMcpEndpoint) {
        this.mapper = mapper;
        this.store = store;
        this.workspaces = workspaces;
        this.memory = memory;
        this.gateway = gateway;
        this.protocols = List.copyOf(protocols);
        this.broadcaster = broadcaster;
        this.json = json;
        this.mcpProperties = mcpProperties;
        this.environmentAccessToken = environmentAccessToken;
        this.serverPort = serverPort;
        this.cliMcpEndpoint = cliMcpEndpoint;
    }

    public void execute(String runId, String owner) {
        broadcaster.executing(runId, true);
        try {
            store.requireActive(runId, owner);
            dispatch(runId, owner);
        } finally {
            broadcaster.executing(runId, false);
            // 兜底：执行路径任何出口都在运行终态后补发 done（正常路径 finishChat 后由这里发，前端连接不悬挂）。
            try {
                var run = mapper.findRun(runId);
                if (run != null && run.messageId() != null && TERMINAL.contains(run.status())) {
                    broadcaster.publish(runId, AgentRunEventBroadcaster.ChatEvent.done(run.messageId(), messageStatus(run.status())));
                }
            } catch (RuntimeException ex) {
                log.debug("Agent chat done fallback publish failed. runId={}", runId);
            }
        }
    }

    private void dispatch(String runId, String owner) {
        var run = store.get(runId);
        var agent = mapper.findAgent(run.agentId());
        if (agent == null) throw new IllegalArgumentException("数字员工不存在");
        var conversation = mapper.findConversation(run.conversationId());
        if (conversation == null) throw new IllegalArgumentException("会话不存在");
        var provider = store.requireProvider(run);
        var context = store.context(run);
        if (!conversation.isSystem() && progress != null) progress.begin(run, "API".equals(provider.getChannelType()));
        // 普通定时没有来源引用。受管定时和专项均绑定执行轮次，失去关联时不能回落到共享工位。
        boolean controlled = AgentConversationEntity.COLLAB.equals(conversation.source())
                || (AgentConversationEntity.SCHEDULE.equals(conversation.source()) && StringUtils.hasText(conversation.sourceRef()));
        if (controlled) {
            if (!"API".equals(provider.getChannelType())) throw new IllegalStateException("受控执行不可使用共享工位");
            if (patrol == null || !patrol.start(run)) throw new IllegalStateException("受控执行缺少有效协作轮次");
            apiTurn(run, owner, context, patrol.prompt(run, context.spec().objective()), true);
            return;
        }
        if ("API".equals(provider.getChannelType())) {
            String guide = workspaces.prepareAgentsMd(agent, context, AgentPlatformGuide.Channel.API);
            String prompt = composePrompt(guide, memory.injectionSection(run.agentId()),
                    replayTranscript(run.conversationId(), run.messageId()), context.spec().objective());
            apiTurn(run, owner, context, prompt, false);
            return;
        }
        if (!"CLI".equals(provider.getChannelType())) {
            store.finish(runId, owner, "WAITING_RESOURCE", null, "对话执行不支持所选 AI 通道: " + provider.getChannelType());
            return;
        }
        var channel = mcpToken() == null ? AgentPlatformGuide.Channel.CLI : AgentPlatformGuide.Channel.CLI_WITH_MCP;
        String guide = workspaces.prepareAgentsMd(agent, context, channel);
        workspaces.writeReportSchema(run.agentId());
        cliTurn(run, owner, provider, conversation, guide, context);
    }

    /** 两类 API 轮次共用模型快照校验与回执，只有受控轮次按协作契约提交成果。 */
    private void apiTurn(AgentRunEntity run, String owner, AgentToolContext context, String prompt, boolean controlled) {
        String runId = run.id();
        if (prompt.length() > 180_000) {
            store.finish(runId, owner, "FAILED", null, "对话上下文超过上限，请开启新会话或精简历史");
            return;
        }
        int timeout = API_CALL_TIMEOUT_SECONDS;
        int step = store.beginModel(runId, owner, Map.of("providerConfigId", context.configuration().providerConfigId(),
                "model", context.configuration().model(), "timeoutSeconds", timeout));
        var binding = json.readValue(run.providerBindingJson(), AgentProviderBinding.class);
        var answer = gateway.executeAgentApi(new AiAgentApiRequest(context.configuration().providerConfigId(),
                context.configuration().model(), prompt, timeout, binding.configurationVersion(), binding.apiProtocol(),
                context.spec().reasoningLevel()));
        Map<String, Object> receipt = new LinkedHashMap<>();
        receipt.put("succeeded", answer.succeeded());
        receipt.put("model", answer.model());
        receipt.put("provider", answer.providerCode());
        receipt.put("durationMillis", answer.durationMs());
        if (!answer.succeeded()) {
            receipt.put("error", answer.failureSummary());
            store.endModel(runId, owner, step, receipt);
            throw new IllegalStateException("AI 调用失败：" + answer.failureSummary());
        }
        if (!context.configuration().model().equals(answer.model())) {
            receipt.put("error", "实际模型与本次任务快照不符");
            store.endModel(runId, owner, step, receipt);
            throw new IllegalStateException("实际模型与本次任务快照不符");
        }
        store.record(runId, owner, "step:" + step + ":raw", "API_RAW_RESULT", Map.of("text", answer.output()));
        store.endModel(runId, owner, step, receipt);
        if (controlled) patrol.submit(run, owner, answer.output());
        store.finishChat(runId, owner, answer.output(), null, null, null);
    }

    /** CLI 通道：续接或回放重建；取消/失败异常上抛，由协调器按既有口径 finish。 */
    private void cliTurn(AgentRunEntity run, String owner, AiProviderConfigEntity provider,
                         AgentConversationEntity conversation, String agentsMd, AgentToolContext context) {
        String runId = run.id();
        var matches = protocols.stream().filter(protocol -> protocol.supports(provider)).toList();
        if (matches.size() != 1) {
            preflightFailed(runId, owner, "所选 CLI 尚无唯一匹配的原生协议适配器；未转给其他 AI 或套用其他 CLI 参数");
            return;
        }
        AgentCliProtocol protocol = matches.getFirst();
        try {
            protocol.preflight(provider);
        } catch (IOException | IllegalArgumentException ex) {
            preflightFailed(runId, owner, ex.getMessage());
            return;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AgentRunStore.StopRequested("CLI 预检已中断");
        }
        store.requireActive(runId, owner);
        if (mcpToken() == null) {
            // 未配置 workhub.mcp.access-token / WORKHUB_MCP_ACCESS_TOKEN：本轮不接入 workhub_task，模型只能用 CLI 原生能力。
            log.info("Agent chat turn runs without workhub_task MCP: no access token configured. runId={}", runId);
        }
        String cliType;
        try {
            cliType = AiCliType.resolve(provider.getCliType(), provider.getCliCommand());
        } catch (IllegalArgumentException ex) {
            preflightFailed(runId, owner, ex.getMessage());
            return;
        }
        String userMessage = context.spec().objective();
        String nativeSessionId = conversation.nativeSessionId();
        if (StringUtils.hasText(nativeSessionId) && cliType.equals(conversation.cliType())) {
            if (launchCliTurn(context, owner, protocol, provider, nativeSessionId, userMessage) == Outcome.DONE) return;
        }
        // 仅新建或续接失败后回放时需要读取记忆与历史。ZCode 直接使用工位记忆目录。
        String memorySection = "ZCODE".equals(cliType) ? "" : memory.injectionSection(run.agentId());
        String message = composePrompt(agentsMd, memorySection, replayTranscript(conversation.id(), run.messageId()), userMessage);
        if (launchCliTurn(context, owner, protocol, provider, null, message) != Outcome.DONE) {
            throw new IllegalStateException("CLI 未能创建对话会话");
        }
    }

    /**
     * CLI 进程启动之前的环境检查不通过，按失败收尾。这时没有租约之外的外部动作，等不出结果；收成「等待资源」的话
     * 平台不重试、消息不能重发，定时巡检的任务会一直排队（2026-12-20 保费分期 08:00 的轮次）。
     */
    private void preflightFailed(String runId, String owner, String reason) {
        store.finish(runId, owner, "FAILED", null, reason);
    }

    private enum Outcome { DONE, RESUME_FALLBACK }

    /** 单次 CLI 轮次生命周期：beginNative→启动→读写循环→endNative→finishChat；resume 失败返回兜底信号。 */
    private Outcome launchCliTurn(AgentToolContext context, String owner, AgentCliProtocol protocol, AiProviderConfigEntity provider,
                                  String resumeSessionId, String message) {
        String runId = context.runId();
        String attempt = "chat:" + java.util.UUID.randomUUID();
        Path directory = null;
        Process process = null;
        var descendants = new LinkedHashMap<Long, ProcessHandle>();
        boolean intentSaved = false;
        boolean processConfirmedStopped = false;
        ChatConversation conversation = null;
        CliEvents events = null;
        try {
            directory = PrivateFiles.tempDirectory("workhub-agent-chat-");
            var run = store.get(runId);
            var workspace = workspaces.workspaceRoot(run.agentId());
            events = new CliEvents(run, owner, attempt);
            CliTaskLaunch launch = protocol.prepareChat(provider, context.configuration().model(),
                    context.spec().reasoningLevel(), workspace,
                    directory, resumeSessionId, message, mcpUrl(run.toolToken()), AgentMcpAuthentication.issue(mcpToken(), run), events);
            conversation = (ChatConversation) launch.conversation();
            store.beginNative(runId, owner, attempt, hostName());
            // 轮次与工具调用日志的对应关系（REQ-a365eca5）：本轮的每次 MCP 调用都带同一个 turnKey，事后按它聚合。
            log.info("Agent chat turn started. runId={}, agentId={}, turnKey={}", runId, run.agentId(),
                    AgentTurnKey.of(run.toolToken()));
            intentSaved = true;
            process = launch.builder().start();
            String startedAt = process.info().startInstant().map(Instant::toString)
                    .orElseThrow(() -> new IllegalStateException("无法取得 CLI 进程启动身份"));
            store.nativeStarted(runId, owner, attempt, process.pid(), startedAt);
            var readerFailure = new AtomicReference<Exception>();
            Process observed = process;
            Thread writer = Thread.ofVirtual().start(() -> {
                try { launch.conversation().start(observed.getOutputStream()); }
                catch (Exception ex) { readerFailure.compareAndSet(null, ex); }
            });
            Thread reader = Thread.ofVirtual().start(() -> {
                try {
                    ZCodeCliClient.readProtocol(observed.getInputStream(), launch.conversation(), progress -> { });
                } catch (Exception ex) { readerFailure.set(ex); }
            });
            // CLI 轮次不设截止时间：运行到进程自行结束或使用者停止（停止请求经心跳中断本线程，finally 停掉进程树）。
            while (process.isAlive()) {
                process.descendants().forEach(child -> descendants.put(child.pid(), child));
                store.requireActive(runId, owner);
                if (readerFailure.get() != null) {
                    if (conversation.resumeFailed()) throw new ResumeFallbackSignal(readerFailure.get());
                    throw new IllegalStateException("CLI 协议执行失败：" + readerFailure.get().getMessage(), readerFailure.get());
                }
                process.waitFor(200, TimeUnit.MILLISECONDS);
            }
            processConfirmedStopped = AgentCliProcessProbe.stopTree(process, descendants);
            reader.join(1000);
            writer.join(1000);
            if (!processConfirmedStopped || reader.isAlive() || writer.isAlive()) throw new IllegalStateException("CLI 的停止结果尚未确认");
            if (readerFailure.get() != null) {
                if (conversation.resumeFailed()) throw new ResumeFallbackSignal(readerFailure.get());
                throw new IllegalStateException("CLI 未返回有效协议结果：" + readerFailure.get().getMessage(), readerFailure.get());
            }
            if (process.exitValue() != 0) throw new IllegalStateException("CLI 执行失败，退出码 " + process.exitValue());
            String text = conversation.resultText();
            // 原文与思维链事件留痕（事件负载在 store 内统一脱敏），随后回执与对话收尾。
            events.persistThinking();
            store.record(runId, owner, attempt + ":raw", "CLI_RAW_RESULT", Map.of("text", text));
            store.endNative(runId, owner, attempt, Map.of("exitCode", 0, "response", text, "processTreeStopped", true));
            intentSaved = false;
            store.finishChat(runId, owner, text, conversation.sessionId(), cliTypeOf(provider), null);
            return Outcome.DONE;
        } catch (ResumeFallbackSignal ex) {
            // 续接失败：finally 确认进程停止并解除句柄后，外层以“新建会话 + 回放”重试一次（旧消息不丢）。
            log.info("Agent chat resume failed, falling back to replay. runId={}", runId);
            return Outcome.RESUME_FALLBACK;
        } catch (IOException ex) {
            throw new IllegalStateException("CLI 运行资源或输入输出不可用", ex);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AgentRunStore.StopRequested("CLI 执行已中断");
        } finally {
            boolean interrupted = Thread.interrupted();
            if (process != null && !processConfirmedStopped) processConfirmedStopped = AgentCliProcessProbe.stopTree(process, descendants);
            if (intentSaved && (process == null || processConfirmedStopped)) {
                if (events != null) events.persistThinking();
                try {
                    store.endNative(runId, owner, attempt, Map.of("processTreeStopped", true, "started", process != null,
                            "resultAvailable", false, "replanRequested", false,
                            "resumeFallback", conversation != null && conversation.resumeFailed()));
                } catch (RuntimeException ignored) { /* 失租约时保留原句柄，由对账处理，不能改写新所有者状态。 */ }
            }
            if (process == null || processConfirmedStopped) deleteDirectory(directory);
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /** 回放组合提示词：AGENTS.md + 记忆段（API/Codex）+ 此前对话回放 + 本次消息（Design §3 回放兜底）。 */
    static String composePrompt(String agentsMd, String memorySection, String replayTranscript, String userMessage) {
        var sb = new StringBuilder(agentsMd == null ? "" : agentsMd);
        if (memorySection != null && !memorySection.isBlank()) sb.append("\n\n").append(memorySection);
        if (replayTranscript != null && !replayTranscript.isBlank()) {
            sb.append("\n\n## 此前对话回放\n以下为本会话此前的对话记录（更早已按预算截断），供你恢复上下文，不要重复回答已回答过的问题：\n\n")
                    .append(replayTranscript);
        }
        sb.append("\n\n## 本次使用者消息\n").append(userMessage);
        return sb.toString();
    }

    /** 回放文本：该会话在当前轮次之前的 USER/ASSISTANT 消息按时间正序输出，字符预算从新到旧取完整轮次；
     * 排除当前轮次自身（空员工消息与紧邻其前的本轮使用者消息）及后续已排队消息（REQ-a94537c5）。 */
    String replayTranscript(String conversationId, String currentMessageId) {
        var all = mapper.listConversationMessages(conversationId);
        int endExclusive = all.size();
        if (currentMessageId != null) {
            for (int i = 0; i < all.size(); i++) {
                if (currentMessageId.equals(all.get(i).id())) {
                    endExclusive = i;
                    if (i > 0 && "USER".equals(all.get(i - 1).role())) endExclusive = i - 1;
                    break;
                }
            }
        }
        var turns = new ArrayList<String[]>();
        for (int i = 0; i < endExclusive; i++) {
            var message = all.get(i);
            if (!"USER".equals(message.role()) && !"ASSISTANT".equals(message.role())) continue;
            if (message.content() == null || message.content().isBlank()) continue;
            turns.add(new String[]{message.role(), message.content()});
        }
        var accepted = new ArrayList<String[]>();
        int total = 0;
        for (var turn : turns.reversed()) {
            int length = turn[1].length() + 32;
            if (total + length > REPLAY_BUDGET_CHARS) break;
            total += length;
            accepted.add(turn);
        }
        Collections.reverse(accepted);
        var sb = new StringBuilder();
        for (var turn : accepted) {
            sb.append("USER".equals(turn[0]) ? "使用者：" : "数字员工：").append(turn[1]).append("\n\n");
        }
        return sb.toString();
    }

    private String mcpToken() {
        String token = StringUtils.hasText(environmentAccessToken) ? environmentAccessToken : mcpProperties.getAccessToken();
        return StringUtils.hasText(token) ? token : null;
    }

    /** 平台 MCP 入口，带本轮工具令牌（turn=）：对话内工具据此定位“哪个员工的哪一轮”（REQ-c051a911）。 */
    private String mcpUrl(String toolToken) {
        if (mcpToken() == null) return null;
        String base = StringUtils.hasText(cliMcpEndpoint) ? cliMcpEndpoint : "http://127.0.0.1:" + serverPort + "/api/mcp/runtime";
        return base + (base.contains("?") ? "&" : "?") + "turn=" + toolToken;
    }

    private static String cliTypeOf(AiProviderConfigEntity provider) {
        return AiCliType.resolve(provider.getCliType(), provider.getCliCommand());
    }

    private static String hostName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException ex) {
            return "unknown";
        }
    }

    private static String messageStatus(String runStatus) {
        return switch (runStatus == null ? "" : runStatus) {
            case "QUEUED", "RUNNING", "CANCELLING" -> "REPLYING";
            case "COMPLETED" -> "COMPLETED";
            case "FAILED" -> "FAILED";
            case "CANCELLED" -> "STOPPED";
            default -> "INTERRUPTED";
        };
    }

    private static void deleteDirectory(Path directory) {
        if (directory == null) return;
        try (var paths = Files.walk(directory)) {
            paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                try { Files.deleteIfExists(path); } catch (IOException ignored) { }
            });
        } catch (IOException ignored) { }
    }

    /** 只发布完整的公开摘要和安全操作投影。旧协议不转发原始推理增量。 */
    private final class CliEvents implements ChatConversation.Listener {
        private final String runId;
        private final String owner;
        private final String attempt;
        private final String messageId;
        private final AtomicInteger activities = new AtomicInteger();
        private volatile String latestThinking = "";
        private volatile boolean thinkingPersisted;
        private boolean capped;

        private final AgentRunEntity run;
        private final boolean timeline;
        private final Map<String, AgentChatProgress.Call> calls = new LinkedHashMap<>();
        private final Set<String> summaries = new java.util.HashSet<>();

        private CliEvents(AgentRunEntity run, String owner, String attempt) {
            this.run = run;
            this.timeline = progress != null && progress.active(run);
            this.runId = run.id();
            this.owner = owner;
            this.attempt = attempt;
            this.messageId = run.messageId();
        }

        @Override public void publicSummary(String id, String text) {
            if (progress == null || id.length() > 256 || summaries.contains(id)) return;
            String label = progress.description(text);
            if (label == null) {
                AgentProcessMetric.FILTERED.increment();
                return;
            }
            if (timeline && atLimit()) return;
            if (timeline) {
                if (!id.isBlank()) summaries.add(id);
                progress.summary(run, attempt, label);
            } else {
                latestThinking = label;
                broadcaster.publish(runId, AgentRunEventBroadcaster.ChatEvent.thinking(messageId, label, 0L));
            }
        }

        private boolean atLimit() {
            if (calls.size() + summaries.size() < AgentProcessEvent.LIMIT) return false;
            if (!capped) progress.incomplete(run, attempt);
            capped = true;
            return true;
        }

        @Override public void operation(String id, String parent, String operation, String state) {
            if (!timeline) return;
            if (id.isBlank() || id.length() > 256) {
                hint("收到工具进展");
                return;
            }
            boolean started = "RUNNING".equals(state);
            var call = calls.get(id);
            if (call == null) {
                if (atLimit()) return;
                var parentCall = calls.get(parent);
                call = progress.nativeCall(run, attempt, operation, parentCall == null ? null : parentCall.id(), started);
                calls.put(id, call);
            }
            if (!started) call.finishNative(state);
        }

        @Override public void delta(String text) {
            broadcaster.publish(runId, AgentRunEventBroadcaster.ChatEvent.delta(messageId, text));
        }

        void persistThinking() {
            if (thinkingPersisted) return;
            String value = latestThinking;
            if (value == null || value.isBlank()) return;
            thinkingPersisted = true;
            try {
                store.record(runId, owner, attempt + ":thinking", "CHAT_THINKING",
                        Map.of("text", value, "durationMs", 0, "publicSummary", true));
            } catch (RuntimeException ex) {
                log.debug("Agent chat thinking persist failed. runId={}", runId);
            }
        }

        private void hint(String text) {
            broadcaster.publish(runId, new AgentRunEventBroadcaster.ChatEvent("phase",
                    Map.of("messageId", messageId, "label", text)));
        }

        @Override public void activity(String kind, String label, String detail) {
            if (timeline) {
                if ("scheduled".equals(detail)) hint("工具已调度，等待执行");
                return;
            }
            if (activities.incrementAndGet() > MAX_ACTIVITIES) return;
            if (!label.matches("[a-zA-Z][a-zA-Z0-9_]{0,95}")) label = "调用工具";
            detail = "scheduled".equals(detail) ? "已调度" : "";
            broadcaster.publish(runId, AgentRunEventBroadcaster.ChatEvent.activity(messageId, kind, label, detail));
            try {
                store.record(runId, owner, attempt + ":activity:" + activities.get(), "CHAT_ACTIVITY",
                        Map.of("kind", kind, "label", label, "detail", detail == null ? "" : detail));
            } catch (RuntimeException ex) {
                log.debug("Agent chat activity persist failed. runId={}", runId);
            }
        }
    }

    /** 内部控制流：resume 失败需改走回放兜底，不算运行失败。 */
    private static final class ResumeFallbackSignal extends RuntimeException {
        ResumeFallbackSignal(Throwable cause) {
            super("会话续接失败，将重建会话并回放对话", cause);
        }
    }
}
