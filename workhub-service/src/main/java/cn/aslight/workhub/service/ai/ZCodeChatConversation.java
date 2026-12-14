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
 */
public final class ZCodeChatConversation implements ChatConversation {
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
    private OutputStream input;
    private String sessionId;
    private String turnId;
    private String phase = "NEW";
    private long lastSequence;
    private final StringBuilder streamedText = new StringBuilder();
    private final StringBuilder streamedThinking = new StringBuilder();
    private long thinkingSegmentStartedNanos;
    private long thinkingAccumulatedMillis;
    private String finalText;
    private boolean resumeFailed;

    /** 工位 work 目录（会话创建的 workspace 身份，也决定记忆目录 slug）。 */
    record PathWork(java.nio.file.Path directory) { }

    public ZCodeChatConversation(ObjectMapper json, java.nio.file.Path workDirectory, String resumeSessionId,
                                 Map<String, Object> selection, String message, String mcpUrl, String token,
                                 ChatConversation.Listener listener) {
        this(json, new PathWork(workDirectory), resumeSessionId, selection, message, mcpUrl, token, listener);
    }

    ZCodeChatConversation(ObjectMapper json, PathWork work, String resumeSessionId,
                          Map<String, Object> selection, String message, String mcpUrl, String token,
                          ChatConversation.Listener listener) {
        this.json = json;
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
            response(message);
            return null;
        }
        if (!"session/event".equals(message.path("method").asText())) return null;
        JsonNode event = message.path("params");
        if (sessionId == null || !sessionId.equals(event.path("sessionId").asText())) throw invalid("事件不属于本次会话");
        if (!event.path("seq").isIntegralNumber() || event.path("seq").asLong() <= lastSequence) throw invalid("事件顺序无效");
        lastSequence = event.path("seq").asLong();
        String type = event.path("type").asText();
        JsonNode payload = event.path("payload");
        if ("turn.started".equals(type)) {
            if (!"SEND".equals(phase) && !"RUNNING".equals(phase)) throw invalid("未提交消息却收到运行事件");
            if (!inputId.equals(payload.path("inputId").asText()) || event.path("turnId").asText().isBlank()) throw invalid("运行身份不匹配");
            turnId = event.path("turnId").asText();
            return "ZCode 已开始处理消息";
        }
        if ("turn.failed".equals(type)) {
            requireTurn(event);
            throw invalid("对话执行失败；错误类型 " + safeCode(payload.path("error").path("code").asText()));
        }
        if ("turn.completed".equals(type)) {
            requireTurn(event);
            if (!"success".equals(payload.path("resultType").asText())) throw invalid("对话未成功完成：" + safeCode(payload.path("resultType").asText()));
            complete(payload);
            return null;
        }
        // 流式文本与思维链：model.streaming 负载 {assistantMessageId, delta, done, kind}；
        // text_delta 累积正文，reasoning_start/reasoning_delta/reasoning_end 累积思考内容与思考耗时（不含工具执行间隙）。
        if ("model.streaming".equals(type)) {
            if (!"RUNNING".equals(phase) && !"SEND".equals(phase)) throw invalid("未提交消息却收到流式事件");
            JsonNode delta = payload.path("delta");
            String kind = payload.path("kind").asText("");
            if ("reasoning_start".equals(kind)) {
                if (thinkingSegmentStartedNanos == 0L) thinkingSegmentStartedNanos = System.nanoTime();
                if (!streamedThinking.isEmpty() && streamedThinking.charAt(streamedThinking.length() - 1) != '\n') {
                    streamedThinking.append("\n\n");
                }
                return null;
            }
            if ("reasoning_delta".equals(kind)) {
                if (delta.isString() && !delta.asText().isEmpty()) {
                    if (thinkingSegmentStartedNanos == 0L) thinkingSegmentStartedNanos = System.nanoTime();
                    streamedThinking.append(delta.asText());
                    listener.thinking(streamedThinking.toString(), currentThinkingMillis());
                }
                return null;
            }
            if ("reasoning_end".equals(kind)) {
                if (thinkingSegmentStartedNanos > 0L) {
                    thinkingAccumulatedMillis += Math.max(0L, (System.nanoTime() - thinkingSegmentStartedNanos) / 1_000_000L);
                    thinkingSegmentStartedNanos = 0L;
                }
                if (!streamedThinking.isEmpty()) {
                    listener.thinking(streamedThinking.toString(), Math.max(1L, thinkingAccumulatedMillis));
                }
                return null;
            }
            if (delta.isString() && (kind.isBlank() || kind.contains("text"))) {
                streamedText.append(delta.asText());
                listener.delta(streamedText.toString());
            }
            return null;
        }
        if ("tool.updated".equals(type) && "scheduled".equals(payload.path("kind").asText())) {
            String name = payload.path("toolName").asText();
            if (name.isBlank()) throw invalid("工具活动缺少工具名");
            listener.activity("TOOL", name, payload.path("kind").asText());
            return "ZCode 正在调用 " + name;
        }
        // usage.delta、session.updated、session.resumed、session.persisted、compaction.terminal 等事件不参与收尾判断。
        return null;
    }

    private long currentThinkingMillis() {
        long live = thinkingSegmentStartedNanos > 0L ? Math.max(0L, (System.nanoTime() - thinkingSegmentStartedNanos) / 1_000_000L) : 0L;
        return Math.max(1L, thinkingAccumulatedMillis + live);
    }

    /** turn.completed 的 response 与已收到的流式文本合并为回复：优先终值 response，缺省回落累积快照。 */
    private void complete(JsonNode payload) throws IOException {
        if (thinkingSegmentStartedNanos > 0L) {
            thinkingAccumulatedMillis += Math.max(0L, (System.nanoTime() - thinkingSegmentStartedNanos) / 1_000_000L);
            thinkingSegmentStartedNanos = 0L;
            if (!streamedThinking.isEmpty()) listener.thinking(streamedThinking.toString(), Math.max(1L, thinkingAccumulatedMillis));
        }
        String response = payload.has("response") && payload.path("response").isString() ? payload.path("response").asText() : null;
        String text = response != null && !response.isBlank() ? response : streamedText.toString();
        if (text.isBlank()) throw invalid("对话回复为空");
        finalText = text;
        phase = "COMPLETE";
        // EOF 触发 CLI 正常资源清理；主执行器仍等待进程树全部结束才接受结果。
        input.close();
    }

    private void reverseRequest(JsonNode request) throws IOException {
        if ("session/requestRuntimePreferences".equals(request.path("method").asText())) {
            // REQ-5e0a9e11：对话会话保留原生记忆（memoryEnabled=true，ZCode 原生读写平台记忆目录），其余桌面宿主能力关闭。
            send(Map.of("id", request.get("id"), "result", Map.of("nativeSearchEnhancementsEnabled", false,
                    "memoryEnabled", true, "askUserQuestionAutoResolutionEnabled", false, "toolSearchMode", "off")));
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
        if ((!"RUNNING".equals(phase) && !"SEND".equals(phase)) || turnId == null || !turnId.equals(event.path("turnId").asText())
                || !inputId.equals(event.path("payload").path("inputId").asText())) throw invalid("终态不属于本次对话");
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
}
