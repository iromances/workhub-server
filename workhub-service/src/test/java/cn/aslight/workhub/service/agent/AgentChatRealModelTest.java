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
 * REQ-5e0a9e11 T-11 真机 E2E：真实 zcode.cjs 进程 + 真实公司 AI server 模型（glm-5.3 / glm-5.3-flash）。
 * 验证对话链路的真实行为：两轮跨进程续接（resume）、finishChat 落库与会话绑定、原生记忆写入工位 storage，
 * 以及 workhub_task 工具在新建会话与续接会话的轮次里都实际可达（MCP 端点为本地桩）。
 * 门控（全部显式指定才运行，产生真实模型调用）：
 *   -Dworkhub.test.agent.realmodel=true
 *   -Dworkhub.test.zcode.command=D:/zcode/resources/glm/zcode.cjs
 *   -Dworkhub.test.zcode.node=D:/nodejs/node.exe
 *   -Dworkhub.test.zcode.builtin=D:/zcode/resources/config/provider/zcode-builtin.json
 *   -Dworkhub.test.agent.realmodel.personal=C:/Users/shihao/.zcode/v2/provider_config.json
 *   -Dworkhub.test.agent.realmodel.model=glm-5.3（或 glm-5.3-flash）
 *   -Dworkhub.test.agent.realmodel.reasoning=high（可省略，默认 high）
 * 工位与存储全部指向临时目录；Provider 配置只读复制，不写真实 ~/.zcode。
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
    private AgentRunStore store;
    private AgentMemoryService memory;
    private AgentWorkspaceService workspaces;
    private AgentChatExecutionService chatService;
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
        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(AgentMapper.class);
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
        var cryptoProperties = new cn.aslight.workhub.config.PaymentProperties();
        cryptoProperties.setMasterKey("test-master-key");
        var interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(new DataSourceTransactionManager(dataSource));
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var workbenchProxy = new ProxyFactory(new AgentWorkbenchService(mapper, access, providers,
                new cn.aslight.workhub.service.payment.PaymentCryptoService(cryptoProperties), json, clock));
        workbenchProxy.addAdvice(interceptor);
        workbench = (AgentWorkbenchService) workbenchProxy.getProxy();
        var conversationProxy = new ProxyFactory(new AgentConversationService(mapper, access, workbench, json, clock));
        conversationProxy.addAdvice(interceptor);
        conversations = (AgentConversationService) conversationProxy.getProxy();
        var storeProxy = new ProxyFactory(new AgentRunStore(mapper, json, access, new AgentToolData(json), providers, clock,
                AgentAcceptanceTestSupport.withoutCode(mapper, access, json, clock)));
        storeProxy.addAdvice(interceptor);
        store = (AgentRunStore) storeProxy.getProxy();
        var configs = mock(cn.aslight.workhub.service.system.SysConfigService.class);
        when(configs.findPlainValue(any(), any())).thenReturn(null);
        workspaces = new AgentWorkspaceService(TestPromptTemplates.stubEnabledConfigService(),
                new cn.aslight.workhub.service.ai.AiPromptTemplateRenderer(json),
                new AgentPlatformGuide(configs), access, json, workspaceRoot.toString());
        memory = new AgentMemoryService(mapper, access, workspaces, json, clock);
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
    void realModelTwoTurnResumeMemoryAndFinishChat() throws Exception {
        String secret = "T11_E2E_" + UUID.randomUUID().toString().substring(0, 8);
        var agent = workbench.create(new AgentSaveRequest(null, new AgentConfiguration("真机对话员工",
                "按职责回答问题", 1L, null, List.of(new AgentScope("BL000012", "TEST")), 20, 300, 1)), "owner");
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
        assertTrue(mapper.listArtifacts(run1.id()).isEmpty(), "对话轮次不落 REPORT 产物");

        // 第二轮：新进程 resume 同一原生会话，凭上下文回忆哨兵句；真实模型调用。
        var second = conversations.send(agent.id(), conversation.id(),
                new AgentMessageSendRequest("我上一条消息让你记住的暗号是什么？只回复暗号本身，不要其他内容。", "turn2"), "owner");
        var claim2 = store.claim();
        assertEquals(second.run().id(), claim2.id());
        chatService.execute(claim2.id(), claim2.ownerToken());
        var run2 = store.get(second.run().id());
        assertEquals("COMPLETED", run2.status(), "第二轮应正常完成，失败信息：" + run2.errorMessage());
        var message2 = mapper.findMessage(run2.conversationId(), run2.messageId());
        assertTrue(message2.content().contains(secret), "跨进程续接后应回忆出哨兵句，实际回复：" + message2.content());

        // 原生记忆应写入工位 storage（T-00 实测路径），且平台记忆服务可读到同一条目。
        Path memories = workspaceRoot.resolve(agent.id()).resolve("storage").resolve("cli").resolve("memories");
        assertTrue(Files.exists(memories), "原生记忆目录应存在于工位 storage 下：" + memories);
        try (Stream<Path> files = Files.walk(memories)) {
            assertTrue(files.anyMatch(Files::isRegularFile), "记忆目录应包含文件");
        }
        var entries = memory.list(agent.id(), "owner");
        assertTrue(entries.stream().anyMatch(entry -> entry.content().contains(secret)),
                "平台记忆服务应读到含哨兵句的条目，实际：" + entries.size() + " 条");
    }

    /**
     * 对话轮次须把 workhub_task 带进会话（创建与续接两处）。此前单测用记录型桩、本类又不配 MCP，
     * 「CLI 回报已连接但工具不进会话」一直没被发现：这里用真实 CLI + 真实模型，MCP 端点换成本地最小桩，
     * 断言新建会话与续接会话的两轮都实际调用了桩上的工具且带对了令牌。
     */
    @Test
    void realModelReachesWorkhubTaskToolsOnCreateAndResume() throws Exception {
        try (var stub = new StubMcpServer()) {
            var mcp = new cn.aslight.workhub.config.McpProperties();
            mcp.setAccessToken("real-mcp-token");
            var service = chatService(mcp, "http://127.0.0.1:" + stub.port() + "/mcp");
            var agent = workbench.create(new AgentSaveRequest(null, new AgentConfiguration("真机工具员工",
                    "按职责回答问题", 1L, null, List.of(new AgentScope("BL000012", "TEST")), 20, 300, 1)), "owner");
            workbench.setEnabled(agent.id(), agent.version(), true, "owner");
            var conversation = conversations.create(agent.id(), new AgentConversationCreateRequest("真机工具验证"), "owner");
            // 第一轮新建会话；第二轮续接同一原生会话（会话级 MCP 服务器不持久化，续接请求须重新带上）。
            for (String key : new String[]{"tool-turn-1", "tool-turn-2"}) {
                int callsBefore = stub.toolCalls().size();
                var turn = conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest(
                        "请调用 workhub_task MCP 的 list_targets 工具，把工具返回的内容原样回复给我，不要做别的事。", key), "owner");
                var claim = store.claim();
                assertEquals(turn.run().id(), claim.id());
                service.execute(claim.id(), claim.ownerToken());
                var run = store.get(turn.run().id());
                assertEquals("COMPLETED", run.status(), "轮次应正常完成，失败信息：" + run.errorMessage());
                assertTrue(stub.toolCalls().size() > callsBefore, "本轮应实际调用 workhub 工具，桩收到的方法：" + stub.methods());
                assertTrue(mapper.findMessage(run.conversationId(), run.messageId()).content().contains(stub.marker()),
                        "回复应包含桩工具返回的内容");
            }
            assertTrue(stub.methods().containsAll(List.of("initialize", "tools/list")), stub.methods().toString());
            assertTrue(stub.toolCalls().stream().allMatch("list_targets"::equals), stub.toolCalls().toString());
            assertTrue(!stub.callAuthorizations().isEmpty()
                            && stub.callAuthorizations().stream().allMatch("Bearer real-mcp-token"::equals),
                    "工具调用应带配置的访问令牌，实际：" + stub.callAuthorizations());
        }
    }

    /** 最小 MCP 桩（JDK HttpServer，应答形态同 McpRuntimeService）：只有一个只读工具 list_targets，返回带唯一标记的文本。 */
    private static final class StubMcpServer implements AutoCloseable {
        private final ObjectMapper json = new ObjectMapper();
        private final HttpServer server;
        private final String marker = "STUB_TARGETS_" + UUID.randomUUID().toString().substring(0, 8);
        private final List<String> methods = java.util.Collections.synchronizedList(new ArrayList<>());
        private final List<String> toolCalls = java.util.Collections.synchronizedList(new ArrayList<>());
        private final List<String> callAuthorizations = java.util.Collections.synchronizedList(new ArrayList<>());

        StubMcpServer() throws IOException {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::handle);
            server.start();
        }

        int port() { return server.getAddress().getPort(); }
        String marker() { return marker; }
        List<String> methods() { return List.copyOf(methods); }
        List<String> toolCalls() { return List.copyOf(toolCalls); }
        List<String> callAuthorizations() { return List.copyOf(callAuthorizations); }

        private void handle(HttpExchange exchange) throws IOException {
            try (exchange) {
                if (!"POST".equalsIgnoreCase(exchange.getRequestMethod())) {
                    exchange.sendResponseHeaders(405, -1);
                    return;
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
                    ArrayNode tools = json.createArrayNode();
                    tools.add(tool);
                    result.set("tools", tools);
                }
                case "tools/call" -> {
                    ObjectNode text = json.createObjectNode();
                    text.put("type", "text");
                    text.put("text", "targets: " + marker);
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
