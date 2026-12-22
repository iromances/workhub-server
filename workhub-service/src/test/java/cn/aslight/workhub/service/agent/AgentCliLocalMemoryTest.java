package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.config.McpProperties;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.service.ai.*;
import cn.aslight.workhub.service.runtime.HostTools;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 仅显式选择该测试才使用已安装程序。临时配置、本机合成模型，不读宿主的账号资料。 */
@EnabledOnOs(OS.MAC)
@EnabledIfSystemProperty(named = "workhub.test.isolated", matches = "true")
@Timeout(100)
class AgentCliLocalMemoryTest extends AgentChatExecutionFixture {
    private static final String MODEL = "fixture-model";
    private static final String SENTINEL = marker();
    private static final String OTHER = marker();
    private static final String PROD = marker();
    private static final String PEER = marker();
    private static final java.util.regex.Pattern MARKER = java.util.regex.Pattern.compile("PROBE-[0-9a-f-]{36}");

    private static String marker() { return "PROBE-" + UUID.randomUUID(); }

    // 模拟网关只回显实际请求中的唯一随机标记。未命中或混入多个范围时不返回预期答案。
    private static String answer(String input) {
        var hits = MARKER.matcher(input).results().map(java.util.regex.MatchResult::group).distinct().toList();
        return hits.size() == 1 ? hits.getFirst() : "UNKNOWN";
    }
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private HttpServer server;
    private volatile LocalMemoryMcp tools;
    private static final String CALL = "{\"name\":\"saved\",\"content\":\"MCP-SAVED-LOCAL\"}";

    @AfterEach void shutdown() { if (server != null) server.stop(0); }

    @Test void zcodeWithSyntheticLoopbackModel() throws Exception { verifyChannel(true); }
    @Test void codexWithSyntheticLoopbackModel() throws Exception { verifyChannel(false); }

