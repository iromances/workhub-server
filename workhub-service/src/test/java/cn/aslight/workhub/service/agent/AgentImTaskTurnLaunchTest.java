package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.agent.AgentMonitorRunMapper;
import cn.aslight.workhub.dao.agent.AgentReportMapper;
import cn.aslight.workhub.dao.im.AgentImBindingMapper;
import cn.aslight.workhub.dao.im.AgentImTaskMapper;
import cn.aslight.workhub.dao.im.ImAgentIntegrationSchema;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentDefinitionResponse;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.agent.AgentSaveRequest;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.model.im.AgentImBindingEntity;
import cn.aslight.workhub.model.im.AgentImTaskEntity;
import cn.aslight.workhub.model.im.ImAccess;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.ai.AiProviderConfigService;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.im.ImAgentClient;
import cn.aslight.workhub.service.im.ImAgentClient.ImTaskContext;
import cn.aslight.workhub.service.im.ImAgentSettings;
import cn.aslight.workhub.service.im.ImBindingService;
import cn.aslight.workhub.service.im.ImResultMasker;
import cn.aslight.workhub.service.im.ImTaskAttachments;
import cn.aslight.workhub.service.im.ImTaskExecutionService;
import cn.aslight.workhub.service.im.ImTaskModels;
import cn.aslight.workhub.service.mcp.McpExternalOutputMasker;
import cn.aslight.workhub.service.system.PermissionTestSchema;
import org.apache.ibatis.session.Configuration;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import tools.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static cn.aslight.workhub.model.agent.AgentConversationEntity.AGENT_TASK;
import static cn.aslight.workhub.model.im.AgentImBindingEntity.RUN_MODE_SERVER;
import static cn.aslight.workhub.model.im.AgentImBindingEntity.STATUS_ACTIVE;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_ACCEPTED;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_QUEUED;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_REPORTED;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * REQ-f28567e3 T-09：任务处理与真实的数字员工运行时接在一起。数字员工的表用真实迁移建在 H2（MODE=MySQL）上，
 * {@code startImTurn}、入队、事务都是生产代码；接入平台这一侧（平台、绑定服务、模型取值、附件）用替身。
 * 核对三件事：发起后轮次快照里的模型就是群设置解析出来的模型；「改成已发起」和「建会话入队」在同一个事务里，
 * 改不到就会话、消息、轮次一起回滚；入队被拒时任务按失败收口并把原因交回。
 */
class AgentImTaskTurnLaunchTest {
    /** 一期迁移（已执行过，文件不改）：这里的平台任务表从它建出来，再走改名迁移。 */
    private static final String PHASE_ONE_MIGRATION =
            "../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261224_093500__im_agent_integration.sql";
    private static final String GATEWAY = "http://127.0.0.1:9/agent/v1";
    private static final String TOKEN = "unit-token";
    private static final AgentScope SCOPE = new AgentScope("BL000012", "TEST");
    private final ObjectMapper json = new ObjectMapper();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-24T09:00:00Z"), ZoneOffset.UTC);
    private final LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    private final Map<Long, List<String>> grants = new ConcurrentHashMap<>();
    private Connection keepAlive;
    private AgentMapper mapper;
    private AgentImTaskMapper imTasks;
    private AgentWorkbenchService workbench;
    private AgentConversationService service;
    private AiProviderConfigEntity provider;
    private AgentImBindingMapper bindings;
    private ImBindingService bindingService;
    private ImAgentClient client;
    private AgentExecutionCoordinator coordinator;
    private ImTaskModels models;
    private DataSourceTransactionManager transactions;
    private volatile String boundAgentId;

