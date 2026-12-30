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

/** REQ-5e0a9e11 T-04：ZCode 对话会话协议（create/resume、流式事件、活动回调、续接失败信号、反向请求答复、workhub_task 随会话带入）；REQ-8537152e v1.5：后台子代理与 CLI 续接轮次。 */
class ZCodeChatConversationTest {
    private final ObjectMapper json = new ObjectMapper();
    private static final String MCP_URL = "http://127.0.0.1:8080/api/mcp/runtime";
    private static final String TOKEN = "test-mcp-token";
    private static final String SUBSCRIBE_SESS_1 = "{\"id\":\"wh-subscribe\",\"result\":{\"sessionId\":\"sess-1\",\"events\":[],\"eventSeq\":0}}";
    private static final String MCP_CONNECTED = "{\"id\":\"wh-mcp\",\"result\":{\"statuses\":{\"workhub_task\":{\"status\":\"connected\",\"toolCount\":36}}}}";

    private static Map<String, Object> selection() {
        return Map.of("providerId", "fixture", "modelId", "glm-test", "options", Map.of("reasoningLevel", "disabled"));
    }

    private static final class Recorded implements ChatConversation.Listener {
        final List<String> deltas = new ArrayList<>();
        final List<String[]> activities = new ArrayList<>();
        @Override public void steeringAccepted(String id) { progress.add(id + ":accepted"); }
        @Override public void steeringReceipt(String id, boolean ok) { progress.add(id + ":" + ok); }
        final List<String> progress = new ArrayList<>();

