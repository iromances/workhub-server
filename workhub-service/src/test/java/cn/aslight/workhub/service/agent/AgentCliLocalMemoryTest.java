package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.config.McpProperties;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.service.ai.*;
import cn.aslight.workhub.service.runtime.HostTools;
import cn.aslight.workhub.service.runtime.PrivateFiles;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.*;
import java.time.Clock;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.*;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 仅显式选择该测试才使用已安装程序。临时配置、本机合成模型，不读宿主的账号资料。 */
@EnabledOnOs({OS.MAC, OS.WINDOWS})
@EnabledIfSystemProperty(named = "workhub.test.isolated", matches = "true")
@Timeout(300)
class AgentCliLocalMemoryTest extends AgentChatExecutionFixture {
    private String modelId = "fixture-model";
    private boolean messagesApi;
    private boolean steering;
    private final CountDownLatch initialRequest = new CountDownLatch(1);
    private final CountDownLatch allowResponse = new CountDownLatch(1);
    private final String correction = "跳过第二项，改查第三项-" + UUID.randomUUID();

    @Test @Timeout(180)
    void zcodeSteerWhileFirstRequestIsPending() throws Exception {
        steering = true;
        modelId = "glm-5.4";
        verifyChannel(true);
    }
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
    private final String reportTitle = "隔离巡检-" + UUID.randomUUID();
    private final String scheduledInstruction = "提交定时合成巡检报告-" + UUID.randomUUID();
    private final String nestedQuestion = "仅委派合成任务-" + UUID.randomUUID();
    private final String childPrompt = "只处理本次合成探针-" + UUID.randomUUID();
    private final String childReply = "完成合成探针-" + UUID.randomUUID();
    private final String toolCall = "call_" + UUID.randomUUID();
    private final CountDownLatch parentTurnCompleted = new CountDownLatch(1);
    private volatile boolean nested;

    @AfterEach void shutdown() { if (server != null) server.stop(0); }

    // 单次测试贯穿九次独立冷启动。Windows 每次都需验证隔离、复制完整运行包并回收临时身份。
    @Test @Timeout(2400)
    void zcodeWithSyntheticLoopbackModel() throws Exception { verifyChannel(true); }
    @Test @EnabledOnOs(OS.MAC)
    void codexWithSyntheticLoopbackModel() throws Exception { verifyChannel(false); }

    /** 使用正式构造器，不注入监测脚本。供应商配置和上游均为本机合成夹具。 */
    @Test @Timeout(900)
    void zcodeNativeLaunch() throws Exception {
        modelId = "glm-5.4";
        verifyChannel(true);
    }

    @Test @Timeout(600)
    void zcodeMessagesLaunch() throws Exception {
        messagesApi = true;
        modelId = "glm-5.4";
        verifyChannel(true);
    }

