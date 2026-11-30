package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.service.ai.ChatConversation;
import cn.aslight.workhub.service.ai.ZCodeChatConversation;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** REQ-5e0a9e11 T-04：ZCode 对话会话协议（create/resume、流式事件、活动回调、续接失败信号、反向请求答复）。 */
class ZCodeChatConversationTest {
    private final ObjectMapper json = new ObjectMapper();

    private static Map<String, Object> selection() {
        return Map.of("providerId", "fixture", "modelId", "glm-test", "options", Map.of("reasoningLevel", "disabled"));
    }

    private static final class Recorded implements ChatConversation.Listener {
        final List<String> deltas = new ArrayList<>();
        final List<String[]> activities = new ArrayList<>();

        @Override public void delta(String text) { deltas.add(text); }
        @Override public void activity(String kind, String label, String detail) { activities.add(new String[]{kind, label, detail}); }
    }

    private static JsonNode parse(String line) { return new ObjectMapper().readTree(line); }

    /** 会话创建成功应答（模型/推理档位与选择一致）。 */
    private static String createResult() {
        return "{\"id\":\"wh-create\",\"result\":{\"protocol\":{\"name\":\"ZCode Protocol\",\"version\":1},"
                + "\"session\":{\"sessionId\":\"sess-1\"},\"settings\":{\"model\":{\"current\":{\"providerId\":\"fixture\","
                + "\"modelId\":\"glm-test\",\"options\":{\"reasoningLevel\":\"disabled\"}}}}}}";
    }

    @Test
    void createFlowStreamsDeltasActivitiesAndFinalResponse() throws Exception {
        var events = new Recorded();
        var conversation = new ZCodeChatConversation(json, java.nio.file.Path.of("C:\\workhub\\agent-1\\work").normalize(),
                null, selection(), "看下今早的账务差异", null, null, events);
        var out = new ByteArrayOutputStream();
        conversation.start(stub(out));
        var createRequest = request(out);
        assertEquals("session/create", createRequest.path("method").asText());
        var createParams = createRequest.path("params");
        assertEquals("yolo", createParams.path("mode").asText());
        assertEquals(false, createParams.path("titleGenerationEnabled").asBoolean());
        assertTrue(createParams.has("mcpServers"), "create 必须显式携带 mcpServers（空表）");
        assertTrue(createParams.path("mcpServers").isArray() && createParams.path("mcpServers").isEmpty());
        assertFalse(createParams.has("toolAllowlist"), "对话 create 绝不传 toolAllowlist（空 allowlist 会禁用工具）");
        assertFalse(createParams.has("outputSchema"));
        // 创建应答 → 订阅
        assertNull(conversation.accept(parse(createResult())));
        assertEquals("session/subscribe", request(out).path("method").asText());
        assertNull(conversation.accept(parse("{\"id\":\"wh-subscribe\",\"result\":{\"sessionId\":\"sess-1\",\"events\":[],\"eventSeq\":0}}")));
        var sendRequest = request(out);
        assertEquals("session/send", sendRequest.path("method").asText());
        assertEquals("看下今早的账务差异", sendRequest.path("params").path("content").asText());
        String inputId = sendRequest.path("params").path("inputId").asText();
        assertFalse(inputId.isBlank());
        assertNull(conversation.accept(parse("{\"id\":\"wh-send\",\"result\":{\"sessionId\":\"sess-1\",\"accepted\":true}}")));
        assertEquals("ZCode 已开始处理消息", conversation.accept(event(1, "turn.started", Map.of("inputId", inputId))));
        // 流式 delta（kind=text_delta）累积为整段快照
        assertNull(conversation.accept(event(2, "model.streaming", Map.of("assistantMessageId", "m1", "delta", "已核", "done", false, "kind", "text_delta"))));
        assertEquals(List.of("已核"), events.deltas);
        assertNull(conversation.accept(event(3, "model.streaming", Map.of("assistantMessageId", "m1", "delta", "对 12 条规则", "done", true, "kind", "text_delta"))));
        assertEquals(List.of("已核", "已核对 12 条规则"), events.deltas);
        // 非文本类 delta 不累积
        assertNull(conversation.accept(event(4, "model.streaming", Map.of("assistantMessageId", "m1", "delta", "reasoning", "kind", "thinking"))));
        assertEquals(2, events.deltas.size());
        // 工具活动
        assertEquals("ZCode 正在调用 mcp__workhub_task__search_business_logs",
                conversation.accept(event(5, "tool.updated", Map.of("toolName", "mcp__workhub_task__search_business_logs", "kind", "scheduled"))));
        assertEquals(1, events.activities.size());
        assertEquals("TOOL", events.activities.getFirst()[0]);
        assertEquals("mcp__workhub_task__search_business_logs", events.activities.getFirst()[1]);
        // turn.completed：response 优先于累积文本
        assertNull(conversation.accept(event(6, "turn.completed",
                Map.of("resultType", "success", "response", "已核对 12 条规则，结论如下", "inputId", inputId))));
        assertEquals("已核对 12 条规则，结论如下", conversation.resultText());
        assertEquals("sess-1", conversation.sessionId());
        assertFalse(conversation.resumeFailed());
    }

