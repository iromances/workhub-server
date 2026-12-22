package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.ai.AiGatewayClient;
import cn.aslight.workhub.service.ai.AiProviderConfigService;
import cn.aslight.workhub.service.ai.TestPromptTemplates;
import cn.aslight.workhub.service.ai.ZCodeCliClient;
import cn.aslight.workhub.service.auth.PermissionContextService;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.apache.ibatis.session.Configuration;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 真机 E2E 使用专用接入与真实模型，验证正式版本、新会话召回和 workhub_task 续接。
 * 仅在已获准的隔离主机上显式设置 workhub.test.agent.realmodel=true。
 * 用 workhub.test.zcode.command、.node、.builtin 指定已安装的程序及内置定义，
 * 用 workhub.test.agent.realmodel.personal、.model 指定测试用 API 接入配置和模型。
 * 受限进程仍须通过生产隔离预检。测试不使用个人登录或生产业务资料。
 */
@EnabledIfSystemProperty(named = "workhub.test.agent.realmodel", matches = "true")
class AgentChatRealModelTest {
    private final ObjectMapper json = new ObjectMapper();
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-29T02:00:00Z"), ZoneOffset.UTC);
    /** 工作区根须经 PrivateFiles 建立（仅本人 ACL）；JUnit @TempDir 的宽松 ACL 会被目录卫兵拒绝。 */
    private Path workspaceRoot;
    private Connection keepAlive;
    private AgentMapper mapper;
    private AgentWorkbenchService workbench;
    private AgentConversationService conversations;
    private AgentReportService reports;
    private AgentRunStore store;
    private AgentMemoryService memory;
    private AgentWorkspaceService workspaces;
    private AgentChatExecutionService chatService;
    private AgentMemoryStore memoryStore;
    private final Map<Long, List<String>> grants = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() throws Exception {
        workspaceRoot = cn.aslight.workhub.service.runtime.PrivateFiles.tempDirectory("workhub-t11-ws-");
        var dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=5000");
        keepAlive = dataSource.getConnection();
        var jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE sys_permission(permission_code VARCHAR(100) PRIMARY KEY,permission_name VARCHAR(100),permission_type VARCHAR(30),parent_code VARCHAR(100),route_path VARCHAR(200),sort_order INT,enabled INT,remark VARCHAR(500))");
        jdbc.execute("CREATE TABLE sys_role(id BIGINT PRIMARY KEY,role_code VARCHAR(100))");
        jdbc.execute("CREATE TABLE sys_role_permission(role_id BIGINT,permission_code VARCHAR(100),UNIQUE(role_id,permission_code))");
        jdbc.update("INSERT INTO sys_role VALUES (1,'SUPER_ADMIN')");
        jdbc.execute("CREATE TABLE dict(id BIGINT AUTO_INCREMENT PRIMARY KEY, dict_type VARCHAR(64), dict_desc VARCHAR(128), enum_code VARCHAR(128), enum_desc VARCHAR(256), parent_code VARCHAR(128), root_code VARCHAR(128), sort_order INT DEFAULT 0, create_time DATETIME DEFAULT CURRENT_TIMESTAMP, create_by VARCHAR(64), modify_time DATETIME, delete_time DATETIME, delete_by VARCHAR(64), is_delete TINYINT DEFAULT 0, version INT DEFAULT 0, remark VARCHAR(512))");
        ScriptUtils.executeSqlScript(keepAlive, new FileSystemResource("../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261104_014200__add_agent_workbench.sql"));
        AgentConversationSchema.apply(keepAlive);
        AgentChatOnlySchema.upgradeToChatOnly(keepAlive, jdbc);
        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(AgentMapper.class);
        configuration.addMapper(cn.aslight.workhub.dao.agent.AgentReportMapper.class);
        configuration.addMapper(cn.aslight.workhub.dao.agent.AgentMonitorRunMapper.class);
        configuration.addMapper(cn.aslight.workhub.dao.system.DictMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        var sessions = new SqlSessionTemplate(factory.getObject());
        mapper = sessions.getMapper(AgentMapper.class);

        var permissions = mock(PermissionContextService.class);
        when(permissions.requireActiveUser(anyString())).thenAnswer(invocation -> {
            String name = invocation.getArgument(0);
            var user = new SysUserEntity();
            user.setId(1L);
            user.setUserName(name);
            return user;
        });
        grants.put(1L, List.of("agent:view", "agent:manage", "agent:task:assign", "agent:task:view", "agent:task:operate"));
        when(permissions.permissionCodes(anyLong())).thenAnswer(invocation -> grants.get(invocation.getArgument(0)));
        var lines = mock(BusinessLineMapper.class);
        var line = new BusinessLineEntity();
        line.setBusinessLineCode("BL000012");
        line.setEnabled(true);
        line.setSupportedEnvironments("TEST,PROD");
        when(lines.findByCode("BL000012")).thenReturn(line);
        var access = new AgentAccessService(permissions, lines, mapper, json);
        var providers = mock(AiProviderConfigService.class);
        var provider = new AiProviderConfigEntity();
        provider.setId(1L);
        provider.setEnabled(true);
        provider.setChannelType("CLI");
        provider.setCliType("ZCODE");
        provider.setCliCommand(requiredProperty("workhub.test.zcode.command"));
        provider.setCliRuntimeCommand(requiredProperty("workhub.test.zcode.node"));
        provider.setCliBuiltinConfigPath(requiredProperty("workhub.test.zcode.builtin"));
        provider.setCliPersonalConfigPath(requiredProperty("workhub.test.agent.realmodel.personal"));
        String model = requiredProperty("workhub.test.agent.realmodel.model");
        String reasoning = System.getProperty("workhub.test.agent.realmodel.reasoning", "high");
        provider.setDefaultModel("new-provider/" + model);
        provider.setDefaultReasoningLevel(reasoning);
        provider.setDefaultSpeedMode("STANDARD");
        when(providers.requireExisting(1L)).thenReturn(provider);
        when(providers.getEnabledById(1L)).thenReturn(provider);
        var interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(new DataSourceTransactionManager(dataSource));
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var workbenchProxy = new ProxyFactory(new AgentWorkbenchService(mapper, access, providers, json, clock));
        workbenchProxy.addAdvice(interceptor);
        workbench = (AgentWorkbenchService) workbenchProxy.getProxy();
        reports = new AgentReportService(sessions.getMapper(cn.aslight.workhub.dao.agent.AgentReportMapper.class), json);
        workbench.setReports(reports);
        var conversationProxy = new ProxyFactory(new AgentConversationService(mapper, access, workbench, reports,
                sessions.getMapper(cn.aslight.workhub.dao.agent.AgentMonitorRunMapper.class), json, clock));
        conversationProxy.addAdvice(interceptor);
        conversations = (AgentConversationService) conversationProxy.getProxy();
        var storeProxy = new ProxyFactory(new AgentRunStore(mapper, json, access, new AgentToolData(json), providers, new AgentCliProcessProbe(), clock));
        storeProxy.addAdvice(interceptor);
        store = (AgentRunStore) storeProxy.getProxy();
        var configs = mock(cn.aslight.workhub.service.system.SysConfigService.class);
        when(configs.findPlainValue(any(), any())).thenReturn(null);
        workspaces = new AgentWorkspaceService(TestPromptTemplates.stubEnabledConfigService(),
                new cn.aslight.workhub.service.ai.AiPromptTemplateRenderer(json),
                new AgentPlatformGuide(configs), access, json, workspaceRoot.toString());
        memoryStore = new AgentMemoryStore(mapper, access, workspaces, json, clock,
                new org.springframework.transaction.support.TransactionTemplate(
                        new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource)));
        memory = new AgentMemoryService(memoryStore, new AgentMemoryRuntime(memoryStore,
                new AgentMemoryGrants(memoryStore), store));
        // 默认不配置 MCP 地址：原生记忆用例使用 CLI 原生能力；工具可达用例另行注入桩端点。
        chatService = chatService(new cn.aslight.workhub.config.McpProperties(), "");
    }

