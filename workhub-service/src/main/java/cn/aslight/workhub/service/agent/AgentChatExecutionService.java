package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.config.McpProperties;
import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.mcp.security.ServerFileContentMasker;
import cn.aslight.workhub.model.agent.AgentChatFeedback.Input;
import cn.aslight.workhub.service.ai.AiGatewayResult;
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
import cn.aslight.workhub.service.ai.ZCodeChatConversation;
import cn.aslight.workhub.service.collaboration.PatrolExecution;
import cn.aslight.workhub.service.skill.SkillResolveService;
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
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.ExecutionException;
import java.util.HashMap;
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
 * 每次发送文本、公开摘要与工具进展前复核当前轮次授权。
 * CLI 只使用本轮代理。由代理携带本轮员工凭据访问 MCP。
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
    private final AgentCliLauncher launcher;
    private PatrolExecution patrol;
    private AgentChatProgress progress;
    @Autowired
    AgentChatControl control;
    private SkillResolveService skills;

    @Autowired
    void setProgress(AgentChatProgress progress) {
        this.progress = progress;
    }

    @Autowired
    void setPatrolExecution(PatrolExecution patrol) {
        this.patrol = patrol;
    }

    /** 技能中心（REQ-e28a2785）。没有接入时这一轮不带技能，和引入技能之前的行为一致。 */
    @Autowired
    void setSkillResolver(SkillResolveService skills) {
        this.skills = skills;
    }

    @Autowired
    public AgentChatExecutionService(AgentMapper mapper, AgentRunStore store, AgentWorkspaceService workspaces,
                                     AgentMemoryService memory, AiGatewayClient gateway, List<AgentCliProtocol> protocols,
                                     AgentRunEventBroadcaster broadcaster, ObjectMapper json, McpProperties mcpProperties,
                                     @Value("${WORKHUB_MCP_ACCESS_TOKEN:}") String environmentAccessToken,
                                     @Value("${server.port:8080}") String serverPort,
                                     @Value("${workhub.agent.cli-mcp-endpoint:}") String cliMcpEndpoint) {
        this(mapper, store, workspaces, memory, gateway, protocols, broadcaster, json, mcpProperties,
                environmentAccessToken, serverPort, cliMcpEndpoint, new AgentCliIsolation(json));
    }

    AgentChatExecutionService(AgentMapper mapper, AgentRunStore store, AgentWorkspaceService workspaces,
                              AgentMemoryService memory, AiGatewayClient gateway, List<AgentCliProtocol> protocols,
                              AgentRunEventBroadcaster broadcaster, ObjectMapper json, McpProperties mcpProperties,
                              String environmentAccessToken, String serverPort, String cliMcpEndpoint, AgentCliLauncher launcher) {
        this.launcher = launcher;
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
        // 普通定时没有来源引用。受管定时和专项均绑定执行轮次，失去关联时不能回落到共享工位。
        boolean controlled = AgentMemoryPolicy.controlled(conversation);
        if (controlled) {
            if (!"API".equals(provider.getChannelType())) throw new IllegalStateException("受控执行不可使用共享工位");
            if (patrol == null || !patrol.start(run)) throw new IllegalStateException("受控执行缺少有效协作轮次");
            apiTurn(run, owner, context, patrol.prompt(run, context.spec().objective()), null, List.of());
            return;
        }
        boolean api = "API".equals(provider.getChannelType());
        boolean interactive = control != null && !conversation.isSystem();
        if (interactive && !control.ready(runId, owner)) return;
        var extra = interactive ? control.take(runId, owner)
                : List.<Input>of();
        if (!api && !"CLI".equals(provider.getChannelType())) {
            store.finish(runId, owner, "WAITING_RESOURCE", null, "对话执行不支持所选 AI 通道");
            return;
        }
        var channel = api ? AgentPlatformGuide.Channel.API
                : mcpToken() == null ? AgentPlatformGuide.Channel.CLI : AgentPlatformGuide.Channel.CLI_WITH_MCP;
        String guide = workspaces.prepareAgentsMd(agent, context, channel);
        String identity = api ? "API" : cliTypeOf(provider) + "/" + channel;
        try (var turn = memory.runtime().open(run, context, identity, guide)) {
            if (!conversation.isSystem() && progress != null) progress.begin(run, api || !"ZCODE".equals(cliTypeOf(provider)));
            // 存储核验不过时本轮降级为不带记忆，指引末尾带一句说明
            String effective = turn.guide();
            if (api) {
                apiTurn(run, owner, context, prompt(context, turn, effective, true)
                        + AgentChatControl.additions(extra), turn, extra);
            } else {
                cliTurn(run, owner, provider, conversation, effective, context, turn, extra);
            }
        }
    }

    private String prompt(AgentToolContext context, AgentMemoryRuntime.Turn turn,
                          String guide, boolean inject) {
        String question = context.spec().objective();
        String replay = replayTranscript(turn);
        String base = composePrompt(guide, "", replay, question);
        if (!inject || base.length() > AgentMemorySelector.MAX_PROMPT) return base;
        String section = turn.selection(question, base.length());
        String prompt = composePrompt(guide, section, replay, question);
        if (prompt.length() - base.length() > AgentMemorySelector.BUDGET
                || prompt.length() > AgentMemorySelector.MAX_PROMPT) throw AgentMemoryException.conflict("BUDGET");
        return prompt;
    }

    /** 两类 API 轮次共用模型快照校验与回执，只有受控轮次按协作契约提交成果。 */
    private void apiTurn(AgentRunEntity run, String owner, AgentToolContext context, String prompt,
                         AgentMemoryRuntime.Turn turn, List<Input> extra) {
        String runId = run.id();
        if (prompt.length() > 180_000) {
            store.finish(runId, owner, "FAILED", null, "对话上下文超过上限，请开启新会话或精简历史");
            return;
        }
        int timeout = API_CALL_TIMEOUT_SECONDS;
        int step = store.beginModel(runId, owner, Map.of("providerConfigId", context.configuration().providerConfigId(),
                "model", context.configuration().model(), "timeoutSeconds", timeout));
        var binding = json.readValue(run.providerBindingJson(), AgentProviderBinding.class);
        if (turn != null) {
            try {
                turn.check();
            } catch (RuntimeException denied) {
                store.endModel(runId, owner, step, Map.of("succeeded", false, "reasonCode", "AUTH_CHANGED"));
                throw denied;
            }
        }
        // REQ-d3447596：执行开始时解析一次本轮的密钥；来源是公共或个人密钥时覆盖接入配置的密钥，与发起人是谁无关。
        var credential = store.aiCredential(runId);
        var apiRequest = new AiAgentApiRequest(context.configuration().providerConfigId(),
                context.configuration().model(), prompt, timeout, binding.configurationVersion(), binding.apiProtocol(),
                context.spec().reasoningLevel(), credential != null && credential.overrides() ? credential.key() : null);
        AiGatewayResult answer;
        try {
            answer = turn == null || control == null || !control.ordinary(run) ? gateway.executeAgentApi(apiRequest)
                    : streamReply(run,owner,apiRequest,turn,extra);
        } catch (RuntimeException failure) {
            boolean interrupted = Thread.interrupted();
            try { store.endModel(runId, owner, step, Map.of("succeeded", false, "reasonCode", "STREAM_INTERRUPTED")); }
            finally { if (interrupted) Thread.currentThread().interrupt(); }
            throw failure;
        }
        Map<String, Object> receipt = new LinkedHashMap<>();
        receipt.put("succeeded", answer.succeeded());
        receipt.put("model", answer.model());
        receipt.put("provider", answer.providerCode());
        receipt.put("durationMillis", answer.durationMs());
        if (!answer.succeeded()) {
            String safe = turn == null ? answer.failureSummary() : "模型请求未成功";
            receipt.put("error", safe);
            store.endModel(runId, owner, step, receipt);
            throw new IllegalStateException("AI 调用失败：" + safe);
        }
        if (!context.configuration().model().equals(answer.model())) {
            receipt.put("error", "实际模型与本次任务快照不符");
            store.endModel(runId, owner, step, receipt);
            throw new IllegalStateException("实际模型与本次任务快照不符");
        }
        store.endModel(runId, owner, step, receipt);
        Runnable finish = () -> {
            store.record(runId, owner, "step:" + step + ":raw", "API_RAW_RESULT",
                    turn == null ? Map.of("text", answer.output()) : Map.of("characters", answer.output().length()));
            if (turn == null) patrol.submit(run, owner, answer.output());
            store.finishChat(runId, owner, answer.output(), null, null, null);
        };
        if (turn == null) finish.run();
        else turn.finish(finish);
    }

    /** 普通纯文本 API 没有外部工具副作用。收到补充时关闭旧推理流，以更新后的输入继续本轮。 */
    private AiGatewayResult streamReply(AgentRunEntity run, String owner,
            AiAgentApiRequest request, AgentMemoryRuntime.Turn turn,
            List<Input> extra) {
        var prompt = new StringBuilder(request.prompt());
        var pending = new ArrayList<>(extra);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            while (true) {
                var inputs = List.copyOf(pending);
                var active = new AtomicBoolean(true);
                var received = new AtomicBoolean();
                var fragment = new AtomicReference<String>();
                var startedAt = Instant.now();
                var next = new AiAgentApiRequest(request.providerConfigId(),request.model(),prompt.toString(),
                        request.timeoutSeconds(),request.expectedProviderVersion(),request.expectedApiProtocol(),
                        request.reasoningLevel(),request.apiKeyOverride());
                var future = executor.submit(() -> gateway.streamAgentApi(next, text -> {
                    if (!active.get()) return;
                    turn.progress();
                    if (received.compareAndSet(false,true))
                        for (var input : inputs) control.receipt(run.id(),owner,input.id(),true);
                    if (active.get()) {
                        fragment.set(text);
                        broadcaster.publish(run.id(), AgentRunEventBroadcaster.ChatEvent.delta(run.messageId(), text));
                    }
                }));
                try {
                    while (true) {
                        try {
                            var answer = future.get(250,TimeUnit.MILLISECONDS);
                            if (answer.succeeded() && !received.get())
                                for (var input : inputs) control.receipt(run.id(),owner,input.id(),true);
                            return answer;
                        } catch (TimeoutException waiting) {
                            turn.progress();
                            if (mapper.pendingChatInputs(run.id()) == 0) continue;
                            var more = control.take(run.id(),owner);
                            if (more.isEmpty()) continue;
                            active.set(false);
                            future.cancel(true);
                            if (progress != null) progress.interruptedReply(run, startedAt, fragment.get());
                            prompt.append(AgentChatControl.additions(more));
                            if (prompt.length() > 180_000) throw new IllegalArgumentException("补充后上下文超出长度限制");
                            pending.addAll(more);
                            break;
                        }
                    }
                } finally {
                    active.set(false);
                    future.cancel(true);
                }
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AgentRunStore.StopRequested("已停止模型响应");
        } catch (ExecutionException ex) {
            throw new IllegalStateException("模型响应未完成", ex);
        }
    }

    /** CLI 通道：续接或回放重建；取消/失败异常上抛，由协调器按既有口径 finish。 */
    private void cliTurn(AgentRunEntity run, String owner, AiProviderConfigEntity provider,
                         AgentConversationEntity conversation, String agentsMd, AgentToolContext context,
                         AgentMemoryRuntime.Turn turn, List<Input> extra) {
        String runId = run.id();
        var matches = protocols.stream().filter(protocol -> protocol.supports(provider)).toList();
        if (matches.size() != 1) {
            preflightFailed(runId, owner, "所选 CLI 尚无唯一匹配的原生协议适配器；未转给其他 AI 或套用其他 CLI 参数");
            return;
        }
        AgentCliProtocol protocol = matches.getFirst();
        store.requireActive(runId, owner);
        // REQ-d3447596：私有员工的密钥在执行开始前解析；归属人未登记（NONE）在这里失败，不启动 CLI 进程与中继。
        store.aiCredential(runId);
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
        // 技能要在建本轮目录之前解析好（Design 3.5 ①）：员工绑定的，加这次运行来源自带的。
        var skillFiles = resolveSkills(run, conversation);
        String nativeSessionId = conversation.nativeSessionId();
        if (StringUtils.hasText(nativeSessionId) && cliType.equals(conversation.cliType())
                && turn.canResume() && turn.workspace(cliType, true)) {
            turn.skills(skillFiles);
            if (launchCliTurn(context, owner, protocol, provider, nativeSessionId,
                    context.spec().objective(), turn, extra) == Outcome.DONE) return;
        }
        turn.workspace(cliType, false);
        turn.skills(skillFiles);
        String message = prompt(context, turn, agentsMd, !"ZCODE".equals(cliType));
        if (launchCliTurn(context, owner, protocol, provider, null, message, turn, extra) != Outcome.DONE) {
            throw new IllegalStateException("CLI 未能创建对话会话");
        }
    }

    /** 技能是锦上添花：解析出错不让整轮运行失败，记一笔后照常运行。 */
    private List<AgentMemoryWorkspace.Skill> resolveSkills(AgentRunEntity run, AgentConversationEntity conversation) {
        if (skills == null) return List.of();
        try {
            return skills.forRun(run.agentId(), conversation.source(), conversation.sourceRef(), run.requestedBy()).stream()
                    .map(skill -> new AgentMemoryWorkspace.Skill(skill.skillCode(), SkillResolveService.toFile(skill))).toList();
        } catch (RuntimeException ex) {
            log.warn("技能解析失败，本轮不带技能。runId={}, agentId={}, 原因类型={}", run.id(), run.agentId(), ex.getClass().getSimpleName());
            return List.of();
        }
    }

    /**
     * CLI 进程启动之前的环境检查不通过，按失败收尾。这时没有租约之外的外部动作，等不出结果；收成「等待资源」的话
     * 平台不重试、消息不能重发，定时巡检的任务会一直排队（2026-12-20 保费分期 08:00 的轮次）。
     */
    private void preflightFailed(String runId, String owner, String reason) {
        log.warn("Agent chat turn failed before the CLI started. runId={}, reason={}", runId, reason);
        store.finish(runId, owner, "FAILED", null, reason);
    }

    private enum Outcome { DONE, RESUME_FALLBACK }

    private static void logCliFailure(ChatConversation chat, String cause, long started, Integer exit) {
        logCliFailure(chat, cause, started, exit, null);
    }

    /** failure 是协议读写线程抛出的异常：只记异常类别和脱敏、截断后的说明，不记 CLI 原文。 */
    private static void logCliFailure(ChatConversation chat, String cause, long started, Integer exit, Exception failure) {
        log.warn("Agent CLI failure cause={} phase={} exit={} elapsedMs={} reason={}", cause, protocolPhase(chat), exit,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started), failureReason(failure));
    }

    /** 协议走到哪一步失败的：建会话、发消息还是运行中。 */
    private static String protocolPhase(ChatConversation chat) {
        return chat instanceof ZCodeChatConversation zcode ? zcode.protocolPhase() : "OTHER";
    }

    /** 说明是 WorkHub 自己的固定文案或 JSON 解析错误；仍过一遍掩码器并截断，避免带出临时凭据或整段输出。 */
    private static String failureReason(Exception failure) {
        if (failure == null) return "";
        String detail = failure.getMessage() == null ? "" : failure.getMessage();
        detail = new ServerFileContentMasker().mask(detail).replaceAll("\\s+", " ").trim();
        if (detail.length() > 160) detail = detail.substring(0, 160) + "…";
        return failure.getClass().getSimpleName() + (detail.isBlank() ? "" : "：" + detail);
    }

    /** 单次 CLI 轮次生命周期：beginNative→启动→读写循环→endNative→finishChat；resume 失败返回兜底信号。 */
    private Outcome launchCliTurn(AgentToolContext context, String owner, AgentCliProtocol protocol, AiProviderConfigEntity provider,
                                  String resumeSessionId, String message, AgentMemoryRuntime.Turn turn,
                                  List<Input> extra) {
        String runId = context.runId();
        String attempt = "chat:" + java.util.UUID.randomUUID();
        AgentCliLauncher.Prepared prepared = null;
        Process process = null;
        var descendants = new LinkedHashMap<Long, ProcessHandle>();
        boolean intentSaved = false;
        boolean processConfirmedStopped = false;
        ChatConversation conversation = null;
        CliEvents events = null;
        try {
            var run = store.get(runId);
            events = new CliEvents(run, owner, attempt, turn);
            boolean interactive = control != null && control.ordinary(run);
            if (interactive) {
                events.initial = extra;
                String guidance = events.timeline && "ZCODE".equals(cliTypeOf(provider)) && mcpToken() != null
                        ? "需要使用工具时（包括只读查询），若提供了 report_chat_progress，第一步必须单独调用它，"
                        + "用一句自然中文向用户说明马上要做什么，然后再执行其他工具。收到用户补充后，"
                        + "在下一次操作前用它简短说明计划的变化。只报告关键进展，报告失败或工具不可用时继续任务，不重试。"
                        : "复杂任务在首次操作前用一句简短的公开说明告知用户下一步，有实质进展或收到补充时及时回应。";
                message = guidance + "不要输出内部推理、凭据或命令细节。无需工具时直接回答。\n"
                        + message + AgentChatControl.additions(extra);
            }
            try {
                prepared = launcher.prepare(protocol, provider, context, turn, resumeSessionId, message,
                        mcpUrl(run.toolToken()), AgentMcpAuthentication.issue(mcpToken(), run), events);
            } catch (IOException | IllegalArgumentException ex) {
                turn.reject(ex instanceof AgentMemoryException memoryError ? memoryError.code() : "CLI_PREFLIGHT");
                // 预检异常里是真实原因（例如 Node 版本不满足、Provider 定义缺失），要写进失败原因，不能只剩一句“预检失败”
                preflightFailed(runId, owner, ex instanceof AgentMemoryException memoryError ? memoryError.getMessage()
                        : AgentFailureReason.describe("CLI 预检失败，未启动本轮进程", ex));
                return Outcome.DONE;
            }
            CliTaskLaunch launch = prepared.launch();
            turn.check();
            conversation = (ChatConversation) launch.conversation();
            store.beginNative(runId, owner, attempt, hostName());
            // 轮次与工具调用日志的对应关系（REQ-a365eca5）：本轮的每次 MCP 调用都带同一个 turnKey，事后按它聚合。
            log.info("Agent chat turn started. runId={}, agentId={}, turnKey={}", runId, run.agentId(),
                    AgentTurnKey.of(run.toolToken()));
            intentSaved = true;
            turn.check();
            process = prepared.start();
            String startedAt = process.info().startInstant().map(Instant::toString)
                    .orElseThrow(() -> new IllegalStateException("无法取得 CLI 进程启动身份"));
            store.nativeStarted(runId, owner, attempt, process.pid(), startedAt);
            turn.started(attempt);
            var readerFailure = new AtomicReference<Exception>();
            Process observed = process;
            long started = System.nanoTime();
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
            // 同机补充提交后立即唤醒，合并突发信号。保留轮询以覆盖跨实例提交与订阅前的竞态。
            var wake = new java.util.concurrent.ArrayBlockingQueue<Boolean>(1);
            try (var subscription = interactive && conversation instanceof ZCodeChatConversation
                    ? broadcaster.subscribe(runId, event -> {
                        if ("feedback".equals(event.name())) wake.offer(true);
                    }) : null) {
                while (process.isAlive()) {
                    process.descendants().forEach(child -> descendants.put(child.pid(), child));
                    turn.progress();
                    if (interactive && conversation instanceof ZCodeChatConversation z && z.canSteer()
                            && mapper.pendingChatInputs(runId) > 0) {
                        for (var item : control.take(runId, owner)) {
                            if (!z.steer(item.id(), item.content())) control.receipt(runId,owner,item.id(),false);
                        }
                    }
                    if (readerFailure.get() != null) {
                        logCliFailure(conversation, "PROTOCOL", started, null, readerFailure.get());
                        if (conversation.resumeFailed()) throw new ResumeFallbackSignal(readerFailure.get());
                        // 读协议线程的异常才是真实原因（例如上游限流），挂在 cause 上，由最外层写进轮次的失败原因
                        throw new IllegalStateException("CLI 协议执行失败", readerFailure.get());
                    }
                    if (subscription == null) process.waitFor(200, TimeUnit.MILLISECONDS);
                    else wake.poll(200, TimeUnit.MILLISECONDS);
                }
            }
            processConfirmedStopped = AgentCliProcessProbe.stopTree(process, descendants);
            reader.join(1000);
            writer.join(1000);
            if (!processConfirmedStopped || reader.isAlive() || writer.isAlive()) throw new IllegalStateException("CLI 的停止结果尚未确认");
                if (readerFailure.get() != null) {
                    logCliFailure(conversation, "PROTOCOL", started, process.exitValue(), readerFailure.get());
                    if (conversation.resumeFailed()) throw new ResumeFallbackSignal(readerFailure.get());
                    throw new IllegalStateException("CLI 未返回有效协议结果", readerFailure.get());
                }
                if (process.exitValue() != 0) {
                    logCliFailure(conversation, "EXIT", started, process.exitValue());
                    throw new IllegalStateException("CLI 执行失败，退出码 " + process.exitValue() + "（阶段 " + protocolPhase(conversation) + "）");
                }
            String text = conversation.resultText();
            turn.stopped(true);
            prepared.close();
            prepared = null;
            turn.check();
            store.endNative(runId, owner, attempt, Map.of("exitCode", 0, "processTreeStopped", true));
            intentSaved = false;
            CliEvents completed = events;
            String sessionId = conversation.sessionId();
            turn.finish(() -> {
                completed.persistThinking();
                store.record(runId, owner, attempt + ":raw", "CLI_RAW_RESULT", Map.of("characters", text.length()));
                store.finishChat(runId, owner, text, sessionId, cliTypeOf(provider), null);
            });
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
                try {
                    store.endNative(runId, owner, attempt, Map.of("processTreeStopped", true, "started", process != null,
                            "resultAvailable", false, "replanRequested", false,
                            "resumeFallback", conversation != null && conversation.resumeFailed()));
                } catch (RuntimeException ignored) { /* 失租约时保留原句柄，由对账处理，不能改写新所有者状态。 */ }
            }
            turn.stopped(process == null || processConfirmedStopped);
            if (prepared != null) prepared.close();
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

    /** 只取最新完整问答，按时间正序回放。 */
    private String replayTranscript(AgentMemoryRuntime.Turn turn) {
        var accepted = new ArrayList<String>();
        int total = 0;
        var history = turn.history();
        var inputs = new HashMap<String, List<Input>>();
        if (control != null && !history.isEmpty()) {
            for (var input : mapper.inputsForRuns(history.stream().map(pair -> pair.runId()).toList())) {
                if ("DELIVERED".equals(input.status())) inputs.computeIfAbsent(input.runId(), k -> new ArrayList<>()).add(input);
            }
        }
        for (var pair : history) {
            if (!StringUtils.hasText(pair.question()) || !StringUtils.hasText(pair.answer())) continue;
            String question = pair.question();
            question += AgentChatControl.additions(inputs.getOrDefault(pair.runId(),List.of()));
            int length = question.length() + pair.answer().length() + 64;
            if (total + length > REPLAY_BUDGET_CHARS) break;
            total += length;
            accepted.add("使用者：" + question + "\n\n数字员工：" + pair.answer() + "\n\n");
        }
        return String.join("", accepted.reversed());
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
        private final AgentMemoryRuntime.Turn turn;
        private final boolean timeline;
        private final Map<String, AgentChatProgress.Call> calls = new LinkedHashMap<>();
        private final Set<String> summaries = new java.util.HashSet<>();

        private CliEvents(AgentRunEntity run, String owner, String attempt, AgentMemoryRuntime.Turn turn) {
            this.turn = turn;
            this.run = run;
            this.timeline = progress != null && progress.active(run);
            this.runId = run.id();
            this.owner = owner;
            this.attempt = attempt;
            this.messageId = run.messageId();
        }

        private List<Input> initial = List.of();

        @Override public void started() {
            if (timeline) progress.modelStarted(run, attempt);
            for (var input : initial) steeringReceipt(input.id(), true);
        }

        @Override public void steeringAccepted(String id) {
            if (control != null) control.accepted(runId, owner, id);
        }

        @Override public void steeringReceipt(String id, boolean delivered) {
            if (control != null) control.receipt(runId,owner,id,delivered);
        }

        @Override public void publicSummary(String id, String text) {
            turn.progress();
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
            turn.progress();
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
            turn.progress();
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
            turn.progress();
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