    private void verifyChannel(boolean zcode) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 10);
        server.createContext("/mcp", exchange -> tools.handle(exchange));
        server.createContext("/", exchange -> {
            try (exchange) {
                var body = json.readTree(exchange.getRequestBody().readNBytes(2_000_000));
                if (!("Bearer fixture-only").equals(exchange.getRequestHeaders().getFirst("Authorization"))
                        || !MODEL.equals(body.path("model").asText())) {
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                requests.add(body.toString());
                String toolName = null;
                if (tools != null && tools.turn != null && requests.size() == 1) {
                    for (var function : body.path("tools")) {
                        var name = (zcode ? function.path("function") : function).path("name").asText();
                        if ("mcp__workhub_task".equals(name) && function.toString().contains("memory_save")) toolName = "memory_save";
                        if (name.endsWith("memory_save")) toolName = name;
                    }
                }
                var response = zcode ? chatCompletion(body.toString(), toolName) : responses(toolName, answer(body.toString()));
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(AgentMemoryFiles.bytes(response));
            }
        });
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
        var provider = providers.getEnabledById(1L);
        provider.setChannelType("CLI");
        provider.setCliType(zcode ? "ZCODE" : "CODEX");
        provider.setDefaultModel(zcode ? "fixture/" + MODEL : MODEL);
        provider.setDefaultReasoningLevel(zcode ? "disabled" : "low");
        if (zcode) {
            var personal = workspaceRoot.resolve("fixture-provider.json");
            var builtin = Path.of("/Applications/ZCode.app/Contents/resources/config/provider/zcode-builtin.json");
            var rule = Map.of("providerId", "fixture", "providerName", "Local", "config",
                    Map.of("group", "standard-personal", "access", Map.of("type", "api-key", "apiKey", "fixture-only"),
                    "api", Map.of("type", "openai-chat-completions", "baseUrl", base), "personalModelIds", List.of(MODEL)));
            Files.write(personal, json.writeValueAsBytes(Map.of("schemaVersion", 1, "config",
                    Map.of("providerConfigRules", Map.of("providerRules", List.of(rule))))));
            provider.setCliPersonalConfigPath(personal.toString());
            provider.setCliBuiltinConfigPath(builtin.toString());
            provider.setCliCommand("zcode");
            provider.setCliRuntimeCommand(HostTools.executable("node"));
        } else {
            provider.setCliCommand(HostTools.executable("codex"));
            provider.setApiBaseUrl(base);
            provider.setApiKey("test-placeholder");
            when(providers.resolveApiKey(1L)).thenReturn("fixture-only");
        }
        AgentCliProtocol protocol = zcode ? new ZCodeAgentCliProtocol(new ZCodeCliClient(json)) : new CodexAgentCliProtocol(json);
        var cli = new AgentChatExecutionService(mapper, store, workspaces, memory, mock(AiGatewayClient.class),
                List.of(protocol), broadcaster, json, new McpProperties(), "", "8080", "");
        var scope = new AgentScope("BL000012", "TEST");
        var prod = new AgentScope("BL000012", "PROD");
        var peer = new AgentScope("BL000013", "TEST");
        var business = new cn.aslight.workhub.model.project.BusinessLineEntity();
        business.setBusinessLineCode(peer.businessLineCode());
        business.setSupportedEnvironments("TEST,PROD");
        business.setEnabled(true);
        when(lines.findByCode(peer.businessLineCode())).thenReturn(business);
        var created = workbench.create(new AgentSaveRequest(null, new AgentConfiguration("隔离测试",
                "仅回答问题", 1L, provider.getDefaultModel(), List.of(scope, prod, peer), null)), "owner");
        var agent = workbench.setEnabled(created.id(), created.version(), true, "owner");
        memory.create(agent.id(), new AgentMemoryEntryResponse.CreateRequest("unrelated", "通用项", "fact", OTHER), "owner");
        importFromOldRoot(agent.id(), scope, SENTINEL);
        memory.create(agent.id(), new AgentMemoryEntryResponse.CreateRequest("approved", "巡检标记", "fact", PROD),
                "owner", prod, 2L, "prod");
        memory.create(agent.id(), new AgentMemoryEntryResponse.CreateRequest("approved", "巡检标记", "fact", PEER),
                "owner", peer, 3L, "peer");
        String conversation = conversations.create(agent.id(), new AgentConversationCreateRequest(
                "隔离验证", null, null, scope), "owner").id();
        String first = ask(cli, agent.id(), conversation, SENTINEL, "first");
        String resumed = ask(cli, agent.id(), conversation, SENTINEL, "second");
        assertEquals(first, resumed, "同边界原生续接");
        for (var pair : List.of(prod, peer)) {
            String separate = conversations.create(agent.id(),
                    new AgentConversationCreateRequest("同名条目核对", null, null, pair), "owner").id();
            assertNotEquals(first, ask(cli, agent.id(), separate, pair.equals(prod) ? PROD : PEER, pair.equals(prod) ? "prod" : "peer"));
            assertTrue(requests.stream().noneMatch(input -> input.contains(SENTINEL) || input.contains("OLD-UNUSED-ROW")
                    || input.contains("(obsolete.md)")));
        }
        String replacement = marker();
        memory.create(agent.id(), new AgentMemoryEntryResponse.CreateRequest("added", "新增", "fact", "LOCAL-ADDED"),
                "owner", scope, 4L, "add");
        memory.update(agent.id(), "approved", new AgentMemoryEntryResponse.UpdateRequest("巡检标记", "fact", replacement),
                "owner", scope, 5L, "replace");
        memory.delete(agent.id(), "obsolete", "owner", scope, 6L, "delete");
        reopenMemoryStore();
        cli = new AgentChatExecutionService(mapper, store, workspaces, memory, mock(AiGatewayClient.class),
                List.of(protocol), broadcaster, json, new McpProperties(), "", "8080", "");
        assertEquals(List.of("added", "approved"), memory.list(agent.id(), "owner", scope).stream()
                .map(AgentMemoryEntryResponse::name).sorted().toList());
        String other = conversations.create(agent.id(), new AgentConversationCreateRequest(
                "全新会话", null, null, scope), "owner").id();
        assertNotEquals(first, ask(cli, agent.id(), other, replacement, "new"));
        assertTrue(requests.stream().noneMatch(r -> r.contains(SENTINEL) || r.contains("OLD-UNUSED-ROW")
                || r.contains("(obsolete.md)")), "不复用前会话、删除项及旧正文");
        assertTrue(requests.stream().anyMatch(r -> r.contains(zcode ? "(added.md)" : "LOCAL-ADDED")));
        requests.clear();
        String endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp";
        var withMcp = new AgentChatExecutionService(mapper, store, workspaces, memory, mock(AiGatewayClient.class),
                List.of(protocol), broadcaster, json, new McpProperties(), LocalMemoryMcp.KEY, "8080", endpoint);
        conversations.send(agent.id(), other, new AgentMessageSendRequest("使用本轮记忆工具保存测试材料", "save"), "owner");
        var run = store.claim();
        tools = new LocalMemoryMcp(memory, new AgentMcpAuthentication(mapper, json, clock), run.toolToken());
        withMcp.execute(run.id(), run.ownerToken());
        assertEquals("COMPLETED", store.get(run.id()).status(), () -> tools.methods().toString());
        assertNotNull(tools.operation, () -> tools.methods().toString());
        assertTrue(requests.stream().anyMatch(r -> r.contains("STAGED")));
        assertTrue(requests.stream().noneMatch(r -> r.contains(OTHER) || r.contains(PROD) || r.contains(PEER)
                || r.contains(LocalMemoryMcp.KEY) || r.contains(AgentMcpAuthentication.PREFIX)
                || r.contains(tools.turn) || r.contains("fixture-only")));
        assertTrue(store.events(run.id()).stream().anyMatch(e -> "MEMORY_COMMITTED".equals(e.kind())
                && e.payloadJson().contains(tools.operation)));
        assertTrue(memory.list(agent.id(), "owner", scope).stream().anyMatch(row -> "MCP-SAVED-LOCAL".equals(row.content())));
        assertTrue(memory.list(agent.id(), "owner").stream().noneMatch(row -> "MCP-SAVED-LOCAL".equals(row.content())));
        assertNull(mapper.memoryBinding(other).sessionStore(), "变更后不能继续使用旧会话存储");
        trace(run.id(), agent.id(), other, "save", zcode ? "ZCODE" : "CODEX", tools.operation);
    }

    private String ask(AgentChatExecutionService cli, String agent, String conversation, String expected, String key) {
        requests.clear();
        conversations.send(agent, conversation, new AgentMessageSendRequest("我的巡检标记是什么？", key), "owner");
        var run = store.claim();
        cli.execute(run.id(), run.ownerToken());
        var completed = store.get(run.id());
        assertEquals("COMPLETED", completed.status(), completed::errorMessage);
        assertEquals(expected, completed.resultText().strip(), "从本次实际模型输入提取回复");
        for (var marker : List.of(SENTINEL, OTHER, PROD, PEER)) {
            if (!marker.equals(expected)) assertTrue(requests.stream().noneMatch(input -> input.contains(marker)));
        }
        assertFalse(requests.isEmpty());
        assertTrue(requests.stream().noneMatch(r -> r.contains(OTHER) || r.contains("fixture-only")));
        assertTrue(requests.stream().anyMatch(r -> r.contains(expected)), "仅正文中的标记进入本机模型请求");
        assertNotNull(mapper.memoryBinding(conversation).sessionStore(), "原生会话持久化");
        String nativeId = mapper.findConversation(conversation).nativeSessionId();
        assertNotNull(nativeId);
        assertTrue(store.events(run.id()).stream().noneMatch(event -> event.payloadJson().contains(expected)
                || event.payloadJson().contains(run.toolToken())));
        trace(run.id(), agent, conversation, key, mapper.findConversation(conversation).cliType(), nativeId);
        return nativeId;
    }

    /** 只记录合成标识的短摘要和长度，绝不导出会话、正文、令牌或请求全文。 */
    private void trace(String run, String agent, String chat, String probe, String channel, String evidence) {
        var head = memoryStore.head(agent);
        var selection = store.events(run).stream().filter(e -> "MEMORY_SELECTION".equals(e.kind())).findFirst();
        long micros = selection.map(e -> json.readTree(e.payloadJson()).path("micros").asLong()).orElse(-1L);
        int chars = selection.map(e -> json.readTree(e.payloadJson()).path("characters").asInt()).orElse(-1);
        System.out.printf(Locale.ROOT, "MEMORY_CLI %s %s agent=%s chat=%s run=%s evidence=%s generation=%d "
                        + "version=%s calls=%d jsonChars=%d selectedChars=%d micros=%d%n",
                channel, probe, tag(agent), tag(chat), tag(run), tag(evidence), head.generation(), tag(head.currentVersionId()),
                requests.size(), requests.stream().mapToInt(String::length).sum(), chars, micros);
    }

    private static String tag(String id) { return AgentMemoryFiles.hash(id).substring(0, 12); }

    /** 让模拟模型根据实际收到的原生索引发起一次 Read，正文及路径都不由用户消息提供。 */
    private String chatCompletion(String input, String tool) throws IOException {
        List<?> chunks;
        int end = input.indexOf("/memory/MEMORY.md (user's auto-memory");
        int start = input.lastIndexOf("Contents of /", end);
        if (tool != null) {
            var function = Map.of("name", tool, "arguments", CALL);
            var call = Map.of("index", 0, "type", "function", "id", "call_save", "function", function);
            chunks = List.of(Map.of("index", 0, "delta", Map.of("role", "assistant", "tool_calls", List.of(call))),
                    Map.of("index", 0, "delta", Map.of(), "finish_reason", "tool_calls"));
        } else if (requests.size() == 1 && end > start && start >= 0 && input.contains("(approved.md)")) {
            Path path = Path.of(input.substring(start + "Contents of ".length(), end), "memory/approved.md").normalize();
            if (!path.startsWith(workspaceRoot.toRealPath().resolve(".agent-turns"))) throw new IOException("合成目录不匹配");
            var function = Map.of("name", "Read", "arguments", json.writeValueAsString(Map.of("file_path", path.toString())));
            var call = Map.of("index", 0, "type", "function", "id", "call_" + AgentMemoryFiles.id(), "function", function);
            chunks = List.of(Map.of("index", 0, "delta", Map.of("role", "assistant", "tool_calls", List.of(call))),
                    Map.of("index", 0, "delta", Map.of(), "finish_reason", "tool_calls"));
        } else {
            chunks = List.of(Map.of("index", 0, "delta", Map.of("role", "assistant", "content", answer(input))),
                    Map.of("index", 0, "delta", Map.of(), "finish_reason", "stop"));
        }
        var s = new StringBuilder();
        for (var chunk : chunks) {
            s.append("data: ").append(json.writeValueAsString(Map.of("id", "chatcmpl-fixture", "object",
                    "chat.completion.chunk", "model", MODEL, "created", 1, "choices", List.of(chunk)))).append("\n\n");
        }
        return s + "data: [DONE]\n\n";
    }

    private String responses(String tool, String answer) {
        var item = Map.of("id", "msg_1", "type", "message", "role", "assistant", "status", "completed",
                "content", List.of(Map.of("type", "output_text", "text", answer, "annotations", List.of())));
        var call = Map.of("id", "fc_1", "type", "function_call", "call_id", "call_1", "status", "completed",
                "namespace", "mcp__workhub_task", "name", Objects.toString(tool, ""), "arguments", CALL);
        List<?> events = tool != null ? List.of(
                Map.of("type", "response.created", "response", Map.of("id", "resp_call", "status", "in_progress")),
                Map.of("type", "response.output_item.added", "output_index", 0, "item", call),
                Map.of("type", "response.output_item.done", "output_index", 0, "item", call),
                Map.of("type", "response.completed", "response", Map.of("id", "resp_call", "status", "completed", "output", List.of(call)))
        ) : List.of(
                Map.of("type", "response.created", "response", Map.of("id", "resp_1", "status", "in_progress")),
                Map.of("type", "response.output_item.added", "output_index", 0, "item", item),
                Map.of("type", "response.output_text.delta", "item_id", "msg_1", "output_index", 0, "content_index", 0, "delta", answer),
                Map.of("type", "response.output_item.done", "output_index", 0, "item", item),
                Map.of("type", "response.completed", "response", Map.of("id", "resp_1", "status", "completed", "output", List.of(item))));
        var s = new StringBuilder();
        for (var event : events) s.append("event: ").append(((Map<?, ?>) event).get("type")).append("\ndata: ")
                .append(json.writeValueAsString(event)).append("\n\n");
        return s.toString();
    }
}