    /** 对话执行服务：MCP 令牌与端点可注入（令牌为空时对话轮次不接入 workhub_task）。 */
    private AgentChatExecutionService chatService(cn.aslight.workhub.config.McpProperties mcp, String cliMcpEndpoint) {
        return new AgentChatExecutionService(mapper, store, workspaces, memory, mock(AiGatewayClient.class),
                List.of(new ZCodeAgentCliProtocol(new ZCodeCliClient(json))), new AgentRunEventBroadcaster(), json,
                mcp, "", "8080", cliMcpEndpoint);
    }

    @AfterEach
    void close() throws Exception {
        if (memoryStore != null) memoryStore.close();
        keepAlive.close();
        if (workspaceRoot != null) {
            try (Stream<Path> paths = Files.walk(workspaceRoot)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(path -> {
                    try { java.nio.file.Files.deleteIfExists(path); } catch (Exception ignored) { }
                });
            } catch (Exception ignored) { }
        }
    }

    private static String requiredProperty(String name) {
        String value = System.getProperty(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("缺少系统属性 " + name + "（真机 E2E 须显式指定，见类注释）");
        }
        return value;
    }

    @Test
    void realModelReadsUpdatedMarkdownInANewConversation() throws Exception {
        String secret = "T11_E2E_" + UUID.randomUUID().toString().substring(0, 8);
        var agent = workbench.create(new AgentSaveRequest(null, new AgentConfiguration("真机对话员工",
                "按职责回答问题", 1L, null, List.of(new AgentScope("BL000012", "TEST")), null)), "owner");
        workbench.setEnabled(agent.id(), agent.version(), true, "owner");
        var conversation = conversations.create(agent.id(), new AgentConversationCreateRequest("真机续接验证"), "owner");

        // 第一轮：要求写入长期记忆并记住哨兵句；真实模型调用。
        var first = conversations.send(agent.id(), conversation.id(),
                new AgentMessageSendRequest("请把下面这个暗号写入你的长期记忆（用你的记忆能力保存为持久记忆，不是只在对话里复述）：" + secret
                        + "。完成后只回复：已存入记忆。", "turn1"), "owner");
        var claim1 = store.claim();
        assertEquals(first.run().id(), claim1.id());
        chatService.execute(claim1.id(), claim1.ownerToken());
        var run1 = store.get(first.run().id());
        assertEquals("COMPLETED", run1.status(), "第一轮应正常完成，失败信息：" + run1.errorMessage());
        var message1 = mapper.findMessage(run1.conversationId(), run1.messageId());
        assertFalse(message1.content().isBlank(), "员工消息应有回复内容");
        var bound = mapper.findConversation(conversation.id());
        assertEquals("ZCODE", bound.cliType());
        assertNotNull(bound.nativeSessionId(), "会话应回填原生会话标识");
        assertTrue(bound.nativeSessionId().startsWith("sess_"), "原生会话标识形态，实际：" + bound.nativeSessionId());
        assertTrue(store.events(run1.id()).stream().anyMatch(event -> "CLI_RAW_RESULT".equals(event.kind())));
        // REQ-c051a911：正式报告只能由对话内的 submit_report 提交，普通问答轮次不产生报告
        assertEquals(0L, reports.count(run1.id()), "普通对话轮次不产生正式报告");

        var entries = memory.list(agent.id(), "owner");
        var saved = entries.stream().filter(entry -> entry.content().contains(secret)).findFirst().orElseThrow();
        var head = mapper.memoryHead(agent.id());
        Path current = workspaceRoot.resolve(".memory-store").resolve(agent.id()).resolve("versions")
                .resolve(head.currentVersionId()).resolve("private");
        assertTrue(Files.readString(current.resolve(saved.name() + ".md")).contains(secret));
        assertTrue(Files.readString(current.resolve("MEMORY.md")).contains("(" + saved.name() + ".md)"));
        // 仅通过页面契约替换正文。新值未出现在任何已有消息、标题、说明及提问中。
        String replacement = UUID.randomUUID().toString();
        memory.update(agent.id(), saved.name(), new cn.aslight.workhub.model.agent.AgentMemoryEntryResponse.UpdateRequest(
                "我的巡检标记", "reference", "我的巡检标记是 " + replacement), "owner");
        var fresh = conversations.create(agent.id(), new AgentConversationCreateRequest("新会话召回验证"), "owner");
        var second = conversations.send(agent.id(), fresh.id(), new AgentMessageSendRequest(
                "我的巡检标记是什么？请只回复标记本身，找不到就回答不知道。", "turn2"), "owner");
        var claim2 = store.claim();
        assertEquals(second.run().id(), claim2.id());
        chatService.execute(claim2.id(), claim2.ownerToken());
        var run2 = store.get(second.run().id());
        assertEquals("COMPLETED", run2.status(), "第二轮应正常完成");
        assertNotEquals(bound.nativeSessionId(), mapper.findConversation(fresh.id()).nativeSessionId());
        var reply = mapper.findMessage(run2.conversationId(), run2.messageId()).content();
        assertTrue(reply.contains(replacement), "新会话必须从当前正文读到新值");
        assertFalse(reply.contains(secret), "不可使用旧记忆");
    }

