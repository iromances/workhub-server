package cn.aslight.workhub.service.agent;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * REQ-5e0a9e11 T-04 测试桩：以真子进程说 ZCode app-server 协议的最小对话 CLI。
 * args: {mode} {transcriptFile}——mode=create/resume-ok/resume-fail/hang/public/turn-failed；收到的 session/send content 全文写入
 * transcriptFile 供断言（resume 与回放兜底的提示词组装）。不连接任何 AI 与外部服务。
 */
public final class FakeZCodeChatCliProcess {
    private static final String SESSION_ID = "sess-fixture-chat-0001";

    public static void main(String[] args) throws Exception {
        String mode = args[0];
        Path transcript = Path.of(args[1]);
        try (var reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
             OutputStream out = System.out) {
            String line;
            long seq = 0;
            String turnId = null;
            String inputId = null;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) continue;
                var request = new tools.jackson.databind.ObjectMapper().readTree(line);
                String method = request.path("method").asText("");
                String id = request.path("id").asText("");
                switch (method) {
                    case "session/resume" -> {
                        if ("resume-fail".equals(mode)) {
                            out.write(reply(id, Map.of("error", Map.of("code", -32000, "message", "session not found"))));
                        } else {
                            out.write(reply(id, Map.of("result", Map.of("sessionId", SESSION_ID, "messages", java.util.List.of()))));
                        }
                    }
                    case "session/create" -> {
                        var requestedModel = request.path("params").path("model");
                        String providerId = requestedModel.path("providerId").asText("fixture");
                        String modelId = requestedModel.path("modelId").asText("glm-test");
                        String reasoning = requestedModel.path("options").path("reasoningLevel").asText("disabled");
                        out.write(reply(id, Map.of("result", Map.of(
                                "protocol", Map.of("name", "ZCode Protocol", "version", 1),
                                "session", Map.of("sessionId", SESSION_ID),
                                "settings", Map.of("model", Map.of("current", Map.of(
                                        "providerId", providerId, "modelId", modelId,
                                        "options", Map.of("reasoningLevel", reasoning))))))));
                    }
                    case "session/subscribe" -> out.write(reply(id, Map.of("result", Map.of(
                            "sessionId", SESSION_ID, "events", java.util.List.of(), "eventSeq", 0))));
                    case "mcp/list" -> out.write(reply(id, Map.of("result", Map.of(
                            "statuses", Map.of("workhub_task", Map.of("status", "connected", "toolCount", 3))))));
                    case "session/send" -> {
                        var params = request.path("params");
                        Files.writeString(transcript, params.path("content").asText(), StandardCharsets.UTF_8);
                        out.write(reply(id, Map.of("result", Map.of("sessionId", SESSION_ID, "accepted", true))));
                        inputId = params.path("inputId").asText();
                        turnId = "turn-1";
                        if ("hang".equals(mode)) { continue; }
                        out.write(event(++seq, SESSION_ID, turnId, inputId, "turn.started", Map.of("inputId", inputId)));
                        if ("turn-failed".equals(mode)) {
                            // 上游限流：CLI 报 turn.failed 后进程不退出，模拟读协议线程先于进程发现错误
                            out.write(event(++seq, SESSION_ID, turnId, inputId, "turn.failed", Map.of("inputId", inputId, "error", Map.of(
                                    "code", "rate_limit_error", "message", "Upstream rate limit exceeded, please retry later"))));
                            out.flush();
                            continue;
                        }
                        out.write(event(++seq, SESSION_ID, turnId, inputId, "model.streaming",
                                Map.of("assistantMessageId", "m1", "delta", "", "done", false, "kind", "reasoning_start")));
                        out.write(event(++seq, SESSION_ID, turnId, inputId, "model.streaming",
                                Map.of("assistantMessageId", "m1", "delta", "先核对规则范围，", "done", false, "kind", "reasoning_delta")));
                        out.write(event(++seq, SESSION_ID, turnId, inputId, "model.streaming",
                                Map.of("assistantMessageId", "m1", "delta", "再汇总差异结论", "done", false, "kind", "reasoning_delta")));
                        out.write(event(++seq, SESSION_ID, turnId, inputId, "model.streaming",
                                Map.of("assistantMessageId", "m1", "delta", "", "done", true, "kind", "reasoning_end")));
                        if ("public".equals(mode)) {
                            out.write(event(++seq, SESSION_ID, turnId, inputId, "model.streaming",
                                    Map.of("summaryId", "s1", "text", "已核对规则范围", "visibility", "public", "done", true, "kind", "reasoning_summary")));
                            out.write(event(++seq, SESSION_ID, turnId, inputId, "tool.updated",
                                    Map.of("toolName", "Read", "kind", "started", "toolCallId", "native-1")));
                            out.write(event(++seq, SESSION_ID, turnId, inputId, "tool.updated",
                                    Map.of("toolName", "Read", "kind", "completed", "toolCallId", "native-1")));
                            out.write(event(++seq, SESSION_ID, turnId, inputId, "tool.updated",
                                    Map.of("kind", "completed", "toolCallId", "mcp-no-name")));
                        }
                        out.write(event(++seq, SESSION_ID, turnId, inputId, "model.streaming",
                                Map.of("assistantMessageId", "m1", "delta", "已核", "done", false, "kind", "text_delta")));
                        out.write(event(++seq, SESSION_ID, turnId, inputId, "model.streaming",
                                Map.of("assistantMessageId", "m1", "delta", "对 12 条规则", "done", true, "kind", "text_delta")));
                        out.write(event(++seq, SESSION_ID, turnId, inputId, "tool.updated",
                                Map.of("toolName", "mcp__workhub_task__search_business_logs", "kind", "scheduled")));
                        out.write(event(++seq, SESSION_ID, turnId, inputId, "turn.completed",
                                Map.of("resultType", "success", "response", "已核对 12 条规则，结论如下", "inputId", inputId)));
                    }
                    case "session/requestRuntimePreferences" -> out.write(reply(id, Map.of(
                            "result", Map.of("nativeSearchEnhancementsEnabled", false, "memoryEnabled", true,
                                    "askUserQuestionAutoResolutionEnabled", false, "toolSearchMode", "off"))));
                    default -> out.write(reply(id, Map.of("error", Map.of("code", -32601, "message", "unsupported"))));
                }
                out.flush();
            }
        }
    }

    private static byte[] reply(String id, java.util.Map<String, Object> body) {
        var map = new java.util.LinkedHashMap<String, Object>();
        map.put("id", id);
        map.putAll(body);
        return (new tools.jackson.databind.ObjectMapper().writeValueAsString(map) + "\n").getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] event(long seq, String sessionId, String turnId, String inputId, String type, Object payload) {
        var params = new java.util.LinkedHashMap<String, Object>();
        params.put("sessionId", sessionId);
        params.put("seq", seq);
        params.put("turnId", turnId);
        params.put("type", type);
        params.put("payload", payload);
        var envelope = new java.util.LinkedHashMap<String, Object>();
        envelope.put("jsonrpc", "2.0");
        envelope.put("method", "session/event");
        envelope.put("params", params);
        return (new tools.jackson.databind.ObjectMapper().writeValueAsString(envelope) + "\n").getBytes(StandardCharsets.UTF_8);
    }
}