    @BeforeEach
    void setUp() throws Exception {
        var dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=5000");
        keepAlive = dataSource.getConnection();
        var jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE sys_permission(permission_code VARCHAR(100) PRIMARY KEY,permission_name VARCHAR(100),permission_type VARCHAR(30),parent_code VARCHAR(100),route_path VARCHAR(200),sort_order INT,enabled INT,remark VARCHAR(500))");
        jdbc.execute("CREATE TABLE sys_role(id BIGINT PRIMARY KEY,role_code VARCHAR(100))");
        jdbc.execute("CREATE TABLE sys_role_permission(role_id BIGINT,permission_code VARCHAR(100),UNIQUE(role_id,permission_code))");
        jdbc.update("INSERT INTO sys_role VALUES (1,'SUPER_ADMIN')");
        ScriptUtils.executeSqlScript(keepAlive, new FileSystemResource("../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261104_014200__add_agent_workbench.sql"));
        AgentConversationSchema.apply(keepAlive);
        AgentChatOnlySchema.upgradeToChatOnly(keepAlive, jdbc);
        // 平台任务表：一期迁移里那一条建表语句（旧名字），再执行改名迁移里与它有关的语句，表名列名和真实库一致
        PermissionTestSchema.statements(PHASE_ONE_MIGRATION).stream()
                .filter(statement -> statement.startsWith("CREATE TABLE IF NOT EXISTS pm_agent_im_task"))
                .forEach(jdbc::execute);
        ImAgentIntegrationSchema.applyNamingMigrationFor(jdbc, "pm_agent_im_task");

        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        for (Class<?> type : List.of(AgentMapper.class, AgentReportMapper.class, AgentMonitorRunMapper.class, AgentImTaskMapper.class)) {
            configuration.addMapper(type);
        }
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        var sessions = new SqlSessionTemplate(factory.getObject());
        mapper = sessions.getMapper(AgentMapper.class);
        imTasks = sessions.getMapper(AgentImTaskMapper.class);

        // owner 是归属人；member 是接入平台里 @ 的普通同事；disabled 是已停用的账号
        var permissions = mock(PermissionContextService.class);
        Map<String, Long> accounts = Map.of("owner", 1L, "member", 2L, "disabled", 3L);
        when(permissions.requireActiveUser(anyString())).thenAnswer(invocation -> {
            String name = invocation.getArgument(0);
            if ("disabled".equals(name)) throw new IllegalArgumentException("账号已停用");
            var user = new SysUserEntity();
            user.setId(accounts.getOrDefault(name, 9L));
            user.setUserName(name);
            return user;
        });
        grants.put(1L, List.of("agent:view", "agent:manage", "agent:task:view", "agent:task:operate"));
        grants.put(2L, List.of("agent:view"));
        when(permissions.permissionCodes(anyLong())).thenAnswer(invocation -> grants.getOrDefault(invocation.getArgument(0), List.of()));
        var lines = mock(BusinessLineMapper.class);
        var line = new BusinessLineEntity();
        line.setBusinessLineCode("BL000012");
        line.setEnabled(true);
        line.setSupportedEnvironments("TEST,PROD");
        when(lines.findByCode("BL000012")).thenReturn(line);
        var access = new AgentAccessService(permissions, lines, mapper, json);
        ReflectionTestUtils.setField(access, "imTasks", imTasks);
        var providers = mock(AiProviderConfigService.class);
        provider = new AiProviderConfigEntity();
        provider.setId(1L);
        provider.setEnabled(true);
        provider.setChannelType("CLI");
        provider.setCliType("ZCODE");
        provider.setDefaultModel("new-provider/glm-5.3");
        provider.setDefaultReasoningLevel("medium");
        when(providers.requireExisting(1L)).thenReturn(provider);
        when(providers.getEnabledById(1L)).thenReturn(provider);

        var transactions = new DataSourceTransactionManager(dataSource);
        var interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(transactions);
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        workbench = proxy(new AgentWorkbenchService(mapper, access, providers, json, clock), interceptor);
        var conversations = new AgentConversationService(mapper, access, workbench,
                new AgentReportService(sessions.getMapper(AgentReportMapper.class), json),
                sessions.getMapper(AgentMonitorRunMapper.class), json, clock);
        ReflectionTestUtils.setField(conversations, "imTasks", imTasks);
        service = proxy(conversations, interceptor);

        // 接入平台这一侧的替身
        bindings = mock(AgentImBindingMapper.class);
        when(bindings.findById(1L)).thenAnswer(invocation -> binding());
        bindingService = mock(ImBindingService.class);
        when(bindingService.access(any())).thenReturn(new ImAccess(GATEWAY, TOKEN));
        client = mock(ImAgentClient.class);
        when(client.context(anyString(), anyString(), anyString())).thenReturn(new ImTaskContext("grp_workhub", null, List.of()));
        coordinator = mock(AgentExecutionCoordinator.class);
        models = mock(ImTaskModels.class);
        this.transactions = transactions;
    }

