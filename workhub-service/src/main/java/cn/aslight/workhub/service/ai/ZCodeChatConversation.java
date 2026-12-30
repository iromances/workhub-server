package cn.aslight.workhub.service.ai;

import cn.aslight.workhub.mcp.security.ServerFileContentMasker;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * REQ-5e0a9e11 T-04：ZCode 对话会话（app-server 协议），参照 {@link ZCodeTaskConversation} 的任务会话实现。
 * 与任务会话的差异（T-00 实测口径）：
 * - 有原生会话标识时先 session/resume {sessionId}（第一参数形态），失败置 {@link #resumeFailed()} 由执行器改走回放兜底；
 * - session/create 绝不传 toolAllowlist（空 allowlist 会禁用工具，模型将伪造记忆写入，见 Design §1 实测第 2 条），
 *   也不传输出 schema、不要求写结果文件，关闭标题生成；
 * - MCP：配置了 MCP 时 session/create 与 session/resume 都带上 workhub_task——会话的工具集只认这两个请求自带的
 *   清单（会话级服务器不随会话持久化），mcp/list(connect) 仅作连接预检（CLI 0.18.3 实测）；
 * - model.streaming 的文本 delta 累积为整段快照经 {@link ChatConversation.Listener#delta} 回调（T-00 实测：流式文本
 *   为 model.streaming 事件 {assistantMessageId, delta, done, kind}，message.upserted 不出现）；
 * - tool.updated(kind=scheduled) 经 {@link ChatConversation.Listener#activity} 回调；
 * - turn.completed 的 response 与已累积文本合并为最终回复；turn.failed 按失败处理。
 * - 后台子代理（REQ-8537152e v1.5）：主会话启动后台子代理后可能先把本轮结束，CLI 会在子代理返回结果后自行发起续接轮次
 *   （inputId 不是平台的）。还有后台子代理在跑时本类不收口，保持进程等续接轮次消费完它们的结果再收口；
 *   子代理的启动与结束由 CLI 作为 session.updated 事件原样转来，启动与结束都带 status（启动 running，结束 completed、
 *   failed、stopped 或 cancelled），见 {@link #trackSubagent(JsonNode)}。
 */
public final class ZCodeChatConversation implements ChatConversation {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(ZCodeChatConversation.class);
    /**
     * 每次进入等待后等后台子代理结果的上限：超过后以阶段性回复收口，不让轮次无限挂着。
     * 联调与 2026-12-20 的真实轮次里，单个子代理最长跑了约 16 分钟，这里留出一倍余量。
     */
    static final long DEFAULT_BACKGROUND_WAIT_MILLIS = 30 * 60 * 1000L;
    /** 后台任务已成功结束，给 CLI 留出发送紧随其后的续接事件的时间。 */
    private static final long RESULT_DELIVERY_GRACE_MILLIS = 2_000L;
    private static final String WAITING_BACKGROUND = "WAITING_BACKGROUND";
    /** 子代理还没结束的 status；CLI 0.18.4 实测启动是 running，结束是 completed、failed、stopped、cancelled。 */
    private static final Set<String> SUBAGENT_RUNNING = Set.of("running", "pending", "queued", "starting");
    /** 会话内 MCP 服务器名与工具暴露前缀；session/create 不会连接 mcpServers，须显式 mcp/list connect。 */
    private static final String MCP_SERVER_NAME = "workhub_task";
    private final ObjectMapper json;
    private final PathWork work;
    private final String resumeSessionId;
    private final Map<String, Object> selection;
    private final String message;
    private final String mcpUrl;
    private final String token;
    private final ChatConversation.Listener listener;
    private final String inputId = UUID.randomUUID().toString();
    private final java.util.Set<String> steering = new java.util.HashSet<>();

    public synchronized boolean canSteer() {
        return "RUNNING".equals(phase) && turnId != null && !continuation;
    }

    /** v4 的 accepted 只确认命令入站。仅当前 turn 的 steerDrained 才证明已注入。 */
    public synchronized boolean steer(String id, String text) throws IOException {
        if (!canSteer() || !steering.add(id)) return false;
        request("wh-guide-" + id, "v4/command", Map.of("commandId", id, "clientId", "workhub",
                "sessionId", sessionId, "issuedAt", System.currentTimeMillis(), "type", "sendText",
                "payload", Map.of("text", text, "requestedDelivery", "guide")));
        return true;
    }

    private OutputStream input;
    private String sessionId;
    private String turnId;
    private volatile String phase = "NEW";

    /** 只返回本地状态机的阶段，不能在诊断里拼入客户端事件文本、参数或会话标识。 */
    public String protocolPhase() { return phase; }
    private long lastSequence;
    private final StringBuilder streamedText = new StringBuilder();
    private String finalText;
    private boolean resumeFailed;
    private final long backgroundWaitMillis;
    /** 后台子代理里已启动与已结束的（按子会话标识）；只记后台的，前台子代理在同一轮里同步等结果，拖不住本轮。 */
    private final java.util.Set<String> subagentStarts = new java.util.HashSet<>();
    private final java.util.Set<String> subagentStops = new java.util.HashSet<>();
    /** 调试留痕用：每种通知只记一次形状，免得遥测通知把日志刷满。 */
    private final Set<String> describedNotices = new java.util.HashSet<>();
    /** 当前轮是不是续接轮次（CLI 在后台子代理返回结果后自行发起）。 */
    private boolean continuation;
    private boolean resultAwaitingDelivery;
    /** 进入等待时的阶段性回复：续接轮次没有正文时作为最终回复。 */
    private String stageText;
    private Thread backgroundWatchdog;

    /** 工位 work 目录（会话创建的 workspace 身份，也决定记忆目录 slug）。 */
    record PathWork(java.nio.file.Path directory) { }

    public ZCodeChatConversation(ObjectMapper json, java.nio.file.Path workDirectory, String resumeSessionId,
                                 Map<String, Object> selection, String message, String mcpUrl, String token,
                                 ChatConversation.Listener listener) {
        this(json, new PathWork(workDirectory), resumeSessionId, selection, message, mcpUrl, token, listener);
    }

    /** 等后台子代理结果的上限由调用方给定的构造（测试用短时限验证超时收口）。 */
    public ZCodeChatConversation(ObjectMapper json, java.nio.file.Path workDirectory, String resumeSessionId,
                                 Map<String, Object> selection, String message, String mcpUrl, String token,
                                 ChatConversation.Listener listener, long backgroundWaitMillis) {
        this(json, new PathWork(workDirectory), resumeSessionId, selection, message, mcpUrl, token, listener, backgroundWaitMillis);
    }

    ZCodeChatConversation(ObjectMapper json, PathWork work, String resumeSessionId,
                          Map<String, Object> selection, String message, String mcpUrl, String token,
                          ChatConversation.Listener listener) {
        this(json, work, resumeSessionId, selection, message, mcpUrl, token, listener, DEFAULT_BACKGROUND_WAIT_MILLIS);
    }

    ZCodeChatConversation(ObjectMapper json, PathWork work, String resumeSessionId,
                          Map<String, Object> selection, String message, String mcpUrl, String token,
                          ChatConversation.Listener listener, long backgroundWaitMillis) {
        this.json = json;
        this.backgroundWaitMillis = backgroundWaitMillis;
        this.work = work;
        this.resumeSessionId = resumeSessionId;
        this.selection = selection;
        this.message = message;
        this.mcpUrl = mcpUrl;
        this.token = token;
        this.listener = listener == null ? new ChatConversation.Listener() {
            @Override public void delta(String text) { }
            @Override public void activity(String kind, String label, String detail) { }
        } : listener;
    }

    @Override public boolean unlimitedResultMessages() { return true; }

    @Override public String sessionId() { return sessionId; }

    @Override public String resultText() {
        if (finalText == null) throw new IllegalStateException("ZCode 对话尚未返回回复");
        return finalText;
    }

    @Override public boolean resumeFailed() { return resumeFailed; }

    @Override
    public synchronized void start(OutputStream stream) throws IOException {
        if (!"NEW".equals(phase)) throw invalid("会话已启动");
        input = stream;
        if (resumeSessionId != null && !resumeSessionId.isBlank()) {
            // T-00 实测：session/resume 传 {sessionId} 即可跨进程续接，不要求 workspace 参数。
            phase = "RESUME";
            request("wh-resume", "session/resume", resumeParameters());
            return;
        }
        phase = "CREATE";
        request("wh-create", "session/create", createParameters());
    }

    /** 续接参数：会话标识；会话级 MCP 服务器不随会话持久化，配置了 MCP 时随请求重新带上，否则续接后模型拿不到 workhub 工具。 */
    private Map<String, Object> resumeParameters() {
        var parameters = new LinkedHashMap<String, Object>();
        parameters.put("sessionId", resumeSessionId);
        if (mcpUrl != null) parameters.put("mcpServers", List.of(mcpServer()));
        return parameters;
    }

    /**
     * 新建会话参数：模式、模型、推理档位与任务会话一致；绝不带 toolAllowlist。
     * mcpServers 决定会话的工具集：配置了 MCP 时带上 workhub_task；传空表时 CLI 回报已连接但工具不进会话，
     * 模型拿不到任何 workhub 工具（CLI 0.18.3 实测）。未配置 MCP 时传空表。
     */
    private Map<String, Object> createParameters() {
        var parameters = new LinkedHashMap<String, Object>();
        parameters.put("workspace", Map.of("workspacePath", work.directory().toString(), "workspaceKey", work.directory().toString()));
        parameters.put("mode", "yolo");
        parameters.put("model", selection);
        parameters.put("thoughtLevel", json.valueToTree(selection).path("options").path("reasoningLevel").asText());
        parameters.put("titleGenerationEnabled", false);
        parameters.put("dynamicWorkflowEnabled", false);
        parameters.put("offPeakToolEnabled", false);
        parameters.put("mcpServers", mcpUrl == null ? List.of() : List.of(mcpServer()));
        return parameters;
    }

    @Override
    public synchronized String accept(JsonNode message) throws IOException {
        if (!message.isObject()) throw invalid("协议消息不是对象");
        if (message.has("method") && message.has("id")) {
            reverseRequest(message);
            return null;
        }
        if (message.has("id")) {
            String rpcId = message.path("id").asText("");
            if (rpcId.startsWith("wh-guide-")) {
                String id = rpcId.substring("wh-guide-".length());
                var result = message.path("result");
                if (!steering.contains(id)) return null;
                if (!message.hasNonNull("error") && id.equals(result.path("commandId").asText())
                        && "accepted".equals(result.path("status").asText())) {
                    listener.steeringAccepted(id);
                } else {
                    steering.remove(id);
                    listener.steeringReceipt(id, false);
                }
                return null;
            }
            response(message);
            return null;
        }
        String method = message.path("method").asText();
        if (!"session/event".equals(method)) {
            // state.updated 等通知不参与收口；调试时每种留一次消息形状，便于核对协议里与后台任务有关的消息
            if (log.isDebugEnabled() && describedNotices.add(method)) {
                log.debug("ZCode session notification ignored (once per method). method={}, params={}", method, shape(message.path("params")));
            }
            return null;
        }
        JsonNode event = message.path("params");
        if (sessionId == null || !sessionId.equals(event.path("sessionId").asText())) throw invalid("事件不属于本次会话");
        if (!event.path("seq").isIntegralNumber() || event.path("seq").asLong() <= lastSequence) throw invalid("事件顺序无效");
        lastSequence = event.path("seq").asLong();
        String type = event.path("type").asText();
        JsonNode payload = event.path("payload");
        if ("session.updated".equals(type) || "subagent.lifecycle".equals(type)) {
            trackSubagent(payload);
            return null;
        }
        if ("turn.started".equals(type)) {
            if (WAITING_BACKGROUND.equals(phase)) {
                // 续接轮次：CLI 在后台子代理返回结果后自行发起，inputId 不是本平台的，turnId 是新的
                if (event.path("turnId").asText().isBlank()) throw invalid("续接轮次缺少标识");
                turnId = event.path("turnId").asText();
                continuation = true;
                resultAwaitingDelivery = false;
                cancelBackgroundWatchdog();
                streamedText.setLength(0);
                phase = "RUNNING";
                log.info("ZCode 续接轮次开始：后台子代理的结果已返回，仍在运行的还有 {} 个", backgroundRunning());
                return "ZCode 在后台子代理返回结果后继续处理";
            }
            if (!"SEND".equals(phase) && !"RUNNING".equals(phase)) throw invalid("未提交消息却收到运行事件");
            if (!inputId.equals(payload.path("inputId").asText()) || event.path("turnId").asText().isBlank()) throw invalid("运行身份不匹配");
            turnId = event.path("turnId").asText();
            listener.started();
            return "ZCode 已开始处理消息";
        }
        if ("turn.steerDrained".equals(type) && turnId != null
                && turnId.equals(payload.path("targetTurnId").asText())) {
            for (var pending : payload.path("pendingInputIds")) {
                String id = pending.asText();
                if (id.startsWith("queue_")) id = id.substring(6);
                if (steering.remove(id)) listener.steeringReceipt(id,true);
            }
            return null;
        }
        if ("turn.failed".equals(type)) {
            requireTurn(event);
            cancelBackgroundWatchdog();
            throw invalid("对话执行失败；错误类型 " + safeCode(payload.path("error").path("code").asText()) + errorDetail(payload.path("error")));
        }
        if ("turn.completed".equals(type)) {
            requireTurn(event);
            if (!"success".equals(payload.path("resultType").asText())) {
                cancelBackgroundWatchdog();
                throw invalid("对话未成功完成：" + safeCode(payload.path("resultType").asText()) + errorDetail(payload.path("error")));
            }
            // 实际协议允许后台任务先结束，主轮完成后再由 CLI 另起一轮投递结果。
            int running = backgroundRunning();
            if (running > 0 || (resultAwaitingDelivery && !payload.path("backgroundSubagentResultConsumed").asBoolean(false))) {
                return waitForBackground(payload, running);
            }
            cancelBackgroundWatchdog();
            complete(payload);
            return null;
        }
        // 正文只接受协议明确的文本事件。没有完整公开说明时仅展示执行阶段。
        if ("model.streaming".equals(type)) {
            if (!"RUNNING".equals(phase) && !"SEND".equals(phase) && !WAITING_BACKGROUND.equals(phase)) throw invalid("未提交消息却收到流式事件");
            JsonNode delta = payload.path("delta");
            String kind = payload.path("kind").asText("");
            if ("reasoning_summary".equals(kind) && "public".equals(payload.path("visibility").asText(""))
                    && payload.path("done").asBoolean(false) && payload.path("text").isString()) {
                // 只接受明确的整段文本，绝不单独展示最后一个 delta。
                listener.publicSummary(payload.path("summaryId").asText(""), payload.path("text").asText());
                return null;
            }
            if (delta.isString() && (kind.isBlank() || "text_delta".equals(kind) || "text".equals(kind))) {
                streamedText.append(delta.asText());
                listener.delta(streamedText.toString());
            }
            return null;
        }
        if ("tool.updated".equals(type)) {
            String action = payload.path("kind").asText("");
            String name = payload.path("toolName").asText("");
            // 不可识别的 MCP 回执（包括缺少名称的结束事件）不能再建一条本地调用。
            if (java.util.Set.of("Bash", "Shell", "Read", "Write", "Edit", "Glob", "Grep", "WebSearch", "Agent").contains(name)
                    && payload.path("server").asText("").isBlank()) {
                String status = switch (action) {
                    case "running", "started" -> "RUNNING";
                    case "completed", "succeeded" -> payload.path("isError").asBoolean(false) ? "FAILED" : "SUCCEEDED";
                    case "failed" -> "FAILED";
                    case "cancelled" -> "CANCELLED";
                    default -> null;
                };
                if (status != null) listener.operation(payload.path("toolCallId").asText(""),
                        payload.path("parentToolCallId").asText(""), name, status);
            }
            if (!"scheduled".equals(action)) return null;
            if (name.isBlank()) throw invalid("工具活动缺少工具名");
            listener.activity("TOOL", name, payload.path("kind").asText());
            return "ZCode 正在调用 " + name;
        }
        // usage.delta、session.updated、session.resumed、session.persisted、compaction.terminal 等事件不参与收尾判断。
        return null;
    }

    /** turn.completed 的 response 与已收到的流式文本合并为回复：优先终值 response，缺省回落累积快照。 */
    private void complete(JsonNode payload) throws IOException {
        String response = payload.has("response") && payload.path("response").isString() ? payload.path("response").asText() : null;
        String text = response != null && !response.isBlank() ? response : streamedText.toString();
        // 续接轮次可能没有正文（报告已经通过工具提交）：沿用进入等待时的阶段性回复
        if (text.isBlank() && stageText != null && !stageText.isBlank()) text = stageText;
        if (text.isBlank()) throw invalid("对话回复为空");
        finalText = text;
        phase = "COMPLETE";
        // EOF 触发 CLI 正常资源清理；主执行器仍等待进程树全部结束才接受结果。
        input.close();
    }

    /**
     * 主会话本轮已结束，后台子代理仍在运行或其结果可能还未送达，等 CLI 发起续接。
     * 本轮的回复作为阶段性回复留给使用者看，续接轮次没有正文时也用它收口。
     */
    private String waitForBackground(JsonNode payload, int running) {
        String response = payload.has("response") && payload.path("response").isString() ? payload.path("response").asText() : "";
        if (!response.isBlank()) stageText = response;
        else if (stageText == null || stageText.isBlank()) stageText = streamedText.toString();
        streamedText.setLength(0);
        phase = WAITING_BACKGROUND;
        if (running == 0) {
            armBackgroundWatchdog(Math.min(backgroundWaitMillis, RESULT_DELIVERY_GRACE_MILLIS));
            return "后台子代理已完成，等待主会话接收结果";
        }
        armBackgroundWatchdog(backgroundWaitMillis);
        log.info("ZCode 主会话已结束本轮，还有 {} 个后台子代理在运行；保持进程，等 CLI 在它们返回结果后发起续接轮次", running);
        return "主会话已给出阶段性回复，还有 " + running + " 个后台子代理在运行，等它们的结果返回后继续";
    }

    /** 还在跑的子代理个数：已启动的减去已结束的。 */
    private int backgroundRunning() {
        int running = 0;
        for (String child : subagentStarts) if (!subagentStops.contains(child)) running++;
        return running;
    }

    /**
     * 子代理的启动或结束，按子会话标识对账。CLI 0.18.4 把会话事件原样作为 session.updated 转来，同一件事会来两条：
     * 子代理自己的一条（带 agentId、background、status）与后台任务清单的一条（taskKind=subagent，带 status）。
     * 启动与结束都带 status：启动是 running，结束是 completed、failed、stopped 或 cancelled。事件类型是 subagent.lifecycle 时以 phase 为准。
     *
     * <p>状态看不懂（没有 status，也不是已知的结束标志）时按还在跑处理：多等一轮有看门狗兜底，少等会掐掉还在工作的子代理。
     */
    private void trackSubagent(JsonNode payload) {
        String child = payload.path("childSessionId").asText("");
        if (child.isBlank()) return;
        if (!payload.path("background").asBoolean(false) && !"subagent".equals(payload.path("taskKind").asText(""))) return;
        String status = payload.path("status").asText("");
        boolean stopped = "stopped".equals(payload.path("phase").asText("")) || payload.has("completedAt")
                || (!status.isBlank() && !SUBAGENT_RUNNING.contains(status));
        if (!stopped) {
            if (subagentStarts.add(child) && !subagentStops.contains(child)
                    && WAITING_BACKGROUND.equals(phase) && backgroundRunning() == 1) {
                // 在短暂的投递等待期内又有子代理启动，仍须等它实际结束。
                armBackgroundWatchdog(backgroundWaitMillis);
            }
        } else if (subagentStops.add(child) && subagentStarts.contains(child)) {
            // 同一后台任务会同时报告任务清单和子会话终态，按首条终态去重。
            if ("completed".equals(status)) resultAwaitingDelivery = true;
            // 续接轮次可能先于子代理的终态通知结束。最后一条终态到达后只需等待可能的续接。
            if (WAITING_BACKGROUND.equals(phase) && backgroundRunning() == 0) {
                armBackgroundWatchdog(Math.min(backgroundWaitMillis, RESULT_DELIVERY_GRACE_MILLIS));
            }
        }
        if (log.isDebugEnabled()) log.debug("ZCode subagent {}. running={}, {}", stopped ? "stopped" : "started", backgroundRunning(), describeSubagent(payload));
    }

    /** 等后台子代理结果的上限：超过后以阶段性回复收口，不让轮次无限挂着。 */
    private void armBackgroundWatchdog(long timeoutMillis) {
        cancelBackgroundWatchdog();
        backgroundWatchdog = Thread.ofVirtual().start(() -> {
            try {
                Thread.sleep(timeoutMillis);
            } catch (InterruptedException interrupted) {
                return;
            }
            giveUpWaiting(timeoutMillis);
        });
    }

    private void cancelBackgroundWatchdog() {
        if (backgroundWatchdog == null) return;
        backgroundWatchdog.interrupt();
        backgroundWatchdog = null;
    }

    private synchronized void giveUpWaiting(long timeoutMillis) {
        if (Thread.currentThread() != backgroundWatchdog || !WAITING_BACKGROUND.equals(phase)) return;
        log.warn("ZCode 等待后台子代理的结果超时，以阶段性回复收口。waitedMillis={}, running={}", timeoutMillis, backgroundRunning());
        finalText = stageText == null || stageText.isBlank() ? "等待后台子代理的结果超时，本轮没有得出结论" : stageText;
        phase = "COMPLETE";
        try {
            input.close();
        } catch (IOException ignored) {
            // 进程已经结束
        }
    }

    private static String shape(JsonNode node) {
        if (node == null || !node.isObject()) return "[]";
        java.util.List<String> keys = new java.util.ArrayList<>();
        node.properties().forEach(entry -> keys.add(entry.getKey()));
        return keys.toString();
    }

    /** 调试留痕用：只取子代理生命周期里的分类字段，不带提示词与输出内容；子会话标识的前缀都一样，只留尾段。 */
    private static String describeSubagent(JsonNode payload) {
        String child = payload.path("childSessionId").asText("");
        return "agentType=" + payload.path("agentType").asText("") + ", background=" + payload.path("background").asText("")
                + ", taskKind=" + payload.path("taskKind").asText("") + ", status=" + payload.path("status").asText("")
                + ", child=…" + (child.length() > 8 ? child.substring(child.length() - 8) : child) + ", keys=" + shape(payload);
    }

    private boolean memoryEnabled = true;

    /** 在启动之前按平台核定的本轮模式设置。 */
    public void memoryEnabled(boolean enabled) { this.memoryEnabled = enabled; }

    private void reverseRequest(JsonNode request) throws IOException {
        if ("session/requestRuntimePreferences".equals(request.path("method").asText())) {
            // 仅能读取本轮已授权的原生投影。
            send(Map.of("id", request.get("id"), "result", Map.of("nativeSearchEnhancementsEnabled", false,
                    "memoryEnabled", memoryEnabled, "askUserQuestionAutoResolutionEnabled", false, "toolSearchMode", "off")));
            return;
        }
        // 不代替人批准权限、调用桌面、执行 Shell、开启插件或提供额外认证。
        send(Map.of("id", request.get("id"), "error", Map.of("code", -32601, "message", "WorkHub chat host does not provide this capability")));
    }

    private void response(JsonNode message) throws IOException {
        if (message.has("error")) {
            if ("wh-resume".equals(message.path("id").asText())) {
                // 续接失败：置标记由执行器停止本进程后改走“新建会话 + 回放”，不算运行失败。
                resumeFailed = true;
                throw invalid("会话续接失败，将重建会话并回放对话");
            }
            throw protocolError(message);
        }
        String id = message.path("id").asText();
        JsonNode result = message.path("result");
        switch (id) {
            case "wh-resume" -> {
                if (!"RESUME".equals(phase)) throw invalid("续接应答时序错误");
                // resume result 返回全量消息历史；会话标识缺省时沿用请求标识（T-00 实测其有效）。
                String resumed = result.path("sessionId").asText(result.path("session").path("sessionId").asText());
                sessionId = resumed == null || resumed.isBlank() ? resumeSessionId : resumed;
                phase = "SUBSCRIBE";
                request("wh-subscribe", "session/subscribe", Map.of("sessionId", sessionId, "deliveryKind", "desktop-continuous", "includeSnapshot", false));
            }
            case "wh-create" -> {
                if (!"CREATE".equals(phase) || !"ZCode Protocol".equals(result.path("protocol").path("name").asText())
                        || result.path("protocol").path("version").asInt() != 1) throw invalid("会话创建协议不兼容");
                sessionId = result.path("session").path("sessionId").asText();
                if (sessionId == null || sessionId.isBlank() || sessionId.length() > 200) throw invalid("会话标识缺失");
                JsonNode actual = result.path("settings").path("model").path("current");
                if (!actual.isObject() || !sameModel(actual) || !json.valueToTree(selection).path("options").equals(actual.path("options"))) throw invalid("CLI 切换了指定模型");
                phase = "SUBSCRIBE";
                request("wh-subscribe", "session/subscribe", Map.of("sessionId", sessionId, "deliveryKind", "desktop-continuous", "includeSnapshot", false));
            }
            case "wh-subscribe" -> {
                if (!"SUBSCRIBE".equals(phase) || !sessionId.equals(result.path("sessionId").asText()) || !result.path("events").isArray()) throw invalid("事件订阅失败");
                lastSequence = result.path("eventSeq").asLong();
                if (mcpUrl == null) {
                    phase = "SEND";
                    sendMessage();
                    return;
                }
                // 连接预检：会话已按创建/续接参数自带 workhub_task；显式连接一次确认可达且暴露了工具，否则终止本轮。
                phase = "MCP_CONNECT";
                request("wh-mcp", "mcp/list", Map.of(
                        "workspace", Map.of("workspacePath", work.directory().toString(), "workspaceKey", work.directory().toString()),
                        "mcpServers", List.of(mcpServer()), "mode", "connect"));
            }
            case "wh-mcp" -> {
                if (!"MCP_CONNECT".equals(phase)) throw invalid("MCP 连接应答时序错误");
                JsonNode status = result.path("statuses").path(MCP_SERVER_NAME);
                if (!"connected".equals(status.path("status").asText()) || status.path("toolCount").asInt(0) < 1)
                    throw invalid("workhub_task MCP 连接失败（"
                            + (status.isMissingNode() ? "服务器未注册" : "status=" + status.path("status").asText() + ", toolCount=" + status.path("toolCount").asInt(0)) + "）");
                phase = "SEND";
                sendMessage();
            }
            case "wh-send" -> {
                if (!"SEND".equals(phase) || !sessionId.equals(result.path("sessionId").asText()) || !result.path("accepted").asBoolean()) throw invalid("消息未被接受");
                phase = "RUNNING";
            }
            default -> throw invalid("收到未知协议响应");
        }
    }

    private Map<String, Object> mcpServer() {
        var server = new LinkedHashMap<String, Object>();
        server.put("name", MCP_SERVER_NAME);
        server.put("type", "http");
        server.put("url", mcpUrl);
        server.put("headers", List.of(Map.of("name", "Authorization", "value", "Bearer " + token)));
        server.put("isolation", "session");
        server.put("timeoutMs", 300000);
        server.put("alwaysLoad", true);
        return server;
    }

    private void sendMessage() throws IOException {
        var parameters = new LinkedHashMap<String, Object>();
        parameters.put("sessionId", sessionId);
        parameters.put("inputId", inputId);
        parameters.put("modelSelection", selection);
        parameters.put("content", message);
        request("wh-send", "session/send", parameters);
    }

    private boolean sameModel(JsonNode actual) {
        return selection.get("providerId").equals(actual.path("providerId").asText()) && selection.get("modelId").equals(actual.path("modelId").asText());
    }

    private void requireTurn(JsonNode event) {
        // 续接轮次由 CLI 发起，inputId 不是本平台的，只认 turnId
        if ((!"RUNNING".equals(phase) && !"SEND".equals(phase)) || turnId == null || !turnId.equals(event.path("turnId").asText())
                || (!continuation && !inputId.equals(event.path("payload").path("inputId").asText()))) throw invalid("终态不属于本次对话");
    }

    private IllegalArgumentException protocolError(JsonNode message) {
        String method = switch (message.path("id").asText()) {
            case "wh-create" -> "session/create";
            case "wh-resume" -> "session/resume";
            case "wh-subscribe" -> "session/subscribe";
            case "wh-mcp" -> "mcp/list";
            case "wh-send" -> "session/send";
            default -> "unknown";
        };
        JsonNode error = message.path("error");
        log.warn("ZCode protocol rejected phase={} method={} rpcCode={}", phase, method,
                error.path("code").isInt() ? error.path("code").asInt() : 0);
        String detail = error.path("message").asText("");
        if (token != null && !token.isBlank()) detail = detail.replace(token, "[REDACTED]");
        detail = new ServerFileContentMasker().mask(detail).replaceAll("\\s+", " ").trim();
        if (detail.length() > 120) detail = detail.substring(0, 120) + "…";
        return invalid("协议请求被拒绝，" + method + "，阶段 " + phase + "，错误码 "
                + safeCode(error.path("code").asText()) + (detail.isBlank() ? "" : "：" + detail));
    }

    private void request(String id, String method, Object params) throws IOException { send(Map.of("id", id, "method", method, "params", params)); }
    private void send(Object value) throws IOException { input.write((json.writeValueAsString(value) + "\n").getBytes(StandardCharsets.UTF_8)); input.flush(); }
    private static String safeCode(String code) { return code != null && code.matches("[A-Za-z0-9_-]{1,80}") ? code : "unknown"; }
    private static IllegalArgumentException invalid(String reason) { return new IllegalArgumentException("ZCode " + reason); }

    /**
     * CLI 转述的上游错误说明，跟在错误类型后面：服务端日志记它，执行器也把它经 cause 链带进轮次的失败原因，
     * 批次和事件页上才看得出是限流还是别的问题。与协议请求被拒绝时的处理一致：去掉本轮令牌，过掩码器，压成一行并截断；
     * 没有说明时返回空串。
     */
    private String errorDetail(JsonNode error) {
        String detail = error.path("message").asText("");
        if (detail.isBlank()) return "";
        if (token != null && !token.isBlank()) detail = detail.replace(token, "[REDACTED]");
        detail = new ServerFileContentMasker().mask(detail).replaceAll("\\s+", " ").trim();
        if (detail.length() > 160) detail = detail.substring(0, 160) + "…";
        return detail.isBlank() ? "" : "：" + detail;
    }
}