    @Test
    void resumeFlowUsesFirstArgumentFormAndKeepsSessionId() throws Exception {
        var conversation = new ZCodeChatConversation(json, java.nio.file.Path.of("/srv/workhub/agent-1/work"),
                "sess-existing", selection(), "第二轮问题", null, null, new Recorded());
        var out = new ByteArrayOutputStream();
        conversation.start(stub(out));
        var resumeRequest = request(out);
        assertEquals("session/resume", resumeRequest.path("method").asText());
        // T-00 实测的第一参数形态：只传 {sessionId}
        assertEquals("sess-existing", resumeRequest.path("params").path("sessionId").asText());
        assertEquals(1, resumeRequest.path("params").size());
        assertNull(conversation.accept(parse("{\"id\":\"wh-resume\",\"result\":{\"sessionId\":\"sess-existing\",\"messages\":[]}}")));
        assertEquals("sess-existing", conversation.sessionId());
        assertEquals("session/subscribe", request(out).path("method").asText());
        assertNull(conversation.accept(parse("{\"id\":\"wh-subscribe\",\"result\":{\"sessionId\":\"sess-existing\",\"events\":[],\"eventSeq\":0}}")));
        // 无 MCP 配置时直接发送消息
        assertEquals("session/send", request(out).path("method").asText());
    }

    @Test
    void resumeErrorMarksFallbackInsteadOfHardFailure() throws Exception {
        var conversation = new ZCodeChatConversation(json, java.nio.file.Path.of("/srv/workhub/agent-1/work"),
                "sess-gone", selection(), "问题", null, null, new Recorded());
        var out = new ByteArrayOutputStream();
        conversation.start(stub(out));
        assertEquals("session/resume", request(out).path("method").asText());
        var error = assertThrows(IllegalArgumentException.class, () -> conversation.accept(
                parse("{\"id\":\"wh-resume\",\"error\":{\"code\":-32000,\"message\":\"session not found\"}}")));
        assertTrue(conversation.resumeFailed(), "resume 失败须置兜底标记而非运行失败");
        assertTrue(error.getMessage().contains("会话续接失败"));
    }

    @Test
    void reverseRequestsAnswerPreferencesAndRefuseOthers() throws Exception {
        var events = new Recorded();
        var conversation = new ZCodeChatConversation(json, java.nio.file.Path.of("/srv/workhub/agent-1/work"),
                null, selection(), "问题", null, null, events);
        var out = new ByteArrayOutputStream();
        conversation.start(stub(out));
        assertEquals("session/create", request(out).path("method").asText());
        assertNull(conversation.accept(parse("{\"id\":7,\"method\":\"session/requestRuntimePreferences\",\"params\":{}}")));
        var answer = request(out);
        assertEquals(7, answer.path("id").asInt());
        // 对话通道：保留原生记忆（memoryEnabled=true），关闭桌面宿主专属能力
        assertTrue(answer.path("result").path("memoryEnabled").asBoolean());
        assertFalse(answer.path("result").path("nativeSearchEnhancementsEnabled").asBoolean());
        assertFalse(answer.path("result").path("askUserQuestionAutoResolutionEnabled").asBoolean());
        assertEquals("off", answer.path("result").path("toolSearchMode").asText());
        // 其余反向请求按不支持应答
        assertNull(conversation.accept(parse("{\"id\":8,\"method\":\"shell/requestApproval\",\"params\":{}}")));
        var refusal = request(out);
        assertEquals(8, refusal.path("id").asInt());
        assertEquals(-32601, refusal.path("error").path("code").asInt());
    }

    @Test
    void failedTurnRaisesProtocolError() throws Exception {
        var conversation = new ZCodeChatConversation(json, java.nio.file.Path.of("/srv/workhub/agent-1/work"),
                null, selection(), "问题", null, null, new Recorded());
        var out = new ByteArrayOutputStream();
        conversation.start(stub(out));
        assertEquals("session/create", request(out).path("method").asText());
        assertNull(conversation.accept(parse(createResult())));
        assertEquals("session/subscribe", request(out).path("method").asText());
        assertNull(conversation.accept(parse("{\"id\":\"wh-subscribe\",\"result\":{\"sessionId\":\"sess-1\",\"events\":[],\"eventSeq\":0}}")));
        String inputId = request(out).path("params").path("inputId").asText();
        assertNull(conversation.accept(parse("{\"id\":\"wh-send\",\"result\":{\"sessionId\":\"sess-1\",\"accepted\":true}}")));
        assertEquals("ZCode 已开始处理消息", conversation.accept(event(1, "turn.started", Map.of("inputId", inputId))));
        var failure = assertThrows(IllegalArgumentException.class, () ->
                conversation.accept(event(2, "turn.failed", Map.of("error", Map.of("code", "PROVIDER_503"), "inputId", inputId))));
        assertTrue(failure.getMessage().contains("PROVIDER_503"));
    }

    private static java.io.OutputStream stub(ByteArrayOutputStream out) {
        return new java.io.OutputStream() {
            @Override public void write(int b) throws IOException { out.write(b); }
            @Override public void close() { /* keep open across multiple sends */ }
        };
    }

    /** 弹出缓冲中的第一条请求（保留后续行），便于按序断言。 */
    private static JsonNode request(ByteArrayOutputStream out) {
        String text = out.toString(StandardCharsets.UTF_8);
        int newline = text.indexOf('\n');
        String first = newline >= 0 ? text.substring(0, newline) : text.stripTrailing();
        out.reset();
        if (newline >= 0) out.writeBytes(text.substring(newline + 1).getBytes(StandardCharsets.UTF_8));
        return parse(first);
    }

    private static JsonNode event(long seq, String type, Object payload) {
        return parse("{\"jsonrpc\":\"2.0\",\"method\":\"session/event\",\"params\":{\"sessionId\":\"sess-1\",\"seq\":" + seq
                + ",\"turnId\":\"turn-1\",\"type\":\"" + type + "\",\"payload\":"
                + new ObjectMapper().writeValueAsString(payload) + "}}");
    }
}