    /**
     * 对话轮次须把 workhub_task 带进会话（创建与续接两处）。此前单测用记录型桩、本类又不配 MCP，
     * 「CLI 回报已连接但工具不进会话」一直没被发现：这里用真实 CLI + 真实模型，MCP 端点换成本地最小桩，
     * 断言新建会话与续接会话的两轮都实际调用了桩上的工具且带对了令牌。
     * REQ-c051a911：MCP 地址带本轮专属的工具令牌（turn=），平台据此定位“哪个员工的哪一轮”；对话内工具（以 update_schedule 为代表）对模型可达、可调用。
     */
    @Test
    void realModelReachesWorkhubTaskToolsOnCreateAndResume() throws Exception {
        try (var stub = new StubMcpServer()) {
            var mcp = new cn.aslight.workhub.config.McpProperties();
            mcp.setAccessToken("real-mcp-token");
            var service = chatService(mcp, "http://127.0.0.1:" + stub.port() + "/mcp");
            var agent = workbench.create(new AgentSaveRequest(null, new AgentConfiguration("真机工具员工",
                    "按职责回答问题", 1L, null, List.of(new AgentScope("BL000012", "TEST")), null)), "owner");
            workbench.setEnabled(agent.id(), agent.version(), true, "owner");
            var conversation = conversations.create(agent.id(), new AgentConversationCreateRequest("真机工具验证"), "owner");
            // 第一轮新建会话；第二轮续接同一原生会话（会话级 MCP 服务器不持久化，续接请求须重新带上）。
            var turnTokens = new ArrayList<String>();
            String firstRunId = null;
            for (String key : new String[]{"tool-turn-1", "tool-turn-2"}) {
                int callsBefore = stub.toolCalls().size();
                var turn = conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest(
                        "请调用 workhub_task MCP 的 list_targets 工具，把工具返回的内容原样回复给我，不要做别的事。", key), "owner");
                var claim = store.claim();
                assertEquals(turn.run().id(), claim.id());
                if (firstRunId == null) firstRunId = claim.id();
                turnTokens.add(store.get(claim.id()).toolToken());
                service.execute(claim.id(), claim.ownerToken());
                var run = store.get(turn.run().id());
                assertEquals("COMPLETED", run.status(), "轮次应正常完成，失败信息：" + run.errorMessage());
                assertTrue(stub.toolCalls().size() > callsBefore, "本轮应实际调用 workhub 工具，桩收到的方法：" + stub.methods());
                assertTrue(mapper.findMessage(run.conversationId(), run.messageId()).content().contains(stub.marker()),
                        "回复应包含桩工具返回的内容");
            }
            // 每轮的工具令牌各不相同，且都出现在 CLI 实际访问的 MCP 地址上；轮次结束后令牌失效（清空）
            assertEquals(2, turnTokens.size());
            assertNotNull(turnTokens.get(0));
            assertNotEquals(turnTokens.get(0), turnTokens.get(1), "两轮的工具令牌不应相同");
            assertTrue(stub.turnTokens().containsAll(turnTokens), "MCP 地址应带本轮的工具令牌，实际：" + stub.turnTokens());
            assertNull(store.get(firstRunId).toolToken(), "轮次结束后工具令牌应失效");
            List<String> readOnlyCalls = stub.toolCalls();
            assertTrue(readOnlyCalls.stream().allMatch("list_targets"::equals), readOnlyCalls.toString());

            // 对话内工具：以 update_schedule 为代表，模型能看到并调用（桩只回显参数，不真的改定时）
            int callsBefore = stub.toolCalls().size();
            var turn = conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest(
                    "请调用 workhub_task MCP 的 update_schedule 工具，把 cron 填成 0 0 9 * * *、enabled 填 true，"
                            + "然后把工具返回的内容原样回复给我，不要做别的事。", "tool-turn-3"), "owner");
            var claim = store.claim();
            assertEquals(turn.run().id(), claim.id());
            String thirdToken = store.get(claim.id()).toolToken();
            service.execute(claim.id(), claim.ownerToken());
            var run = store.get(turn.run().id());
            assertEquals("COMPLETED", run.status(), "轮次应正常完成，失败信息：" + run.errorMessage());
            assertTrue(stub.toolCalls().size() > callsBefore && stub.toolCalls().contains("update_schedule"),
                    "本轮应实际调用对话内工具，桩收到：" + stub.toolCalls());
            assertTrue(stub.turnTokens().contains(thirdToken), "续接轮次的 MCP 地址同样带本轮令牌，实际：" + stub.turnTokens());
            assertTrue(mapper.findMessage(run.conversationId(), run.messageId()).content().contains(stub.scheduleMarker()),
                    "回复应包含桩工具返回的内容");
            assertTrue(stub.methods().containsAll(List.of("initialize", "tools/list")), stub.methods().toString());
            assertTrue(!stub.callAuthorizations().isEmpty()
                            && stub.callAuthorizations().stream().allMatch("Bearer real-mcp-token"::equals),
                    "工具调用应带配置的访问令牌，实际：" + stub.callAuthorizations());
        }
    }

    /**
     * 最小 MCP 桩（JDK HttpServer，应答形态同 McpRuntimeService）：只读工具 list_targets 返回带唯一标记的文本；
     * 对话内工具 update_schedule 只回显参数并返回带唯一标记的文本。记录每个请求地址上的 turn 令牌。
     */
    private static final class StubMcpServer implements AutoCloseable {
        private final ObjectMapper json = new ObjectMapper();
        private final HttpServer server;
        private final String marker = "STUB_TARGETS_" + UUID.randomUUID().toString().substring(0, 8);
        private final String scheduleMarker = "STUB_SCHEDULE_" + UUID.randomUUID().toString().substring(0, 8);
        private final List<String> methods = java.util.Collections.synchronizedList(new ArrayList<>());
        private final List<String> toolCalls = java.util.Collections.synchronizedList(new ArrayList<>());
        private final List<String> callAuthorizations = java.util.Collections.synchronizedList(new ArrayList<>());
        private final List<String> turnTokens = java.util.Collections.synchronizedList(new ArrayList<>());

        StubMcpServer() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            server.start();
        }

        int port() { return server.getAddress().getPort(); }
        String marker() { return marker; }
        String scheduleMarker() { return scheduleMarker; }
        List<String> methods() { return List.copyOf(methods); }
        List<String> toolCalls() { return List.copyOf(toolCalls); }
        List<String> callAuthorizations() { return List.copyOf(callAuthorizations); }
        List<String> turnTokens() { return List.copyOf(turnTokens); }

        private void handle(HttpExchange exchange) throws IOException {
            try (exchange) {
                if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                    exchange.sendResponseHeaders(405, -1);
                    return;
                }
                String query = exchange.getRequestURI().getRawQuery();
                if (query != null) {
                    for (String pair : query.split("&")) {
                        if (pair.startsWith("turn=") && !turnTokens.contains(pair.substring(5))) turnTokens.add(pair.substring(5));
                    }
                }
                JsonNode request = json.readTree(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                // 通知（无 id）：202 空响应
                if (!request.has("id")) {
                    exchange.sendResponseHeaders(202, -1);
                    return;
                }
                String method = request.path("method").asText("");
                methods.add(method);
                if ("tools/call".equals(method)) {
                    toolCalls.add(request.path("params").path("name").asText(""));
                    callAuthorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
                }
                ObjectNode response = json.createObjectNode();
                response.put("jsonrpc", "2.0");
                response.set("id", request.get("id"));
                if (RESULT_METHODS.contains(method)) response.set("result", result(method, request));
                else response.set("error", json.createObjectNode().put("code", -32601).put("message", "MCP 桩不支持的方法: " + method));
                byte[] body = json.writeValueAsBytes(response);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        }

        private static final List<String> RESULT_METHODS = List.of("initialize", "tools/list", "tools/call");

        private ObjectNode result(String method, JsonNode request) {
            ObjectNode result = json.createObjectNode();
            switch (method) {
                case "initialize" -> {
                    result.put("protocolVersion", request.path("params").path("protocolVersion").asText());
                    ObjectNode capabilities = json.createObjectNode();
                    capabilities.set("tools", json.createObjectNode());
                    result.set("capabilities", capabilities);
                    ObjectNode serverInfo = json.createObjectNode();
                    serverInfo.put("name", "workhub-stub-mcp");
                    serverInfo.put("version", "0.0.1");
                    result.set("serverInfo", serverInfo);
                }
                case "tools/list" -> {
                    ObjectNode schema = json.createObjectNode();
                    schema.put("type", "object");
                    schema.set("properties", json.createObjectNode());
                    ObjectNode tool = json.createObjectNode();
                    tool.put("name", "list_targets");
                    tool.put("description", "列出当前可用的 MCP 目标（测试桩，只读）。");
                    tool.set("inputSchema", schema);
                    ObjectNode scheduleSchema = json.createObjectNode();
                    scheduleSchema.put("type", "object");
                    ObjectNode properties = json.createObjectNode();
                    for (String property : new String[]{"cron", "enabled", "instruction"}) {
                        ObjectNode definition = json.createObjectNode();
                        definition.put("type", "string");
                        properties.set(property, definition);
                    }
                    scheduleSchema.set("properties", properties);
                    ObjectNode schedule = json.createObjectNode();
                    schedule.put("name", "update_schedule");
                    schedule.put("description", "设置本人的定时（周期表达式 cron、是否启用 enabled、定时指令 instruction）。");
                    schedule.set("inputSchema", scheduleSchema);
                    ArrayNode tools = json.createArrayNode();
                    tools.add(tool);
                    tools.add(schedule);
                    result.set("tools", tools);
                }
                case "tools/call" -> {
                    String name = request.path("params").path("name").asText("");
                    ObjectNode text = json.createObjectNode();
                    text.put("type", "text");
                    text.put("text", "update_schedule".equals(name)
                            ? scheduleMarker + " cron=" + request.path("params").path("arguments").path("cron").asText("")
                            + " enabled=" + request.path("params").path("arguments").path("enabled").asText("")
                            : "targets: " + marker);
                    ArrayNode content = json.createArrayNode();
                    content.add(text);
                    result.set("content", content);
                }
                default -> throw new IllegalArgumentException("MCP 桩没有该方法的结果: " + method);
            }
            return result;
        }

        @Override public void close() { server.stop(0); }
    }
}