    private void verifyChannel(boolean zcode) throws Exception {
        boolean nativeLaunch = modelId.equals("glm-5.4");
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 10);
        server.setExecutor(Thread::startVirtualThread);
        server.createContext("/mcp", exchange -> tools.handle(exchange));
        server.createContext("/", exchange -> {
            try (exchange) {
                var body = json.readTree(exchange.getRequestBody().readNBytes(2_000_000));
                var headers = exchange.getRequestHeaders();
                boolean authenticated = messagesApi ? "fixture-only".equals(headers.getFirst("x-api-key"))
                        : "Bearer fixture-only".equals(headers.getFirst("Authorization"));
                if (!authenticated || !modelId.equals(body.path("model").asText())) {
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                requests.add(body.toString());
                if (steering && requests.size() == 1) {
                    initialRequest.countDown();
                    try { allowResponse.await(12, TimeUnit.SECONDS); }
                    catch (InterruptedException ex) { Thread.currentThread().interrupt(); return; }
                }
                if (messagesApi && (!"/v1/messages".equals(exchange.getRequestURI().toString())
                        || !"Bearer fixture-only".equals(headers.getFirst("Authorization")))) {
                    exchange.sendResponseHeaders(403, -1);
                    return;
                }
                String toolName = null;
                if (tools != null && (!nativeLaunch || "submit_report".equals(tools.tool))
                        && requests.size() == ("submit_report".equals(tools.tool) ? 2 : 1)) {
                    for (var function : body.path("tools")) {
                        var name = (zcode && !messagesApi ? function.path("function") : function).path("name").asText();
                        if ("mcp__workhub_task".equals(name) && function.toString().contains(tools.tool)) toolName = tools.tool;
                        if (name.endsWith(tools.tool)) toolName = name;
                    }
                }
                var response = zcode ? chatCompletion(body, toolName) : responses(toolName, answer(body.toString()));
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
        String providerId = nativeLaunch ? "new-provider" : "fixture";
        provider.setDefaultModel(zcode ? providerId + "/" + modelId : modelId);
        provider.setDefaultReasoningLevel(nativeLaunch ? "max" : zcode ? "disabled" : "low");
        if (zcode) {
            var personal = workspaceRoot.resolve("fixture-provider.json");
            var rule = Map.of("providerId", providerId, "providerName", "Local", "config",
                    Map.of("group", "standard-personal", "access", Map.of("type", "api-key", "apiKey", "fixture-only"),
                    "api", Map.of("type", messagesApi ? "anthropic-messages" : "openai-chat-completions",
                            "baseUrl", base), "personalModelIds", List.of(modelId)));
            PrivateFiles.writeNew(personal, json.writeValueAsBytes(Map.of("schemaVersion", 1, "config",
                    Map.of("providerConfigRules", Map.of("providerRules", List.of(rule))))));
            provider.setCliPersonalConfigPath(personal.toString());
            // 客户端从已安装的 zcode.cjs 位置解析同一发行包的内置定义，个人配置始终指向上面的合成文件。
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
                List.of(protocol), broadcaster, json, new McpProperties(), "", "8080", "", WindowsSyntheticTrace.launcher(json));
        var scope = new AgentScope("BL000012", "TEST");
        var prod = new AgentScope("BL000012", "PROD");
        var peer = new AgentScope("BL000013", "TEST");
        var business = new cn.aslight.workhub.model.project.BusinessLineEntity();
        business.setBusinessLineCode(peer.businessLineCode());
        business.setSupportedEnvironments("TEST,PROD");
        business.setEnabled(true);
        when(lines.findByCode(peer.businessLineCode())).thenReturn(business);
        var created = workbench.create(new AgentSaveRequest(null, new AgentConfiguration("隔离测试",
                "仅回答问题", 1L, provider.getDefaultModel(), steering ? List.of(scope) : List.of(scope, prod, peer), null)), "owner");
        var agent = workbench.setEnabled(created.id(), created.version(), true, "owner");
        if (nativeLaunch) {
            var runtime = new AgentChatExecutionService(mapper, store, workspaces, memory, mock(AiGatewayClient.class),
                    List.of(protocol), broadcaster, json, new McpProperties(), LocalMemoryMcp.KEY, "8080", base.replace("/v1", "/mcp"));
            String chat = conversations.create(agent.id(), new AgentConversationCreateRequest(
                    "合成会话", null, null, null), "owner").id();
            conversations.send(agent.id(), chat, new AgentMessageSendRequest("请只回答 " + SENTINEL, "native"), "owner");
            var run = store.claim();
            tools = new LocalMemoryMcp(memory, new AgentMcpAuthentication(mapper, json, clock), run.toolToken());
            if (steering) {
                var control = new AgentChatControl(mapper, store, access, mock(AgentExecutionCoordinator.class),
                        broadcaster, mock(cn.aslight.workhub.service.mcp.AgentChatPreflight.class), json);
                org.springframework.test.util.ReflectionTestUtils.setField(conversations, "control", control);
                runtime.control = control;
                var work = java.util.concurrent.CompletableFuture.runAsync(() -> runtime.execute(run.id(), run.ownerToken()));
                try {
                    for (int n = 0; n < 450 && !work.isDone() && initialRequest.getCount() > 0; n++)
                        initialRequest.await(100, TimeUnit.MILLISECONDS);
                    assertEquals(0, initialRequest.getCount(), () -> store.get(run.id()).errorMessage());
                    conversations.send(agent.id(), chat, new AgentMessageSendRequest(correction, "adjust", "STEER", run.id()), "owner");
                    for (int n = 0; n < 50 && mapper.feedbackRevision(run.id()) < 3; n++) Thread.sleep(100);
                    assertEquals("ACCEPTED", mapper.chatInputs(run.id()).getFirst().status());
                } finally { allowResponse.countDown(); }
                work.get(65, TimeUnit.SECONDS);
                var result = store.get(run.id());
                assertEquals("COMPLETED", result.status(), result::errorMessage);
                assertFalse(requests.getFirst().contains(correction));
                assertTrue(requests.stream().skip(1).anyMatch(r -> r.contains(correction)), "追加未进入后续模型输入");
                assertEquals("DELIVERED", mapper.chatInputs(run.id()).getFirst().status());
                assertEquals("已改查第三项", result.resultText().strip());
                assertEquals(1, mapper.countRunsByAgent(agent.id()));
                return;
            }
            runtime.execute(run.id(), run.ownerToken());
            var result = store.get(run.id());
            assertEquals("COMPLETED", result.status(), result::errorMessage);
            assertEquals(SENTINEL, result.resultText().strip());
            trace(run.id(), agent.id(), chat, messagesApi ? "messages" : "native", "ZCODE", SENTINEL);
            verifyScheduledReport(runtime, agent.id());
            return;
        }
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
                List.of(protocol), broadcaster, json, new McpProperties(), "", "8080", "", WindowsSyntheticTrace.launcher(json));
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
                List.of(protocol), broadcaster, json, new McpProperties(), LocalMemoryMcp.KEY, "8080", endpoint, WindowsSyntheticTrace.launcher(json));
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
        if (zcode) {
            verifyReport(withMcp, agent.id(), scope);
            verifyScheduledReport(withMcp, agent.id());
            verifyNativeAgent(agent.id(), scope);
        }
    }

    /** 真实 Agent 后台委派。只有子代理独立请求才能取得随机回执，父轮收到结果后才能答复。 */
    private void verifyNativeAgent(String agent, AgentScope scope) throws Exception {
        var protocol = spy(new ZCodeAgentCliProtocol(new ZCodeCliClient(json)));
        // 只观察真实协议事件，确保子代理完成晚于父会话首轮，避免以固定延时碰运气。
        doAnswer(invocation -> {
            var launch = (CliTaskLaunch) invocation.callRealMethod();
            var dialog = spy((ZCodeChatConversation) launch.conversation());
            doAnswer(frame -> {
                JsonNode event = frame.getArgument(0);
                var result = frame.callRealMethod();
                if ("turn.completed".equals(event.at("/params/type").asText())) parentTurnCompleted.countDown();
                return result;
            }).when(dialog).accept(any());
            return new CliTaskLaunch(launch.builder(), dialog);
        }).when(protocol).prepareChat(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        var cli = new AgentChatExecutionService(mapper, store, workspaces, memory, mock(AiGatewayClient.class),
                List.of(protocol), broadcaster, json, new McpProperties(), "", "8080", "", WindowsSyntheticTrace.launcher(json));
        String chat = conversations.create(agent, new AgentConversationCreateRequest("子代理验证", null, null, scope), "owner").id();
        conversations.send(agent, chat, new AgentMessageSendRequest(nestedQuestion, "subagent"), "owner");
        var run = store.claim();
        assertEquals(chat, run.conversationId());
        requests.clear();
        tools = null;
        nested = true;
        try {
            cli.execute(run.id(), run.ownerToken());
        } finally {
            nested = false;
        }
        var completed = store.get(run.id());
        assertEquals("COMPLETED", completed.status(), completed::errorMessage);
        assertEquals("收到子代理合成回执", completed.resultText().strip());
        assertTrue(requests.getFirst().contains(nestedQuestion));
        assertFalse(requests.getFirst().contains(childPrompt) || requests.getFirst().contains(childReply));
        assertTrue(requests.stream().anyMatch(r -> r.contains(childPrompt) && !r.contains(nestedQuestion)
                && !r.contains(childReply)), "独立子代理收到委派指令");
        assertTrue(requests.stream().anyMatch(r -> r.contains(nestedQuestion) && r.contains(toolCall)
                && r.contains(childReply)), "主会话收到同一次工具调用的子代理结果");
        assertTrue(requests.stream().noneMatch(r -> r.contains(OTHER) || r.contains(PROD) || r.contains(PEER)
                || r.contains(LocalMemoryMcp.KEY) || r.contains(AgentMcpAuthentication.PREFIX)
                || r.contains(run.toolToken()) || r.contains("fixture-only")));
        assertTrue(store.events(run.id()).stream().anyMatch(e -> "CHAT_ACTIVITY".equals(e.kind())
                && "Agent".equals(json.readTree(e.payloadJson()).path("label").asText())));
        trace(run.id(), agent, chat, "subagent", "ZCODE", childReply);
    }

    private String nestedReply(JsonNode body) {
        boolean parent = false;
        boolean hasCall = false;
        for (var message : body.path("messages")) {
            String role = message.path("role").asText();
            String text = message.path("content").toString();
            if ("user".equals(role) && text.contains(nestedQuestion)) parent = true;
            if (parent && "tool".equals(role) && toolCall.equals(message.path("tool_call_id").asText())) hasCall = true;
            // 当前 ZCode 先给工具启动回执，子代理结果作为 user 通知触发主会话续接。
            if (hasCall && "user".equals(role) && text.contains(childReply)) return "收到子代理合成回执";
            if (!parent && "user".equals(role) && text.contains(childPrompt)) {
                try {
                    return parentTurnCompleted.await(15, TimeUnit.SECONDS) ? childReply : "父会话首轮未完成";
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return "子代理等待中断";
                }
            }
        }
        return hasCall ? "等待子代理" : "缺少预期的合成调用";
    }

    private void verifyReport(AgentChatExecutionService cli, String agent, AgentScope scope) {
        String chat = conversations.create(agent, new AgentConversationCreateRequest("合成巡检", null, null, scope), "owner").id();
        conversations.send(agent, chat, new AgentMessageSendRequest("写入并提交合成报告", "report"), "owner");
        var run = store.claim();
        assertEquals(chat, run.conversationId());
        submitReport(cli, run, "report");
    }

    /** 仅推进 H2 夹具中的时钟，普通定时使用真实派发、原生 CLI 和报告工具。 */
    private void verifyScheduledReport(AgentChatExecutionService cli, String agent) {
        var before = memoryStore.head(agent);
        var schedule = workbench.updateSchedule(agent, new AgentScheduleRequest(
                workbench.schedule(agent, "owner").version(), "CRON", "0 */5 * * * *", "UTC", "RUN_ONCE", true),
                scheduledInstruction, "owner", "owner");
        var due = Clock.fixed(schedule.nextRunAt().toInstant(ZoneOffset.UTC), ZoneOffset.UTC);
        var dispatcher = new AgentScheduleDispatcher(mapper, conversations, json,
                new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource())), due);
        dispatcher.dispatchDue();
        dispatcher.dispatchDue();
        assertEquals(1, mapper.countActiveRuns(agent), "同一到期点只派发一次");
        assertTrue(mapper.findAgent(agent).nextRunAt().isAfter(schedule.nextRunAt()));
        var run = store.claim();
        assertNotNull(run);
        assertEquals(agent, run.agentId());
        var chat = mapper.findConversation(run.conversationId());
        assertEquals(AgentConversationEntity.SCHEDULE, chat.source());
        assertNull(chat.sourceRef());
        assertEquals("owner", run.requestedBy());
        assertEquals(AgentMemoryData.Mode.NONE, mapper.memoryContext(run.id()).memoryMode());
        submitReport(cli, run, "schedule");
        var context = mapper.memoryContext(run.id());
        assertEquals("COMMITTED", context.status());
        assertEquals("[]", context.consumedRefs());
        assertEquals(before, memoryStore.head(agent));
        assertTrue(requests.getFirst().contains(scheduledInstruction));
        assertTrue(requests.stream().noneMatch(r -> MARKER.matcher(r).find() || r.contains("MCP-SAVED-LOCAL")
                || r.contains("LOCAL-ADDED") || r.contains("OLD-UNUSED-ROW") || r.contains("(approved.md)")
                || r.contains("(saved.md)") || r.contains("(added.md)") || r.contains("(obsolete.md)")));
    }

