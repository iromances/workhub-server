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
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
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
 * 验证对话链路的真实行为：两轮跨进程续接（resume）、finishChat 落库与会话绑定、原生记忆写入工位 storage。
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
        jdbc.update("INSERT INTO dict(dict_type,enum_code,enum_desc) VALUES ('agentPosition','OPS','运维')");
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
        var dicts = new cn.aslight.workhub.service.system.DictService(sessions.getMapper(cn.aslight.workhub.dao.system.DictMapper.class));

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
        var workbenchProxy = new ProxyFactory(new AgentWorkbenchService(mapper, access, providers, dicts,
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
        var workspaces = new AgentWorkspaceService(TestPromptTemplates.stubEnabledConfigService(),
                new cn.aslight.workhub.service.ai.AiPromptTemplateRenderer(json),
                new AgentPlatformGuide(configs), access, dicts, json, workspaceRoot.toString());
        memory = new AgentMemoryService(mapper, access, workspaces, json, clock);
        var broadcaster = new AgentRunEventBroadcaster();
        // 不配置 MCP 地址：真机对话使用 CLI 原生能力（含原生记忆），无需平台 MCP 通道。
        chatService = new AgentChatExecutionService(mapper, store, workspaces, memory, mock(AiGatewayClient.class),
                List.of(new ZCodeAgentCliProtocol(new ZCodeCliClient(json))), broadcaster, json,
                new cn.aslight.workhub.config.McpProperties(), "", "8080", "");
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
        var agent = workbench.create(new AgentSaveRequest(null, new AgentConfiguration("真机对话员工", "OPS",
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
}