        @Override public void publicSummary(String id, String text) { progress.add(id + ":" + text); }
        @Override public void operation(String id, String parent, String name, String status) {
            progress.add(id + ":" + name + ":" + status);
        }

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
        assertTrue(createParams.has("mcpServers"), "未配置 MCP 时 create 仍显式携带 mcpServers（空表）");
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
        assertTrue(events.progress.isEmpty());
        conversation.accept(event(6, "model.streaming", Map.of("kind", "reasoning_text_delta", "delta", "private")));
        conversation.accept(event(7, "model.streaming", Map.of("kind", "reasoning_summary", "delta", "private-part", "done", false)));
        conversation.accept(event(8, "model.streaming", Map.of("kind", "reasoning_summary", "summaryId", "s", "text", "公开说明", "visibility", "public", "done", true)));
        conversation.accept(event(9, "tool.updated", Map.of("toolName", "Read", "toolCallId", "t", "kind", "failed")));
        conversation.accept(event(10, "tool.updated", Map.of("toolCallId", "orphan", "kind", "completed")));
        assertEquals(2, events.deltas.size());
        assertEquals(List.of("s:公开说明", "t:Read:FAILED"), events.progress);
        // turn.completed：response 优先于累积文本
        assertNull(conversation.accept(event(11, "turn.completed",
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

    /** 会话的工具集只认创建/续接请求自带的 MCP 清单：创建时带上 workhub_task，预检确认后发送。 */
    @Test
    void createWithMcpCarriesWorkhubTaskServerThenPrechecksAndSends() throws Exception {
        var conversation = new ZCodeChatConversation(json, java.nio.file.Path.of("/srv/workhub/agent-1/work"),
                null, selection(), "查下系统预警", MCP_URL, TOKEN, new Recorded());
        var out = new ByteArrayOutputStream();
        conversation.start(stub(out));
        var createRequest = request(out);
        assertEquals("session/create", createRequest.path("method").asText());
        assertWorkhubServer(createRequest.path("params").path("mcpServers"));
        assertFalse(createRequest.path("params").has("toolAllowlist"));
        assertNull(conversation.accept(parse(createResult())));
        assertEquals("session/subscribe", request(out).path("method").asText());
        assertNull(conversation.accept(parse(SUBSCRIBE_SESS_1)));
        var precheck = request(out);
        assertEquals("mcp/list", precheck.path("method").asText());
        assertEquals("connect", precheck.path("params").path("mode").asText());
        assertWorkhubServer(precheck.path("params").path("mcpServers"));
        assertNull(conversation.accept(parse(MCP_CONNECTED)));
        var sendRequest = request(out);
        assertEquals("session/send", sendRequest.path("method").asText());
        assertEquals("查下系统预警", sendRequest.path("params").path("content").asText());
    }

    /** 会话级 MCP 服务器不随会话持久化：续接请求须重新带上 workhub_task，否则第二轮起模型拿不到 workhub 工具。 */
    @Test
    void resumeWithMcpCarriesWorkhubTaskServerAgain() throws Exception {
        var conversation = new ZCodeChatConversation(json, java.nio.file.Path.of("/srv/workhub/agent-1/work"),
                "sess-existing", selection(), "第二轮问题", MCP_URL, TOKEN, new Recorded());
        var out = new ByteArrayOutputStream();
        conversation.start(stub(out));
        var resumeRequest = request(out);
        assertEquals("session/resume", resumeRequest.path("method").asText());
        assertEquals("sess-existing", resumeRequest.path("params").path("sessionId").asText());
        assertWorkhubServer(resumeRequest.path("params").path("mcpServers"));
        assertEquals(2, resumeRequest.path("params").size(), "续接参数按严格校验只带 sessionId 与 mcpServers");
        assertNull(conversation.accept(parse("{\"id\":\"wh-resume\",\"result\":{\"sessionId\":\"sess-existing\",\"messages\":[]}}")));
        assertEquals("sess-existing", conversation.sessionId());
        assertEquals("session/subscribe", request(out).path("method").asText());
        assertNull(conversation.accept(parse("{\"id\":\"wh-subscribe\",\"result\":{\"sessionId\":\"sess-existing\",\"events\":[],\"eventSeq\":0}}")));
        var precheck = request(out);
        assertEquals("mcp/list", precheck.path("method").asText());
        assertWorkhubServer(precheck.path("params").path("mcpServers"));
        assertNull(conversation.accept(parse(MCP_CONNECTED)));
        var sendRequest = request(out);
        assertEquals("session/send", sendRequest.path("method").asText());
        assertEquals("第二轮问题", sendRequest.path("params").path("content").asText());
    }

    /** 连接预检未暴露工具时终止本轮，不把消息发给一个拿不到 workhub 工具的会话。 */
    @Test
    void precheckWithoutToolsFailsBeforeSend() throws Exception {
        var conversation = new ZCodeChatConversation(json, java.nio.file.Path.of("/srv/workhub/agent-1/work"),
                null, selection(), "查下系统预警", MCP_URL, TOKEN, new Recorded());
        var out = new ByteArrayOutputStream();
        conversation.start(stub(out));
        request(out);
        assertNull(conversation.accept(parse(createResult())));
        request(out);
        assertNull(conversation.accept(parse(SUBSCRIBE_SESS_1)));
        assertEquals("mcp/list", request(out).path("method").asText());
        var failure = assertThrows(IllegalArgumentException.class, () -> conversation.accept(
                parse("{\"id\":\"wh-mcp\",\"result\":{\"statuses\":{\"workhub_task\":{\"status\":\"connected\",\"toolCount\":0}}}}")));
        assertTrue(failure.getMessage().contains("workhub_task MCP 连接失败"), failure.getMessage());
    }

    /** 会话参数里的 workhub_task 服务器：HTTP 传输、平台令牌、会话级隔离并常驻加载。 */
    private static void assertWorkhubServer(JsonNode servers) {
        assertEquals(1, servers.size(), "只带 workhub_task 一个服务器");
        var server = servers.get(0);
        assertEquals("workhub_task", server.path("name").asText());
        assertEquals("http", server.path("type").asText());
        assertEquals(MCP_URL, server.path("url").asText());
        assertEquals("Authorization", server.path("headers").get(0).path("name").asText());
        assertEquals("Bearer " + TOKEN, server.path("headers").get(0).path("value").asText());
        assertEquals("session", server.path("isolation").asText());
        assertTrue(server.path("alwaysLoad").asBoolean());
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
        assertEquals("ZCode 对话执行失败；错误类型 PROVIDER_503", failure.getMessage(), "上游没有给说明时只有错误类型");

        // 上游给了说明时跟在类型后面（供服务端日志定位）：压成一行并截断，去掉两端的空白
        var explained = new ZCodeChatConversation(json, java.nio.file.Path.of("/srv/workhub/agent-1/work"),
                null, selection(), "问题", null, null, new Recorded());
        var explainedOut = new ByteArrayOutputStream();
        explained.start(stub(explainedOut));
        assertEquals("session/create", request(explainedOut).path("method").asText());
        assertNull(explained.accept(parse(createResult())));
        assertEquals("session/subscribe", request(explainedOut).path("method").asText());
        assertNull(explained.accept(parse("{\"id\":\"wh-subscribe\",\"result\":{\"sessionId\":\"sess-1\",\"events\":[],\"eventSeq\":0}}")));
        String explainedInput = request(explainedOut).path("params").path("inputId").asText();
        assertNull(explained.accept(parse("{\"id\":\"wh-send\",\"result\":{\"sessionId\":\"sess-1\",\"accepted\":true}}")));
        explained.accept(event(1, "turn.started", Map.of("inputId", explainedInput)));
        var withDetail = assertThrows(IllegalArgumentException.class, () -> explained.accept(event(2, "turn.failed",
                Map.of("error", Map.of("code", 1210, "message", "  参数 thinking 非法，\n请检查文档 "), "inputId", explainedInput))));
        assertEquals("ZCode 对话执行失败；错误类型 1210：参数 thinking 非法， 请检查文档", withDetail.getMessage());
    }

    // ---- 后台子代理：主会话先结束本轮时不收口，等 CLI 发起的续接轮次（REQ-8537152e v1.5） ----
    // 事件形状取自 CLI 0.18.4 实测（2026-12-20，批次 #22）：同一件事来两条——子代理自己的一条与后台任务清单的一条，启动与结束都带 status。

    private static final long LONG_WAIT = 5 * 60 * 1000L;

    /** 建会话、订阅并发送消息，返回平台的 inputId；之后处于 RUNNING 之前的 SEND 阶段。 */
    @Test void guideRequiresDrainOnTheOriginalTurn() throws Exception {
        var listener = new Recorded();
        var cli = new ZCodeChatConversation(json,java.nio.file.Path.of("."),null,selection(),"原任务",null,null,listener);
        var out = new ByteArrayOutputStream();
        send(cli,out);
        assertTrue(cli.steer("i1","改查三"));
        var sent = request(out);
        assertEquals("v4/command",sent.path("method").asText());
        assertEquals("guide",sent.path("params").path("payload").path("requestedDelivery").asText());
        cli.accept(json.valueToTree(Map.of("id","wh-guide-i1","result",Map.of("commandId","i1","status","accepted"))));
        assertEquals(List.of("i1:accepted"), listener.progress);
        cli.accept(event(2,"turn.steerDrained",Map.of("targetTurnId","other","pendingInputIds",List.of("queue_i1"))));
        assertEquals(List.of("i1:accepted"), listener.progress);
        cli.accept(event(3,"turn.steerDrained",Map.of("targetTurnId","turn-1","pendingInputIds",List.of("queue_i1"))));
        cli.accept(json.valueToTree(Map.of("id","wh-guide-i1","result",Map.of("commandId","i1","status","accepted"))));
        assertEquals(List.of("i1:accepted", "i1:true"), listener.progress);
    }

    private String send(ZCodeChatConversation conversation, ByteArrayOutputStream out) throws IOException {
        return send(conversation, out, stub(out));
    }

    private String send(ZCodeChatConversation conversation, ByteArrayOutputStream out, java.io.OutputStream input) throws IOException {
        conversation.start(input);
        request(out);
        assertNull(conversation.accept(parse(createResult())));
        assertEquals("session/subscribe", request(out).path("method").asText());
        assertNull(conversation.accept(parse(SUBSCRIBE_SESS_1)));
        String inputId = request(out).path("params").path("inputId").asText();
        assertNull(conversation.accept(parse("{\"id\":\"wh-send\",\"result\":{\"sessionId\":\"sess-1\",\"accepted\":true}}")));
        assertEquals("ZCode 已开始处理消息", conversation.accept(event(1, "turn-1", "turn.started", Map.of("inputId", inputId))));
        return inputId;
    }

    private static Map<String, Object> spawnPayload(String child, String toolCall, boolean background) {
        return Map.ofEntries(Map.entry("agentId", "agent-x"), Map.entry("taskId", "agent-x"), Map.entry("executionId", "exec-1"),
                Map.entry("agentType", "general-purpose"), Map.entry("childSessionId", child), Map.entry("description", "核实 e1"),
                Map.entry("prompt", "只读核实"), Map.entry("parentToolCallId", toolCall), Map.entry("status", "running"),
                Map.entry("allowedTools", List.of("Read")), Map.entry("outputFile", "/tmp/task.output"), Map.entry("background", background));
    }

    /** 后台任务清单里的一条：启动后 status=running，结束后带 completedAt、cancellable=false。 */
    private static Map<String, Object> taskPayload(String child, String toolCall, String status, boolean completed) {
        Map<String, Object> payload = new java.util.LinkedHashMap<>();
        payload.put("taskId", "agent-x");
        payload.put("toolCallId", toolCall);
        payload.put("toolName", "Agent");
        payload.put("taskKind", "subagent");
        payload.put("childSessionId", child);
        payload.put("cancellable", !completed);
        payload.put("description", "核实 e1");
        payload.put("status", status);
        if (completed) payload.put("completedAt", "2026-12-20T01:50:00.000Z");
        payload.put("outputPath", "/tmp/task.output");
        payload.put("terminalId", "agent-x");
        return payload;
    }

    /** 子代理自己的结束事件：status 是 completed、failed、stopped 之一。 */
    private static Map<String, Object> stopPayload(String child, String toolCall, String status) {
        return Map.of("agentId", "agent-x", "executionId", "exec-1", "agentType", "general-purpose", "childSessionId", child,
                "parentToolCallId", toolCall, "status", status, "outputFile", "/tmp/task.output", "background", true);
    }

    /** 一次启动的完整事件：子代理自己的一条加后台任务清单的两条。 */
    private static void spawned(ZCodeChatConversation conversation, long seq, String child, String toolCall) throws IOException {
        assertNull(conversation.accept(event(seq, "turn-1", "session.updated", spawnPayload(child, toolCall, true))));
        assertNull(conversation.accept(event(seq + 1, "turn-1", "session.updated", taskPayload(child, toolCall, "running", false))));
        assertNull(conversation.accept(event(seq + 2, "turn-1", "session.updated", taskPayload(child, toolCall, "running", false))));
    }

    /** 一次结束的完整事件：后台任务清单的一条加子代理自己的一条。 */
    private static void stopped(ZCodeChatConversation conversation, long seq, String child, String toolCall) throws IOException {
        assertNull(conversation.accept(event(seq, "turn-1", "session.updated", taskPayload(child, toolCall, "cancelled", true))));
        assertNull(conversation.accept(event(seq + 1, "turn-1", "session.updated", stopPayload(child, toolCall, "completed"))));
    }

    @Test
    void backgroundSubagentsKeepTheTurnOpenUntilTheCliContinuationHasConsumedTheirResults() throws Exception {
        var events = new Recorded();
        var conversation = new ZCodeChatConversation(json, java.nio.file.Path.of("/srv/workhub/agent-1/work"), null, selection(),
                "核实这批事件", null, null, events, LONG_WAIT);
        String inputId = send(conversation, new ByteArrayOutputStream());
        // 两个后台子代理启动；主会话把阶段性回复说完就结束了本轮
        assertEquals("ZCode 正在调用 Agent",
                conversation.accept(event(2, "turn-1", "tool.updated", Map.of("toolName", "Agent", "kind", "scheduled", "toolCallId", "call-1"))));
        spawned(conversation, 3, "child-1", "call-1");
        spawned(conversation, 6, "child-2", "call-2");
        String waiting = conversation.accept(event(9, "turn-1", "turn.completed",
                Map.of("resultType", "success", "response", "4 个子代理已启动，等它们返回后汇总", "inputId", inputId)));
        assertTrue(waiting.contains("2 个后台子代理"), waiting);
        assertThrows(IllegalStateException.class, conversation::resultText, "还有子代理在跑，本轮不收口");
        // 第一个子代理结束：CLI 自行发起续接轮次，inputId 不是平台的
        stopped(conversation, 10, "child-1", "call-1");
        assertEquals("ZCode 在后台子代理返回结果后继续处理",
                conversation.accept(event(12, "turn-1b", "turn.started", Map.of("inputId", "generated-by-cli", "turnNumber", 2))));
        assertNull(conversation.accept(event(13, "turn-1b", "model.streaming",
                Map.of("assistantMessageId", "m2", "delta", "第一个结论已收到", "done", false, "kind", "text_delta"))));
        assertEquals(List.of("第一个结论已收到"), events.deltas, "续接轮次的流式文本从头累积");
        String stillWaiting = conversation.accept(event(14, "turn-1b", "turn.completed", Map.of("resultType", "success",
                "response", "还有一个子代理在跑", "inputId", "generated-by-cli", "backgroundSubagentResultConsumed", true)));
        assertTrue(stillWaiting.contains("1 个后台子代理"), stillWaiting);
        assertThrows(IllegalStateException.class, conversation::resultText);
        // 第二个子代理也结束：续接轮次提交了报告、没有正文，以最后一次阶段性回复收口
        stopped(conversation, 15, "child-2", "call-2");
        conversation.accept(event(17, "turn-1c", "turn.started", Map.of("inputId", "generated-by-cli-2")));
        assertNull(conversation.accept(event(18, "turn-1c", "turn.completed",
                Map.of("resultType", "success", "response", "", "inputId", "generated-by-cli-2", "backgroundSubagentResultConsumed", true))));
        assertEquals("还有一个子代理在跑", conversation.resultText());
        assertEquals("sess-1", conversation.sessionId());
    }

    @Test
    void aSubagentThatFinishedBeforeTheMainTurnDoesNotKeepTheTurnOpen() throws Exception {
        var conversation = new ZCodeChatConversation(json, java.nio.file.Path.of("/srv/workhub/agent-1/work"), null, selection(),
                "核实这批事件", null, null, new Recorded(), LONG_WAIT);
        String inputId = send(conversation, new ByteArrayOutputStream());
        spawned(conversation, 2, "child-1", "call-1");
        stopped(conversation, 5, "child-1", "call-1");
        // 与子代理无关的 session.updated 不影响收口
        assertNull(conversation.accept(event(7, "turn-1", "session.updated", Map.of("foo", "bar"))));
        assertNull(conversation.accept(event(8, "turn-1", "turn.completed", Map.of("resultType", "success", "response", "结论", "inputId", inputId))));
        assertEquals("结论", conversation.resultText());
    }

    /** 原生 Agent 实测先收到两个 completed，再收到父轮完成和 CLI 的后台通知续接。 */
    private static void completedEarly(ZCodeChatConversation conversation) throws IOException {
        spawned(conversation, 2, "child-1", "call-1");
        assertNull(conversation.accept(event(5, "turn-1", "session.updated", taskPayload("child-1", "call-1", "completed", true))));
        assertNull(conversation.accept(event(6, "turn-1", "session.updated", stopPayload("child-1", "call-1", "completed"))));
    }

    @Test
    void earlyBackgroundResultCanArriveInTheNextTurn() throws Exception {
        var conversation = new ZCodeChatConversation(json, java.nio.file.Path.of("/srv/workhub/agent-1/work"), null, selection(),
                "核实这批事件", null, null, new Recorded(), LONG_WAIT);
        String inputId = send(conversation, new ByteArrayOutputStream());
        completedEarly(conversation);
        assertNotNull(conversation.accept(event(7, "turn-1", "turn.completed",
                Map.of("resultType", "success", "response", "等待结果", "inputId", inputId))));
        assertThrows(IllegalStateException.class, conversation::resultText);
        conversation.accept(event(8, "turn-2", "turn.started", Map.of("inputId", "generated-by-cli", "inputSource", "background-task")));
        assertNull(conversation.accept(event(9, "turn-2", "turn.completed", Map.of("resultType", "success", "response", "最终结果",
                "inputId", "generated-by-cli", "backgroundSubagentResultConsumed", true))));
        assertEquals("最终结果", conversation.resultText());
    }

    @Test
    void alreadyConsumedBackgroundResultClosesImmediately() throws Exception {
        var conversation = new ZCodeChatConversation(json, java.nio.file.Path.of("/srv/workhub/agent-1/work"), null, selection(),
                "核实这批事件", null, null, new Recorded(), LONG_WAIT);
        String inputId = send(conversation, new ByteArrayOutputStream());
        completedEarly(conversation);
        assertNull(conversation.accept(event(7, "turn-1", "turn.completed", Map.of("resultType", "success", "response", "最终结果",
                "inputId", inputId, "backgroundSubagentResultConsumed", true))));
        assertEquals("最终结果", conversation.resultText());
    }

    @Test
    void lastChildStatusAfterContinuationShortensTheWait() throws Exception {
        var conversation = new ZCodeChatConversation(json, java.nio.file.Path.of("/srv/workhub/agent-1/work"), null,
                selection(), "核实这批事件", null, null, new Recorded(), LONG_WAIT);
        var closed = new java.util.concurrent.CountDownLatch(1);
        var out = new ByteArrayOutputStream();
        String inputId = send(conversation, out, new java.io.FilterOutputStream(out) {
            @Override public void close() { closed.countDown(); }
        });
        spawned(conversation, 2, "child-1", "call-1");
        conversation.accept(event(5, "turn-1", "turn.completed",
                Map.of("resultType", "success", "response", "等待", "inputId", inputId)));
        conversation.accept(event(6, "turn-2", "turn.started", Map.of("inputId", "from-cli")));
        conversation.accept(event(7, "turn-2", "turn.completed", Map.of("resultType", "success",
                "response", "续接结论", "inputId", "from-cli", "backgroundSubagentResultConsumed", true)));
        assertThrows(IllegalStateException.class, conversation::resultText);
        conversation.accept(event(8, "turn-1", "session.updated", taskPayload("child-1", "call-1", "completed", true)));
        conversation.accept(event(9, "turn-1", "session.updated", stopPayload("child-1", "call-1", "completed")));
        assertTrue(closed.await(5, java.util.concurrent.TimeUnit.SECONDS));
        assertEquals("续接结论", conversation.resultText());
    }

    @Test
    void olderCliWithoutContinuationOnlyWaitsForDeliveryGrace() throws Exception {
        var conversation = new ZCodeChatConversation(json, java.nio.file.Path.of("/srv/workhub/agent-1/work"), null, selection(),
                "核实这批事件", null, null, new Recorded(), LONG_WAIT);
        var closed = new java.util.concurrent.CountDownLatch(1);
        var out = new ByteArrayOutputStream();
        String inputId = send(conversation, out, new java.io.FilterOutputStream(out) {
            @Override public void close() { closed.countDown(); }
        });
        completedEarly(conversation);
        assertNotNull(conversation.accept(event(7, "turn-1", "turn.completed",
                Map.of("resultType", "success", "response", "原有结果", "inputId", inputId))));
        assertTrue(closed.await(5, java.util.concurrent.TimeUnit.SECONDS), "旧版 CLI 没有续接时不应等到长超时");
        assertEquals("原有结果", conversation.resultText());
    }

    /** 前台子代理在同一轮里同步等结果，拖不住本轮：只报了启动、还没结束也不影响收口。 */
    @Test
    void aForegroundSubagentDoesNotKeepTheTurnOpen() throws Exception {
        var conversation = new ZCodeChatConversation(json, java.nio.file.Path.of("/srv/workhub/agent-1/work"), null, selection(),
                "核实这批事件", null, null, new Recorded(), LONG_WAIT);
        String inputId = send(conversation, new ByteArrayOutputStream());
        assertNull(conversation.accept(event(2, "turn-1", "session.updated", spawnPayload("child-1", "call-1", false))));
        assertNull(conversation.accept(event(3, "turn-1", "session.updated", stopPayload("child-1", "call-1", "stopped"))));
        assertNull(conversation.accept(event(4, "turn-1", "turn.completed", Map.of("resultType", "success", "response", "结论", "inputId", inputId))));
        assertEquals("结论", conversation.resultText());
    }

    @Test
    void aFailedOrStoppedSubagentCountsAsFinished() throws Exception {
        var conversation = new ZCodeChatConversation(json, java.nio.file.Path.of("/srv/workhub/agent-1/work"), null, selection(),
                "核实这批事件", null, null, new Recorded(), LONG_WAIT);
        String inputId = send(conversation, new ByteArrayOutputStream());
        spawned(conversation, 2, "child-1", "call-1");
        spawned(conversation, 5, "child-2", "call-2");
        assertTrue(conversation.accept(event(8, "turn-1", "turn.completed", Map.of("resultType", "success", "response", "已启动", "inputId", inputId)))
                .contains("2 个后台子代理"));
        // 一个失败、一个被停止：都算结束，不再等它们
        assertNull(conversation.accept(event(9, "turn-1", "session.updated", stopPayload("child-1", "call-1", "failed"))));
        assertNull(conversation.accept(event(10, "turn-1", "session.updated", stopPayload("child-2", "call-2", "stopped"))));
        conversation.accept(event(11, "turn-1b", "turn.started", Map.of("inputId", "generated-by-cli")));
        assertNull(conversation.accept(event(12, "turn-1b", "turn.completed",
                Map.of("resultType", "success", "response", "一个失败了，一个被停止", "inputId", "generated-by-cli"))));
        assertEquals("一个失败了，一个被停止", conversation.resultText());
    }

    /** 事件类型是 subagent.lifecycle 时以 phase 为准；状态看不懂的后台子代理按还在跑处理，有看门狗兜底。 */
    @Test
    void typedLifecycleEventsFollowPhaseAndUnknownStatusCountsAsRunning() throws Exception {
        var conversation = new ZCodeChatConversation(json, java.nio.file.Path.of("/srv/workhub/agent-1/work"), null, selection(),
                "核实这批事件", null, null, new Recorded(), LONG_WAIT);
        String inputId = send(conversation, new ByteArrayOutputStream());
        assertNull(conversation.accept(event(2, "turn-1", "subagent.lifecycle",
                Map.of("phase", "spawned", "agentId", "agent-x", "childSessionId", "child-9", "background", true, "status", "running"))));
        // 没有 status 的后台子代理：按还在跑处理
        assertNull(conversation.accept(event(3, "turn-1", "session.updated",
                Map.of("agentId", "agent-y", "childSessionId", "child-10", "parentToolCallId", "call-2", "background", true))));
        assertTrue(conversation.accept(event(4, "turn-1", "turn.completed", Map.of("resultType", "success", "response", "已启动", "inputId", inputId)))
                .contains("2 个后台子代理"));
        assertNull(conversation.accept(event(5, "turn-1", "subagent.lifecycle",
                Map.of("phase", "stopped", "agentId", "agent-x", "childSessionId", "child-9", "background", true, "status", "completed"))));
        assertNull(conversation.accept(event(6, "turn-1", "session.updated",
                Map.of("agentId", "agent-y", "childSessionId", "child-10", "parentToolCallId", "call-2", "background", true, "status", "done"))));
        conversation.accept(event(7, "turn-1b", "turn.started", Map.of("inputId", "generated-by-cli")));
        assertNull(conversation.accept(event(8, "turn-1b", "turn.completed", Map.of("resultType", "success", "response", "汇总完成", "inputId", "generated-by-cli"))));
        assertEquals("汇总完成", conversation.resultText());
    }

    @Test
    void waitingGivesUpAfterTheLimitAndClosesWithTheStageReply() throws Exception {
        var conversation = new ZCodeChatConversation(json, java.nio.file.Path.of("/srv/workhub/agent-1/work"), null, selection(),
                "核实这批事件", null, null, new Recorded(), 150L);
        String inputId = send(conversation, new ByteArrayOutputStream());
        spawned(conversation, 2, "child-1", "call-1");
        conversation.accept(event(5, "turn-1", "turn.completed", Map.of("resultType", "success", "response", "阶段性回复", "inputId", inputId)));
        assertThrows(IllegalStateException.class, conversation::resultText);
        Thread.sleep(600);
        assertEquals("阶段性回复", conversation.resultText(), "超过上限后以阶段性回复收口，不让轮次无限挂着");
    }

    @Test
    void aFailedContinuationTurnFailsTheRun() throws Exception {
        var conversation = new ZCodeChatConversation(json, java.nio.file.Path.of("/srv/workhub/agent-1/work"), null, selection(),
                "核实这批事件", null, null, new Recorded(), LONG_WAIT);
        String inputId = send(conversation, new ByteArrayOutputStream());
        spawned(conversation, 2, "child-1", "call-1");
        conversation.accept(event(5, "turn-1", "turn.completed", Map.of("resultType", "success", "response", "已启动", "inputId", inputId)));
        stopped(conversation, 6, "child-1", "call-1");
        conversation.accept(event(8, "turn-1b", "turn.started", Map.of("inputId", "generated-by-cli")));
        var failure = assertThrows(IllegalArgumentException.class, () ->
                conversation.accept(event(9, "turn-1b", "turn.failed", Map.of("error", Map.of("code", "PROVIDER_503"), "inputId", "generated-by-cli"))));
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
        return event(seq, "turn-1", type, payload);
    }

    private static JsonNode event(long seq, String turnId, String type, Object payload) {
        return parse("{\"jsonrpc\":\"2.0\",\"method\":\"session/event\",\"params\":{\"sessionId\":\"sess-1\",\"seq\":" + seq
                + ",\"turnId\":\"" + turnId + "\",\"type\":\"" + type + "\",\"payload\":"
                + new ObjectMapper().writeValueAsString(payload) + "}}");
    }
}