    private void submitReport(AgentChatExecutionService cli, AgentRunEntity run, String probe) {
        var proxy = new ProxyFactory(new AgentReportToolService(mapper, store, storedReports, memory.runtime(), json));
        var transaction = new TransactionInterceptor();
        transaction.setTransactionManager(new DataSourceTransactionManager(jdbc.getDataSource()));
        transaction.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        proxy.addAdvice(transaction);
        requests.clear();
        tools = new LocalMemoryMcp(memory, (AgentReportToolService) proxy.getProxy(),
                new AgentMcpAuthentication(mapper, json, clock), run.toolToken());
        cli.execute(run.id(), run.ownerToken());
        var completed = store.get(run.id());
        assertEquals("COMPLETED", completed.status(), completed::errorMessage);
        assertTrue(tools.reportAccepted, () -> tools.methods().toString());
        assertEquals("本轮合成报告已存档", completed.resultText().strip());
        assertEquals(1, storedReports.count(run.id()));
        var report = storedReports.read(run.id());
        assertEquals(reportTitle, report.path("title").asText());
        assertEquals("PASS", report.at("/checks/0/outcome").asText());
        assertTrue(store.events(run.id()).stream().anyMatch(e -> "REPORT_SUBMITTED".equals(e.kind())));
        assertTrue(requests.stream().noneMatch(r -> r.contains(OTHER) || r.contains(PROD) || r.contains(PEER)
                || r.contains(LocalMemoryMcp.KEY) || r.contains(AgentMcpAuthentication.PREFIX)
                || r.contains(tools.turn) || r.contains("fixture-only")));
        trace(run.id(), run.agentId(), run.conversationId(), probe, "ZCODE", reportTitle);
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
                channel, probe, tag(agent), tag(chat), tag(run), tag(evidence), head.generation(),
                head.currentVersionId() == null ? "empty" : tag(head.currentVersionId()),
                requests.size(), requests.stream().mapToInt(String::length).sum(), chars, micros);
    }

    private static String tag(String id) { return AgentMemoryFiles.hash(id).substring(0, 12); }

    /** 先解开 JSON 字符串中的反斜杠，再识别供应商实际看到的原生索引。只准操作本次合成投影。 */
    private Path projectedRoot(JsonNode body) throws IOException {
        var text = new StringBuilder();
        for (var message : body.path("messages")) {
            var content = message.path("content");
            if (content.isString()) text.append(content.asText()).append('\n');
            else for (var block : content) text.append(block.path("text").asText("")).append('\n');
        }
        String rendered = text.toString().replace('\\', '/');
        int end = rendered.indexOf("/memory/MEMORY.md (user's auto-memory");
        int start = rendered.lastIndexOf("Contents of ", end);
        if (start < 0 || end <= start) throw new IOException("模拟模型未收到原生索引路径");
        Path memory = Path.of(rendered.substring(start + "Contents of ".length(), end), "memory").normalize();
        Path turns = workspaceRoot.toRealPath().resolve(".agent-turns");
        if (!memory.startsWith(turns) || memory.getNameCount() < turns.getNameCount() + 2) throw new IOException("合成目录不匹配");
        Path root = turns.resolve(turns.relativize(memory).subpath(0, 2));
        if (!memory.equals(AgentMemoryFiles.nativeDirectory(root))) throw new IOException("合成记忆目录不匹配");
        return root;
    }

    private String reportBody() {
        return """
                {"reportType":"INSPECTION","title":"%s","conclusion":"仅验证本地合成数据","assessment":"NORMAL",
                 "scope":{"businessLines":["BL000012"],"environments":["TEST"],"window":{"from":null,"to":null,
                 "basis":"合成样本"},"repositories":[],"included":[],"excluded":[]},
                 "checks":[{"key":"probe","category":"合成","title":"读写","outcome":"PASS","result":"已验证"}],
                 "findings":[],"evidence":[],"actions":[],"limitations":[]}
                """.formatted(reportTitle);
    }

    /** 从实际请求生成本轮工具调用。报告文件只能由受限 CLI 自己写入。 */
    private String chatCompletion(JsonNode body, String tool) throws IOException {
        String input = body.toString();
        List<?> chunks;
        boolean report = tools != null && "submit_report".equals(tools.tool);
        String arguments = report ? "{\"path\":\"work/probe.json\"}" : CALL;
        if (steering && requests.size() == 1) {
            tool = "Read";
            arguments = json.writeValueAsString(Map.of("file_path", "AGENTS.md"));
        } else if (nested) {
            if (requests.size() == 1 && input.contains(nestedQuestion)) {
                for (var entry : body.path("tools")) {
                    if ("Agent".equals(entry.at("/function/name").asText())) tool = "Agent";
                }
                arguments = json.writeValueAsString(Map.of("description", "回传合成标记", "prompt", childPrompt,
                        "subagent_type", "general-purpose"));
            }
        } else if (requests.size() == 1 && report) {
            tool = "Write";
            // 普通定时未挂载记忆索引，直接在本轮工作目录写入相对路径。
            Path path = input.contains(scheduledInstruction) ? Path.of("probe.json") : projectedRoot(body).resolve("work/probe.json");
            arguments = json.writeValueAsString(Map.of("file_path", path.toString(), "content", reportBody()));
        } else if (requests.size() == 1 && tool == null && input.contains("(approved.md)")) {
            tool = "Read";
            Path path = AgentMemoryFiles.nativeDirectory(projectedRoot(body)).resolve("approved.md");
            arguments = json.writeValueAsString(Map.of("file_path", path.toString()));
        }
        if (messagesApi) {
            String output = report && tools.reportAccepted ? "本轮合成报告已存档" : answer(input);
            return messageEvents(output, tool, arguments);
        }
        if (tool != null) {
            var function = Map.of("name", tool, "arguments", arguments);
            var call = Map.of("index", 0, "type", "function", "id", nested ? toolCall : "call_" + AgentMemoryFiles.id(), "function", function);
            chunks = List.of(Map.of("index", 0, "delta", Map.of("role", "assistant", "tool_calls", List.of(call))),
                    Map.of("index", 0, "delta", Map.of(), "finish_reason", "tool_calls"));
        } else {
            String output = steering && input.contains(correction) ? "已改查第三项"
                    : nested ? nestedReply(body) : report && tools.reportAccepted ? "本轮合成报告已存档" : answer(input);
            chunks = List.of(Map.of("index", 0, "delta", Map.of("role", "assistant", "content", output)),
                    Map.of("index", 0, "delta", Map.of(), "finish_reason", "stop"));
        }
        var s = new StringBuilder();
        for (var chunk : chunks) {
            s.append("data: ").append(json.writeValueAsString(Map.of("id", "chatcmpl-fixture", "object",
                    "chat.completion.chunk", "model", modelId, "created", 1, "choices", List.of(chunk)))).append("\n\n");
        }
        return s + "data: [DONE]\n\n";
    }

    private String messageEvents(String reply, String tool, String arguments) {
        var output = new StringBuilder();
        var block = tool == null ? Map.of("type", "text", "text", "")
                : Map.of("type", "tool_use", "name", tool, "input", Map.of(), "id", "toolu_" + AgentMemoryFiles.id());
        var delta = tool == null ? Map.of("type", "text_delta", "text", reply)
                : Map.of("type", "input_json_delta", "partial_json", arguments);
        for (var event : List.of(
                Map.of("type", "message_start", "message", Map.of("id", "msg_fixture", "type", "message",
                        "role", "assistant", "model", modelId, "content", List.of(),
                        "usage", Map.of("input_tokens", 10, "output_tokens", 1))),
                Map.of("type", "content_block_start", "index", 0, "content_block", block),
                Map.of("type", "content_block_delta", "index", 0, "delta", delta),
                Map.of("type", "content_block_stop", "index", 0),
                Map.of("type", "message_delta", "delta", Map.of("stop_reason", tool == null ? "end_turn" : "tool_use"),
                        "usage", Map.of("output_tokens", 5)),
                Map.of("type", "message_stop"))) {
            output.append("event: ").append(event.get("type")).append("\ndata: ")
                    .append(json.writeValueAsString(event)).append("\n\n");
        }
        return output.toString();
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
