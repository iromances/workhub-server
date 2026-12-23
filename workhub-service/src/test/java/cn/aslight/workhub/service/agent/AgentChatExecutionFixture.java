package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.ai.AiCliType;
import cn.aslight.workhub.service.ai.AiGatewayClient;
import cn.aslight.workhub.service.ai.AiProviderConfigService;
import cn.aslight.workhub.service.ai.ChatConversation;
import cn.aslight.workhub.service.ai.TestPromptTemplates;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.collaboration.PatrolExecution;
import cn.aslight.workhub.service.runtime.HostTools;
import cn.aslight.workhub.service.runtime.PrivateFiles;
import cn.aslight.workhub.service.system.SysConfigService;
import org.apache.ibatis.session.Configuration;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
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

import java.io.IOException;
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
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** REQ-5e0a9e11 T-04：对话执行接入——夹具进程走真实 ZCode 会话协议（create/resume/回放/取消）、协调器分流、finishChat 落库与 API 通道回放。 */
abstract class AgentChatExecutionFixture {
    protected final ObjectMapper json = new ObjectMapper();
    protected final Clock clock = Clock.fixed(Instant.parse("2026-11-28T10:00:00Z"), ZoneOffset.UTC);
    @TempDir
    Path workspaceRoot;
    @TempDir
    Path legacyRoot;
    protected Connection keepAlive;
    protected JdbcTemplate jdbc;
    protected AgentMapper mapper;
    protected AgentWorkbenchService workbench;
    protected AgentConversationService conversations;
    protected AgentRunStore store;
    protected AgentReportService storedReports;
    protected AiProviderConfigService providers;
    protected SysConfigService configs;
    protected AgentWorkspaceService workspaces;
    protected AgentMemoryService memory;
    protected AgentMemoryGrants memoryGrants;
    protected AgentMemoryStore memoryStore;
    protected AgentAccessService access;
    protected BusinessLineMapper lines;
    protected AgentRunEventBroadcaster broadcaster;
    protected AgentChatExecutionService chatService;
    protected AgentExecutionCoordinator coordinator;
    protected AgentTurnHooks hooks;
    protected String lastMcpUrl;
    protected String lastMcpBearer;
    protected String lastGuide;
    protected String lastSchema;
    protected Path lastWorkspace;
    protected String lastModel;
    protected String lastReasoningLevel;
    protected final Map<Long, List<String>> grants = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() throws Exception {
        if (HostTools.windows()) {
            // 在 JUnit 临时目录内新建私有工位，不更改父目录已有的 ACL。
            workspaceRoot = PrivateFiles.directory(workspaceRoot.resolve("wh"));
            legacyRoot = PrivateFiles.directory(legacyRoot.resolve("old"));
        }
        var dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=5000");
        keepAlive = dataSource.getConnection();
        jdbc = new JdbcTemplate(dataSource);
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
            user.setId(name.equals("owner") ? 1L : 2L);
            user.setUserName(name);
            return user;
        });
        // owner=管理员口径；other=普通用户（人人可创建口径：无 manage/assign）
        grants.put(1L, List.of("agent:view", "agent:manage", "agent:task:assign", "agent:task:view", "agent:task:operate"));
        grants.put(2L, List.of("agent:view", "agent:task:view", "agent:task:operate"));
        when(permissions.permissionCodes(anyLong())).thenAnswer(invocation -> grants.get(invocation.getArgument(0)));
        lines = mock(BusinessLineMapper.class);
        var line = new BusinessLineEntity();
        line.setBusinessLineCode("BL000012");
        line.setEnabled(true);
        line.setSupportedEnvironments("TEST,PROD");
        when(lines.findByCode("BL000012")).thenReturn(line);
        access = new AgentAccessService(permissions, lines, mapper, json);
        providers = mock(AiProviderConfigService.class);
        var provider = new AiProviderConfigEntity();
        provider.setId(1L);
        provider.setEnabled(true);
        provider.setChannelType("API");
        provider.setDefaultModel("configured-model");
        when(providers.requireExisting(1L)).thenReturn(provider);
        when(providers.getEnabledById(1L)).thenReturn(provider);
        var interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(new DataSourceTransactionManager(dataSource));
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var workbenchProxy = new ProxyFactory(new AgentWorkbenchService(mapper, access, providers, json, clock));
        workbenchProxy.addAdvice(interceptor);
        workbench = (AgentWorkbenchService) workbenchProxy.getProxy();
        storedReports = new AgentReportService(sessions.getMapper(cn.aslight.workhub.dao.agent.AgentReportMapper.class), json);
        var conversationProxy = new ProxyFactory(new AgentConversationService(mapper, access, workbench, storedReports,
                sessions.getMapper(cn.aslight.workhub.dao.agent.AgentMonitorRunMapper.class), json, clock));
        conversationProxy.addAdvice(interceptor);
        conversations = (AgentConversationService) conversationProxy.getProxy();
        var storeProxy = new ProxyFactory(new AgentRunStore(mapper, json, access, new AgentToolData(json), providers, new AgentCliProcessProbe(), clock));
        storeProxy.addAdvice(interceptor);
        store = (AgentRunStore) storeProxy.getProxy();
        configs = mock(SysConfigService.class);
        when(configs.findPlainValue(any(), any())).thenReturn(null);
        workspaces = new AgentWorkspaceService(TestPromptTemplates.stubEnabledConfigService(),
                new cn.aslight.workhub.service.ai.AiPromptTemplateRenderer(json),
                new AgentPlatformGuide(configs), access, json, workspaceRoot.toString());
        workbench.setMemoryCleanup(new AgentMemoryCleanup(mapper, workspaces, json, new DataSourceTransactionManager(dataSource)));
        memoryStore = new AgentMemoryStore(mapper, access, workspaces, json, clock,
                new org.springframework.transaction.support.TransactionTemplate(
                        new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource)));
        memoryGrants = new AgentMemoryGrants(memoryStore);
        memory = new AgentMemoryService(memoryStore, new AgentMemoryRuntime(memoryStore, memoryGrants, store));
        broadcaster = new AgentRunEventBroadcaster();
        hooks = mock(AgentTurnHooks.class);
    }

    @AfterEach
    void close() throws Exception {
        if (coordinator != null) coordinator.close();
        if (memoryStore != null) memoryStore.close();
        keepAlive.close();
    }

    protected AgentChatExecutionService chatService(Supplier<String> mode, Function<String, Path> transcripts) {
        return chatService(mode, transcripts, null);
    }

    /** preflightError 非空时协议的环境检查抛这个原因的异常，模拟 CLI 起不来（例如 PATH 上的 Node 不满足要求）。 */
    protected AgentChatExecutionService chatService(Supplier<String> mode, Function<String, Path> transcripts, String preflightError) {
        var protocol = new AgentCliProtocol() {
            // 两种通道共用本地夹具传输，只验证执行器的提示词选择，不依赖真实 CLI。
            @Override public boolean supports(AiProviderConfigEntity provider) { return "CLI".equals(provider.getChannelType()); }
            @Override public void preflight(AiProviderConfigEntity provider) throws IOException {
                if (preflightError != null) throw new IOException(preflightError);
            }
            @Override public cn.aslight.workhub.service.ai.CliTaskLaunch prepareChat(AiProviderConfigEntity provider, String model, String reasoningLevel, Path workspace,
                    Path turnDirectory, String resumeSessionId, String message, String mcpUrl, String token,
                    ChatConversation.Listener events) {
                lastMcpUrl = mcpUrl;
                lastMcpBearer = token;
                lastModel = model;
                lastReasoningLevel = reasoningLevel;
                Path transcript = transcripts.apply(resumeSessionId == null ? "create" : "resume");
                var builder = new ProcessBuilder(List.of(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-cp", System.getProperty("java.class.path"),
                        FakeZCodeChatCliProcess.class.getName(), mode.get(), transcript.toString()));
                return new cn.aslight.workhub.service.ai.CliTaskLaunch(builder,
                        new cn.aslight.workhub.service.ai.ZCodeChatConversation(json, workspace.resolve("work"), resumeSessionId,
                                AiCliType.selection(model, reasoningLevel != null && !reasoningLevel.isBlank() ? reasoningLevel : "disabled"),
                                message, mcpUrl, token, events));
            }
        };
        var properties = new cn.aslight.workhub.config.McpProperties();
        properties.setAccessToken("test-mcp-token");
        return new AgentChatExecutionService(mapper, store, workspaces, memory, mock(AiGatewayClient.class),
                List.of(protocol), broadcaster, json, properties, "", "8080", "",
                (adapter, provider, context, turn, resume, message, mcp, token, listener) -> {
                    adapter.preflight(provider);
                    var root = turn.root();
                    lastWorkspace = root;
                    Files.createDirectories(workspaceRoot.resolve(context.agentId()));
                    lastGuide = Files.readString(root.resolve("AGENTS.md"));
                    lastSchema = Files.readString(root.resolve(".workhub/report-schema.json"));
                    var session = root.resolve("CODEX".equals(provider.getCliType())
                            ? "home/codex/sessions/fixture.jsonl" : "storage/session.db");
                    if (resume == null) {
                        assertFalse(Files.exists(session));
                        Files.createDirectories(session.getParent());
                        Files.writeString(session, "本会话数据库");
                    } else assertEquals("本会话数据库", Files.readString(session));
                    var launch = adapter.prepareChat(provider, context.configuration().model(),
                            context.spec().reasoningLevel(), root, root.resolve("turn"), resume,
                            message, mcp, token, listener);
                    return new AgentCliLauncher.Prepared(launch, () -> {});
                });
    }

    protected void importFromOldRoot(String employee, AgentScope scope, String value) throws Exception {
        Path previous = legacyRoot.toRealPath();
        String slug = AgentMemoryFiles.slug(previous.resolve(employee).resolve("work"));
        Path old = Files.createDirectories(previous.resolve(employee).resolve("storage/cli/memories/projects")
                .resolve(slug).resolve("memory"));
        Files.writeString(old.resolve("approved.md"), value);
        Files.writeString(old.resolve("obsolete.md"), "OLD-UNUSED-ROW");
        var environment = new org.springframework.mock.env.MockEnvironment()
                .withProperty("workhub.agent.memory-import-roots.legacy", previous.toString());
        var migration = new AgentMemoryMigrations(memoryStore, environment);
        var generation = memoryStore.head(employee).generation();
        var plan = migration.preview(employee,
                new AgentMemoryRequests.Preview(List.of("LEGACY"), generation, "scan"), "owner");
        assertEquals(2, plan.pendingItems().size());
        var choices = plan.pendingItems().stream().map(item ->
                new AgentMemoryRequests.Classification(item, "SCOPED", scope, null)).toList();
        var ready = migration.classify(employee, plan.planId(),
                new AgentMemoryRequests.Classify(plan.planHash(), choices, generation, "allow"), "owner");
        var applied = migration.apply(employee, ready.planId(),
                new AgentMemoryRequests.Apply(ready.planHash(), generation, "apply"), "owner");
        assertEquals(2, applied.counts().get("added"));
        assertEquals(value, Files.readString(old.resolve("approved.md")));
        assertFalse(Files.exists(previous.resolve(".memory-store")));
    }

    protected void reopenMemoryStore() {
        memoryStore.close();
        memoryStore = new AgentMemoryStore(mapper, access, workspaces, json, clock,
                new org.springframework.transaction.support.TransactionTemplate(
                        new DataSourceTransactionManager(jdbc.getDataSource())));
        memoryGrants = new AgentMemoryGrants(memoryStore);
        memory = new AgentMemoryService(memoryStore, new AgentMemoryRuntime(memoryStore, memoryGrants, store));
    }

    protected AgentDefinitionResponse enabledAgent(String user, String channelType) {
        var agent = workbench.create(new AgentSaveRequest(null, new AgentConfiguration("叉车运维员",
                "按职责回答", 1L, channelType.equals("CLI") ? "fixture/glm-test" : null,
                List.of(new AgentScope("BL000012", "TEST")), null)), user);
        return workbench.setEnabled(agent.id(), agent.version(), true, "owner");
    }

    protected AgentRunEntity chatRun(AgentDefinitionResponse agent, String content, String requestKey, String user) {
        var conversation = conversations.create(agent.id(), new AgentConversationCreateRequest("今日巡检"), user);
        var turn = conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest(content, requestKey), user);
        return mapper.findRun(turn.run().id());
    }

    protected void useCliChannel() {
        providers.getEnabledById(1L).setChannelType("CLI");
        providers.getEnabledById(1L).setCliType("ZCODE");
        providers.getEnabledById(1L).setDefaultReasoningLevel("medium");
    }

    protected AgentChatExecutionService dispatcher(PatrolExecution patrol, AiGatewayClient gateway,
                                                  AgentWorkspaceService workspace, AgentMemoryService memories) {
        var service = new AgentChatExecutionService(mapper, store, workspace, memories, gateway, List.of(),
                broadcaster, json, new cn.aslight.workhub.config.McpProperties(), "", "8080", "");
        service.setPatrolExecution(patrol);
        return service;
    }

}