    @AfterEach
    void close() throws Exception {
        keepAlive.close();
    }

    /** 群设置的模型经 startImTurn 写进会话，入队快照取到的就是它；任务改成已发起，并记下轮次里实际的模型。 */
    @Test
    void theTurnRunsOnTheGroupsModelAndTheTaskBecomesQueuedWithIt() {
        var agent = enabledAgent("owner");
        imTask("im_t001", "member");
        when(models.forTurn(1L, "grp_workhub", mapper.findAgent(agent.id())))
                .thenReturn(new AgentConfigurationModelService.Selection(1L, "new-provider/glm-5.4", "high"));
        processor(imTasks).start(imTasks.findByImTaskId("im_t001"));

        await("im_t001", STATUS_QUEUED);
        var task = imTasks.findByImTaskId("im_t001");
        AgentRunEntity run = mapper.findRun(task.getRunId());
        assertEquals("QUEUED", run.status());
        assertEquals("new-provider/glm-5.4", json.readValue(run.configurationJson(), AgentConfiguration.class).model(),
                "运行记录里的模型是群设置解析出来的值");
        assertEquals("new-provider/glm-5.4", task.getModelUsed());
        assertEquals("member", run.requestedBy(), "发起人是 @ 的人");
        var conversation = mapper.findConversation(task.getConversationId());
        assertEquals(AGENT_TASK, conversation.source());
        assertEquals("im_t001", conversation.sourceRef());
        assertEquals("new-provider/glm-5.4", conversation.model());
        verify(client).context(GATEWAY, TOKEN, "im_t001");
        verify(coordinator).drain();
        verify(client, never()).fail(any(), any(), any(), any(), any());
        assertEquals(1L, mapper.countRunsByAgent(agent.id()));
    }

    /** 「改成已发起」改不到时：会话、消息、轮次随事务一起回滚，任务留在已接单等对账，不交回、不派发。 */
    @Test
    void whenTheTaskCannotBeMarkedQueuedTheConversationMessagesAndRunAreRolledBack() {
        var agent = enabledAgent("owner");
        imTask("im_t002", "member");
        AgentImTaskMapper guarded = mock(AgentImTaskMapper.class, delegatesTo(imTasks));
        doReturn(0).when(guarded).markQueued(anyLong(), anyString(), anyString(), any(), any());

        processor(guarded).start(imTasks.findByImTaskId("im_t002"));

        verify(guarded, timeout(10_000)).markQueued(eq(imTasks.findByImTaskId("im_t002").getId()), anyString(), anyString(), any(), any());
        var task = imTasks.findByImTaskId("im_t002");
        assertEquals(STATUS_ACCEPTED, task.getStatus(), "任务没有变成已发起");
        assertNull(task.getConversationId(), "会话登记随事务回滚");
        assertNull(task.getRunId());
        assertEquals(0L, mapper.countRunsByAgent(agent.id()), "轮次没有留下");
        assertEquals(0L, mapper.countConversationsByAgent(agent.id()), "会话没有留下");
        assertEquals(0L, mapper.countMessagesByAgent(agent.id()), "消息没有留下");
        verify(coordinator, never()).drain();
        verify(client, never()).fail(any(), any(), any(), any(), any());
        verify(client, never()).complete(any(), any(), any(), any());
    }

    /** 入队被拒（发起人的账号停用了）：任务按失败收口，原因交回接入平台，不留会话和轮次。 */
    @Test
    void aRefusedTurnClosesTheTaskAsFailedAndReportsTheReason() {
        var agent = enabledAgent("owner");
        imTask("im_t003", "disabled");

        processor(imTasks).start(imTasks.findByImTaskId("im_t003"));

        await("im_t003", STATUS_REPORTED);
        var task = imTasks.findByImTaskId("im_t003");
        assertEquals("START_FAILED", task.getFailureCode());
        assertEquals("处理失败：账号已停用", task.getFailureMessage());
        assertNull(task.getRunId());
        verify(client).fail(GATEWAY, TOKEN, "im_t003", "internal_error", "处理失败：账号已停用");
        assertEquals(0L, mapper.countRunsByAgent(agent.id()), "被拒的发起不留轮次");
        assertEquals(0L, mapper.countConversationsByAgent(agent.id()), "被拒的发起不留会话");
        verify(coordinator, never()).drain();
    }

    // ---- 造数 ----

    private ImTaskExecutionService processor(AgentImTaskMapper taskMapper) {
        var settings = mock(ImAgentSettings.class);
        when(settings.current()).thenReturn(new ImAgentSettings.Settings(true, "SERVER", null, null, 2_000, 4, 9_000, false));
        return new ImTaskExecutionService(taskMapper, bindings, mapper, bindingService, client, settings,
                new ImResultMasker(new McpExternalOutputMasker(null)), models, mock(ImTaskAttachments.class), service, coordinator,
                transactions, json);
    }

    private AgentImBindingEntity binding() {
        var binding = new AgentImBindingEntity();
        binding.setId(1L);
        binding.setAgentId(boundAgentId);
        binding.setImAgentId("agt_owner_001");
        binding.setImAgentName("owner的分身");
        binding.setRunMode(RUN_MODE_SERVER);
        binding.setStatus(STATUS_ACTIVE);
        return binding;
    }

    private AgentImTaskEntity imTask(String imTaskId, String requester) {
        var task = new AgentImTaskEntity();
        task.setBindingId(1L);
        task.setImTaskId(imTaskId);
        task.setImGroupId("grp_workhub");
        task.setTriggerText("@owner的分身 这个需求几号上线？");
        task.setSenderId(requester);
        task.setSenderDisplayName(requester + "的显示名");
        task.setRequesterUsername(requester);
        task.setStatus(STATUS_ACCEPTED);
        task.setReportAttempts(0);
        task.setImAcceptBefore(now.plusMinutes(4));
        task.setImDeadlineAt(now.plusHours(24));
        task.setAcceptedAt(now);
        task.setCreatedAt(now.minusMinutes(1));
        task.setUpdatedAt(now);
        imTasks.insert(task);
        return task;
    }

    private AgentDefinitionResponse enabledAgent(String owner) {
        var configuration = new AgentConfiguration("owner的分身", "替归属人回答同事的日常问题", 1L, "first-model", List.of(SCOPE), null);
        var created = workbench.create(new AgentSaveRequest(null, configuration), owner);
        var enabled = workbench.setEnabled(created.id(), created.version(), true, owner);
        boundAgentId = enabled.id();
        return enabled;
    }

    /** 任务处理在后台线程里发起：等任务的状态变成其中之一，最多 10 秒。 */
    private void await(String imTaskId, String... statuses) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            if (List.of(statuses).contains(imTasks.findByImTaskId(imTaskId).getStatus())) return;
            try {
                Thread.sleep(20);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
        }
        fail("任务 " + imTaskId + " 没有在 10 秒内变成 " + List.of(statuses) + "，现在是 " + imTasks.findByImTaskId(imTaskId).getStatus());
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(T target, TransactionInterceptor interceptor) {
        var factory = new ProxyFactory(target);
        factory.addAdvice(interceptor);
        return (T) factory.getProxy();
    }
}
