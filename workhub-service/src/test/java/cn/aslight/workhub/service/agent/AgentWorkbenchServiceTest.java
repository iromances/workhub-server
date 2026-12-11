package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentIssueMapper;
import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.agent.AgentMonitorRunMapper;
import cn.aslight.workhub.dao.agent.AgentReportMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.dao.system.DictMapper;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.ai.AiProviderConfigService;
import cn.aslight.workhub.service.auth.PermissionContextService;
import org.apache.ibatis.session.Configuration;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.sql.Connection;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 用真实迁移、生产 Mapper 和 Spring 事务验证员工配置、员工定时、轮次入队与领取/失联恢复的一致性（REQ-c051a911）；
 * 定时派发见 {@link AgentScheduleDispatcherTest}，结束钩子见 {@link AgentTurnHooksTest}；不连接业务数据库或调用 AI。
 */
class AgentWorkbenchServiceTest {
    private static final List<String> OWNER_GRANTS = List.of("agent:view", "agent:manage", "agent:task:view", "agent:task:operate");
    private final ObjectMapper json = new ObjectMapper();
    private final MutableClock clock = new MutableClock(Instant.parse("2026-11-03T18:00:00Z"));
    private final AgentScope testScope = new AgentScope("BL000012", "TEST");
    private Connection keepAlive;
    private JdbcTemplate jdbc;
    private TransactionTemplate transaction;
    private AgentMapper mapper;
    private AgentMonitorRunMapper monitorRuns;
    private AgentWorkbenchService service;
    private AgentReportService reports;
    private AgentConversationService conversations;
    private final Map<Long, List<String>> grants = new ConcurrentHashMap<>();
    private AgentRunStore store;
    private AgentCliProcessProbe processes;
    private AiProviderConfigService providers;

    @BeforeEach
    void setUp() throws Exception {
        var dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=5000");
        keepAlive = dataSource.getConnection();
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE sys_permission(permission_code VARCHAR(100) PRIMARY KEY,permission_name VARCHAR(100),permission_type VARCHAR(30),parent_code VARCHAR(100),route_path VARCHAR(200),sort_order INT,enabled INT,remark VARCHAR(500))");
        jdbc.execute("CREATE TABLE sys_role(id BIGINT PRIMARY KEY,role_code VARCHAR(100))");
        jdbc.execute("CREATE TABLE sys_role_permission(role_id BIGINT,permission_code VARCHAR(100),UNIQUE(role_id,permission_code))");
        jdbc.update("INSERT INTO sys_role VALUES (1,'SUPER_ADMIN')");
        jdbc.execute("CREATE TABLE dict(id BIGINT AUTO_INCREMENT PRIMARY KEY, dict_type VARCHAR(64), dict_desc VARCHAR(128), enum_code VARCHAR(128), enum_desc VARCHAR(256), parent_code VARCHAR(128), root_code VARCHAR(128), sort_order INT DEFAULT 0, create_time DATETIME DEFAULT CURRENT_TIMESTAMP, create_by VARCHAR(64), modify_time DATETIME, delete_time DATETIME, delete_by VARCHAR(64), is_delete TINYINT DEFAULT 0, version INT DEFAULT 0, remark VARCHAR(512))");
        Path migrations = Path.of("../workhub-bootstrap/src/main/resources/db/schema/mysql");
        ScriptUtils.executeSqlScript(keepAlive, new FileSystemResource(migrations.resolve("V20261104_014200__add_agent_workbench.sql")));
        ScriptUtils.executeSqlScript(keepAlive, new FileSystemResource(migrations.resolve("V20261114_200000__add_agent_issue.sql")));
        ScriptUtils.executeSqlScript(keepAlive, new FileSystemResource(migrations.resolve("V20261122_150000__agent_structured_reports.sql")));
        AgentConversationSchema.apply(keepAlive);
        AgentChatOnlySchema.upgradeToChatOnly(keepAlive, jdbc);
        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(AgentMapper.class);
        configuration.addMapper(AgentReportMapper.class);
        configuration.addMapper(AgentMonitorRunMapper.class);
        configuration.addMapper(AgentIssueMapper.class);
        configuration.addMapper(DictMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        var sessions = new SqlSessionTemplate(factory.getObject());
        mapper = sessions.getMapper(AgentMapper.class);
        monitorRuns = sessions.getMapper(AgentMonitorRunMapper.class);

        var permissions = mock(PermissionContextService.class);
        when(permissions.requireActiveUser(anyString())).thenAnswer(invocation -> {
            String name = invocation.getArgument(0);
            var user = new SysUserEntity();
            // owner=管理员；other=普通用户（人人可创建口径，无 manage）；viewer=只读
            user.setId(switch (name) { case "owner" -> 1L; case "viewer" -> 3L; default -> 2L; });
            user.setUserName(name);
            return user;
        });
        grants.put(1L, OWNER_GRANTS);
        grants.put(2L, List.of("agent:view", "agent:task:view", "agent:task:operate"));
        grants.put(3L, List.of("agent:view", "agent:task:view"));
        when(permissions.permissionCodes(anyLong())).thenAnswer(invocation -> grants.get(invocation.getArgument(0)));
        var lines = mock(BusinessLineMapper.class);
        var line = new BusinessLineEntity();
        line.setBusinessLineCode("BL000012");
        line.setEnabled(true);
        line.setSupportedEnvironments("TEST,PROD");
        when(lines.findByCode("BL000012")).thenReturn(line);
        var access = new AgentAccessService(permissions, lines, mapper, json);
        providers = mock(AiProviderConfigService.class);
        var provider = new AiProviderConfigEntity();
        provider.setId(1L);
        provider.setEnabled(true);
        provider.setChannelType("API");
        provider.setDefaultModel("configured-model");
        when(providers.requireExisting(1L)).thenReturn(provider);
        when(providers.getEnabledById(1L)).thenReturn(provider);
        var cryptoProperties = new cn.aslight.workhub.config.PaymentProperties();
        cryptoProperties.setMasterKey("test-master-key");
        var manager = new DataSourceTransactionManager(dataSource);
        transaction = new TransactionTemplate(manager);
        var interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(manager);
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var workbenchProxy = new ProxyFactory(new AgentWorkbenchService(mapper, access, providers,
                new cn.aslight.workhub.service.payment.PaymentCryptoService(cryptoProperties), json, clock));
        workbenchProxy.addAdvice(interceptor);
        service = (AgentWorkbenchService) workbenchProxy.getProxy();
        var reportProxy = new ProxyFactory(new AgentReportService(sessions.getMapper(AgentReportMapper.class), json));
        reportProxy.addAdvice(interceptor);
        reports = (AgentReportService) reportProxy.getProxy();
        service.setReports(reports);
        service.setIssues(sessions.getMapper(AgentIssueMapper.class));
        service.setMonitorRuns(monitorRuns);
        var conversationProxy = new ProxyFactory(new AgentConversationService(mapper, access, service, reports, monitorRuns, json, clock));
        conversationProxy.addAdvice(interceptor);
        conversations = (AgentConversationService) conversationProxy.getProxy();
        processes = mock(AgentCliProcessProbe.class);
        when(processes.observe(any(), any(), any())).thenReturn("REMOTE_HOST");
        var storeProxy = new ProxyFactory(new AgentRunStore(mapper, json, access, new AgentToolData(json), providers, processes, clock));
        storeProxy.addAdvice(interceptor);
        store = (AgentRunStore) storeProxy.getProxy();
    }

    @AfterEach
    void close() throws Exception {
        keepAlive.close();
    }

    // ---- 员工配置 ----

    @Test
    void staleConfigUpdateCannotOverwriteNewerVersion() {
        var agent = enabledAgent();
        service.update(agent.id(), new AgentSaveRequest(agent.version(), config("已更新", "second-model"), null), "owner");
        assertThrows(IllegalStateException.class, () -> service.update(agent.id(), new AgentSaveRequest(agent.version(), config("旧页面", "first-model"), null), "owner"));
        assertEquals("已更新", service.detail(agent.id(), "owner").configuration().name());
    }

    @Test
    void descriptionRoundTripsWithoutPositionOrLegacyInstructionKeys() {
        // REQ-e9ff9caf：岗位已删除、职责改为描述；保存后的配置 JSON 只含 description，不再含 position/instructions
        var created = service.create(new AgentSaveRequest(null,
                new AgentConfiguration("描述员工", "叉车业务线的运维数字员工，负责巡检并输出报告", 1L, "model", List.of(), 20, 60, 1), null), "owner");
        assertEquals("叉车业务线的运维数字员工，负责巡检并输出报告", created.configuration().description());
        String stored = jdbc.queryForObject("SELECT configuration_json FROM pm_agent_definition WHERE id = ?", String.class, created.id());
        assertTrue(stored.contains("\"description\""), stored);
        assertFalse(stored.contains("\"position\""), stored);
        assertFalse(stored.contains("\"instructions\""), stored);
    }

    @Test
    void alertWebhookIsEncryptedAtRestAndRevealedOnDetail() {
        String webhookUrl = "https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=agent-token";
        var created = service.create(new AgentSaveRequest(null, config("巡检", "first-model"), webhookUrl), "owner");
        assertEquals(webhookUrl, created.alertWebhook());
        String stored = jdbc.queryForObject("SELECT alert_webhook FROM pm_agent_definition WHERE id=?", String.class, created.id());
        assertFalse(stored.contains("qyapi.weixin.qq.com"), "明文地址不得落库");
        assertTrue(stored.startsWith(AgentWorkbenchService.WEBHOOK_CIPHER_PREFIX), "应存密文");
        // 再次保存时缺省表示保持原值，空串或空白表示清除
        var kept = service.update(created.id(), new AgentSaveRequest(created.version(), config("巡检", "second-model"), null), "owner");
        assertEquals(webhookUrl, kept.alertWebhook());
        var cleared = service.update(kept.id(), new AgentSaveRequest(kept.version(), config("巡检", "second-model"), "  "), "owner");
        assertNull(cleared.alertWebhook());
        assertNull(jdbc.queryForObject("SELECT alert_webhook FROM pm_agent_definition WHERE id=?", String.class, created.id()));
        assertThrows(IllegalArgumentException.class, () -> service.update(cleared.id(),
                new AgentSaveRequest(cleared.version(), config("巡检", "second-model"), "https://example.com/hook"), "owner"));
        // 审计只记录地址的变化方式，不落地址
        for (String payload : jdbc.queryForList("SELECT payload_json FROM pm_agent_audit WHERE object_type='AGENT' AND object_id=?", String.class, created.id()))
            assertFalse(payload.contains("qyapi.weixin.qq.com"), payload);
        assertEquals(List.of("cleared", "kept"), jdbc.queryForList(
                "SELECT payload_json FROM pm_agent_audit WHERE object_type='AGENT' AND object_id=? AND action='UPDATE'", String.class, created.id()).stream()
                .map(payload -> json.readTree(payload).path("alertWebhook").asText()).sorted().toList());
    }

    @Test
    void disableCancelsQueuedTurnButKeepsInFlightOwnershipUntilExecutorStops() {
        var agent = enabledAgent();
        var queued = send(agent, "排队", "排队中的问题", "q").run();
        var running = send(agent, "执行", "执行中的问题", "r").run();
        jdbc.update("UPDATE pm_agent_run SET status='RUNNING',owner_token='worker-1',tool_token='tool-1',external_handle=? WHERE id=?",
                json.writeValueAsString(Map.of("kind", "CLI", "key", "cli:1", "host", "HOST")), running.id());
        var disabled = service.setEnabled(agent.id(), agent.version(), false, "owner");
        assertFalse(disabled.enabled());
        var cancelled = mapper.findRun(queued.id());
        assertEquals("CANCELLED", cancelled.status());
        assertTrue(cancelled.cancelRequested());
        var inFlight = mapper.findRun(running.id());
        assertEquals("CANCELLING", inFlight.status());
        assertEquals("worker-1", inFlight.ownerToken());
        assertEquals("tool-1", inFlight.toolToken());
        assertNotNull(inFlight.externalHandle());
        assertThrows(IllegalArgumentException.class, () -> send(agent, "新的", "停用后发送", "x"));
    }

    @Test
    void agentDeletionRequiresDisabledAgentPausedSchedulesAndFinishedTurns() {
        var agent = enabledAgent();
        service.updateSchedule(agent.id(), new AgentScheduleRequest(0L, "CRON", "0 */5 * * * *", "Asia/Shanghai", "RUN_ONCE", true), "巡检", "owner", "owner");
        var run = send(agent, "巡检", "执行中的问题", "r").run();
        jdbc.update("UPDATE pm_agent_run SET status='RUNNING',owner_token='worker-1' WHERE id=?", run.id());
        var enabledBlock = assertThrows(IllegalArgumentException.class, () -> service.deleteAgent(agent.id(), agent.version(), "owner"));
        assertTrue(enabledBlock.getMessage().contains("停用"));
        var disabled = service.setEnabled(agent.id(), agent.version(), false, "owner");
        var scheduleBlock = assertThrows(IllegalArgumentException.class, () -> service.deleteAgent(agent.id(), disabled.version(), "owner"));
        assertTrue(scheduleBlock.getMessage().contains("暂停"));
        long scheduleVersion = service.schedule(agent.id(), "owner").version();
        service.setScheduleEnabled(agent.id(), new AgentScheduleUpdateRequest(scheduleVersion, false), "owner");
        var unfinished = assertThrows(IllegalArgumentException.class, () -> service.deleteAgent(agent.id(), disabled.version(), "owner"));
        assertTrue(unfinished.getMessage().contains("未结束"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_definition", Integer.class));
        jdbc.update("UPDATE pm_agent_run SET status='CANCELLED',owner_token=NULL WHERE id=?", run.id());
        service.deleteAgent(agent.id(), disabled.version(), "owner");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_definition", Integer.class));
    }

    @Test
    void agentDeletionCascadesConversationsTurnsReportsIssuesAndMonitorLinksWithAudit() throws Exception {
        var agent = enabledAgent();
        var run = send(agent, "巡检", "出一份巡检报告", "k1").run();
        var claim = store.claim();
        var result = AgentReportContractTest.fixture();
        transaction.executeWithoutResult(status -> reports.save(store.get(run.id()), result, "raw"));
        store.finishChat(claim.id(), claim.ownerToken(), "报告已提交", null, null, null);
        monitorRuns.insert(run.id(), 7L, 99L);
        jdbc.update("INSERT INTO pm_agent_issue(id,agent_id,business_line_code,environment_code,domain,signature,title,severity,status,"
                        + "analysis_json,evidence_json,first_seen_at,last_seen_at,created_at,updated_at) "
                        + "VALUES (?,?,?,'TEST','SYSTEM_ALERT','sig-1','采集卡死','P0','OPEN','{}','[]',NOW(),NOW(),NOW(),NOW())",
                UUID.randomUUID().toString(), agent.id(), testScope.businessLineCode());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_report", Integer.class));
        var disabled = service.setEnabled(agent.id(), agent.version(), false, "owner");
        service.deleteAgent(agent.id(), disabled.version(), "owner");
        assertNull(mapper.findAgent(agent.id()));
        for (String table : List.of("pm_agent_conversation", "pm_agent_message", "pm_agent_run", "pm_agent_event", "pm_agent_report",
                "pm_agent_report_check", "pm_agent_report_finding", "pm_agent_report_evidence", "pm_agent_report_action",
                "pm_agent_issue", "pm_agent_monitor_run", "pm_agent_deliverable"))
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class), table);
        String payload = jdbc.queryForObject("SELECT payload_json FROM pm_agent_audit WHERE object_type='AGENT' AND action='DELETE' AND object_id=?",
                String.class, agent.id());
        var audit = json.readTree(payload);
        assertEquals(1, audit.path("deletedConversations").asInt());
        assertEquals(2, audit.path("deletedMessages").asInt());
        assertEquals(1, audit.path("deletedRuns").asInt());
        assertEquals(0, service.list("owner", 1, 20).total());
    }

    @Test
    void agentDeletionRequiresOwnershipAndCurrentVersion() {
        var agent = enabledAgent();
        var disabled = service.setEnabled(agent.id(), agent.version(), false, "owner");
        service.update(agent.id(), new AgentSaveRequest(disabled.version(), config("已改名", "second-model"), null), "owner");
        assertThrows(IllegalStateException.class, () -> service.deleteAgent(agent.id(), disabled.version(), "owner"));
        assertThrows(AccessDeniedException.class, () -> service.deleteAgent(agent.id(), service.detail(agent.id(), "owner").version(), "other"));
        assertEquals(1, service.list("owner", 1, 20).total());
    }

    @Test
    void intakePreflightChecksAssignmentAccessScopeAndAvailabilityWithoutCreatingTurns() {
        var agent = enabledAgent();
        var scopes = List.of(new AgentScope("BL000012", "TEST"));
        assertDoesNotThrow(() -> service.requireAssignable(agent.id(), scopes, "owner"));
        // 非归属人且无 agent:manage、只读用户、没有对话权限都不能选用
        assertThrows(AccessDeniedException.class, () -> service.requireAssignable(agent.id(), scopes, "other"));
        assertThrows(AccessDeniedException.class, () -> service.requireAssignable(agent.id(), scopes, "viewer"));
        assertThrows(IllegalArgumentException.class, () -> service.requireAssignable(agent.id(), List.of(new AgentScope("BL000012", "PROD")), "owner"));
        grants.put(1L, List.of("agent:view", "agent:manage"));
        assertThrows(AccessDeniedException.class, () -> service.requireAssignable(agent.id(), scopes, "owner"));
        grants.put(1L, OWNER_GRANTS);
        service.setEnabled(agent.id(), agent.version(), false, "owner");
        assertThrows(IllegalArgumentException.class, () -> service.requireAssignable(agent.id(), scopes, "owner"));
        assertEquals(0, mapper.countRunsByAgent(agent.id()));
    }

    // ---- 员工定时 ----

    @Test
    void schedulePauseAndResumeUseTheirOwnVersionAndNeedACycle() {
        var agent = enabledAgent();
        // 没有周期时不能启用：定时在对话里由数字员工设置
        assertThrows(IllegalArgumentException.class, () -> service.setScheduleEnabled(agent.id(), new AgentScheduleUpdateRequest(0L, true), "owner"));
        var view = service.updateSchedule(agent.id(), new AgentScheduleRequest(0L, "CRON", "0 30 6 * * *", "Asia/Shanghai", "SKIP", true),
                "  汇总前一日异常  ", "owner", "owner");
        assertEquals("0 30 6 * * *", view.cronExpression());
        assertEquals("Asia/Shanghai", view.zoneId());
        assertEquals("SKIP", view.misfirePolicy());
        assertTrue(view.enabled());
        assertEquals("汇总前一日异常", view.instruction());
        // 下次执行时间按北京时间 06:30 换算为 UTC 存库
        assertEquals(LocalDateTime.parse("2026-11-03T22:30:00"), view.nextRunAt());
        assertEquals(1, view.version());
        assertNull(view.lastScheduledAt());
        var paused = service.setScheduleEnabled(agent.id(), new AgentScheduleUpdateRequest(view.version(), false), "owner");
        assertFalse(paused.enabled());
        assertNull(paused.nextRunAt());
        assertEquals("汇总前一日异常", paused.instruction());
        assertEquals("0 30 6 * * *", paused.cronExpression());
        // 定时单独计版本，不影响员工配置版本；页面拿旧版本操作会被拒
        assertEquals(agent.version(), service.detail(agent.id(), "owner").version());
        assertThrows(IllegalStateException.class, () -> service.setScheduleEnabled(agent.id(), new AgentScheduleUpdateRequest(view.version(), true), "owner"));
        assertThrows(AccessDeniedException.class, () -> service.setScheduleEnabled(agent.id(), new AgentScheduleUpdateRequest(paused.version(), true), "viewer"));
        var resumed = service.setScheduleEnabled(agent.id(), new AgentScheduleUpdateRequest(paused.version(), true), "owner");
        assertTrue(resumed.enabled());
        assertEquals(LocalDateTime.parse("2026-11-03T22:30:00"), resumed.nextRunAt());
        assertEquals(paused.version() + 1, resumed.version());
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_audit WHERE object_type='AGENT' AND action='SCHEDULE'", Integer.class));
    }

    @Test
    void scheduleWritesRequireTheOperatePermissionAndValidInput() {
        var agent = enabledAgent();
        var daily = new AgentScheduleRequest(0L, "CRON", "0 0 9 * * *", "UTC", "RUN_ONCE", true);
        // 操作人须是员工归属人或 agent:manage，且持 agent:task:operate
        assertThrows(AccessDeniedException.class, () -> service.updateSchedule(agent.id(), daily, "巡检", "other", "other"));
        assertThrows(AccessDeniedException.class, () -> service.updateSchedule(agent.id(), daily, "巡检", "owner", "viewer"));
        assertThrows(IllegalArgumentException.class, () -> service.updateSchedule(agent.id(),
                new AgentScheduleRequest(0L, "CRON", "every day", "UTC", "RUN_ONCE", true), "巡检", "owner", "owner"));
        assertThrows(IllegalArgumentException.class, () -> service.updateSchedule(agent.id(),
                new AgentScheduleRequest(0L, "CRON", "0 0 9 * * *", "UTC", "SOMETIMES", true), "巡检", "owner", "owner"));
        assertThrows(IllegalArgumentException.class, () -> service.updateSchedule(agent.id(), daily, "x".repeat(12001), "owner", "owner"));
        assertThrows(IllegalStateException.class, () -> service.updateSchedule(agent.id(),
                new AgentScheduleRequest(9L, "CRON", "0 0 9 * * *", "UTC", "RUN_ONCE", true), "巡检", "owner", "owner"));
        assertEquals("MANUAL", mapper.findAgent(agent.id()).scheduleMode());
        // 定时轮次以员工归属人为发起人：归属人没有对话权限时不能启用，但可以暂停
        var plain = enabledAgent("other");
        grants.put(2L, List.of("agent:view", "agent:task:view"));
        assertThrows(AccessDeniedException.class, () -> service.updateSchedule(plain.id(),
                new AgentScheduleRequest(0L, "CRON", "0 0 9 * * *", "UTC", "RUN_ONCE", true), "巡检", "owner", "owner"));
        grants.put(2L, List.of("agent:view", "agent:task:view", "agent:task:operate"));
        var enabled = service.updateSchedule(plain.id(), new AgentScheduleRequest(0L, "CRON", "0 0 9 * * *", "UTC", "RUN_ONCE", true), "巡检", "owner", "owner");
        grants.put(2L, List.of("agent:view", "agent:task:view"));
        assertFalse(service.setScheduleEnabled(plain.id(), new AgentScheduleUpdateRequest(enabled.version(), false), "owner").enabled());
    }

    // ---- 轮次入队 ----

    @Test
    void enqueuedTurnKeepsConfigurationProviderAndScopeSnapshotWhenAgentChanges() {
        var agent = enabledAgent();
        var conversation = conversations.create(agent.id(), new AgentConversationCreateRequest("今日巡检"), "owner");
        var turn = conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest("整理我提供的资料", "k1"), "owner");
        var run = mapper.findRun(turn.run().id());
        assertEquals("QUEUED", run.status());
        assertEquals(conversation.id(), run.conversationId());
        assertEquals("chat:" + turn.userMessage().id(), run.triggerKey());
        assertNull(run.toolToken(), "工具令牌在领取时才签发");
        service.update(agent.id(), new AgentSaveRequest(agent.version(), config("新的职责", "second-model"), null), "owner");
        var stored = service.runDetail(agent.id(), run.id(), "owner");
        assertEquals("first-model", stored.configuration().model());
        assertEquals("整理我提供的资料", stored.spec().objective());
        assertEquals(List.of(testScope), stored.spec().scopes());
        assertEquals(1, stored.events().size());
        assertEquals("QUEUED", service.runDetail(agent.id(), run.id(), "owner").run().status());
        assertThrows(IllegalArgumentException.class, () -> service.runDetail("another-agent", run.id(), "owner"));
        assertThrows(AccessDeniedException.class, () -> service.runDetail(agent.id(), run.id(), "other"));
    }

    @Test
    void duplicateConcurrentSendsWithTheSameRequestKeyCreateOneTurn() throws Exception {
        var agent = enabledAgent();
        var conversation = conversations.create(agent.id(), new AgentConversationCreateRequest("并发重发"), "owner");
        try (var pool = Executors.newFixedThreadPool(6)) {
            List<Future<AgentConversationTurnResponse>> futures = new ArrayList<>();
            for (int i = 0; i < 12; i++)
                futures.add(pool.submit(() -> conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest("同一消息", "same"), "owner")));
            Set<String> ids = new HashSet<>();
            for (var future : futures) ids.add(future.get(10, TimeUnit.SECONDS).run().id());
            assertEquals(1, ids.size());
        }
        assertEquals(1, mapper.countRunsByAgent(agent.id()));
        assertEquals(2, mapper.countMessages(conversation.id()));
        assertThrows(IllegalArgumentException.class, () -> conversations.send(agent.id(), conversation.id(),
                new AgentMessageSendRequest("另一条消息", "same"), "owner"));
    }

    @Test
    void cancelIsIdempotentForFinishedTurnsAndProtectsVersionAndOwnership() {
        var agent = enabledAgent();
        var run = send(agent, "巡检", "停止我", "k1").run();
        assertThrows(AccessDeniedException.class, () -> service.cancel(agent.id(), run.id(), run.version(), "viewer"));
        assertThrows(AccessDeniedException.class, () -> service.cancel(agent.id(), run.id(), run.version(), "other"));
        assertThrows(IllegalStateException.class, () -> service.cancel(agent.id(), run.id(), run.version() + 1, "owner"));
        var cancelled = service.cancel(agent.id(), run.id(), run.version(), "owner");
        assertEquals("CANCELLED", cancelled.status());
        assertTrue(cancelled.cancelRequested());
        assertEquals("CANCELLED", service.cancel(agent.id(), run.id(), run.version(), "owner").status());
        assertThrows(IllegalArgumentException.class, () -> service.cancel("another-agent", run.id(), run.version(), "owner"));
    }

    // ---- 领取、令牌与失联恢复 ----

    @Test
    void concurrentWorkersClaimEveryTurnExactlyOnceAndEmployeesStaySerial() throws Exception {
        var agent = enabledAgent();
        for (int i = 0; i < 40; i++) {
            var another = enabledAgent();
            send(another, "并发领取", "问题 " + i, "k" + i);
        }
        try (var pool = Executors.newFixedThreadPool(6)) {
            List<Future<AgentRunEntity>> claims = new ArrayList<>();
            for (int i = 0; i < 48; i++) claims.add(pool.submit(() -> store.claim()));
            Set<String> ids = new HashSet<>();
            for (var future : claims) {
                var claim = future.get(10, TimeUnit.SECONDS);
                if (claim != null) assertTrue(ids.add(claim.id()), "同一个轮次不能被重复领取");
            }
            assertEquals(40, ids.size());
        }
        assertNull(store.claim());
        // 同一员工串行且先入队先执行：第二个会话的轮次在第一个轮次结束后才被领取
        var first = send(agent, "会话一", "第一个问题", "a1").run();
        clock.advance(1);
        var second = send(agent, "会话二", "第二个问题", "b1").run();
        var claim = store.claim();
        assertEquals(first.id(), claim.id());
        assertNull(store.claim());
        store.finishChat(claim.id(), claim.ownerToken(), "第一个问题已答复", null, null, null);
        var next = store.claim();
        assertEquals(second.id(), next.id());
        assertNotEquals(claim.ownerToken(), next.ownerToken());
        store.finishChat(next.id(), next.ownerToken(), "第二个问题已答复", null, null, null);
        assertNull(store.claim());
    }

    @Test
    void claimIssuesOwnerAndToolTokensThatExpireWhenTheTurnEnds() {
        var agent = enabledAgent();
        var run = send(agent, "巡检", "看下今早的账务差异", "k1").run();
        // 排队中的轮次还不能使用对话内工具
        assertThrows(IllegalArgumentException.class, () -> store.toolContext(run.id()));
        var claim = store.claim();
        assertNotNull(claim.ownerToken());
        assertNotNull(claim.toolToken());
        assertNotEquals(claim.ownerToken(), claim.toolToken(), "工具令牌与执行器租约是两个凭据");
        var context = store.toolContext(claim.id());
        assertEquals(agent.id(), context.agentId());
        assertEquals("owner", context.requestedBy());
        assertEquals("看下今早的账务差异", context.spec().objective());
        // 工具事件按键幂等
        var first = transaction.execute(status -> store.recordToolEvent(claim.id(), "report:submitted", "REPORT_SUBMITTED", Map.of("path", "report.json")));
        var again = transaction.execute(status -> store.recordToolEvent(claim.id(), "report:submitted", "REPORT_SUBMITTED", Map.of("path", "report.json")));
        assertEquals(first.id(), again.id());
        assertEquals(1, store.events(claim.id()).stream().filter(event -> "REPORT_SUBMITTED".equals(event.kind())).count());
        // 工具令牌不能当租约用
        assertThrows(AgentRunStore.LeaseLost.class, () -> store.finish(claim.id(), claim.toolToken(), "FAILED", null, null));
        assertThrows(IllegalArgumentException.class, () -> store.finishChat(claim.id(), claim.ownerToken(), "  ", null, null, null));
        assertThrows(IllegalArgumentException.class, () -> store.finish(claim.id(), claim.ownerToken(), "COMPLETED", "回复", null));
        store.finishChat(claim.id(), claim.ownerToken(), "已核对 12 条规则", null, null, null);
        var done = store.get(claim.id());
        assertEquals("COMPLETED", done.status());
        assertNull(done.ownerToken());
        assertNull(done.toolToken(), "轮次结束后工具令牌失效");
        assertThrows(IllegalArgumentException.class, () -> store.toolContext(claim.id()));
        assertThrows(AgentRunStore.LeaseLost.class, () -> store.finish(claim.id(), claim.ownerToken(), "FAILED", null, null));
        assertEquals("已核对 12 条规则", mapper.findMessage(run.conversationId(), mapper.findRun(run.id()).messageId()).content());
    }

    @Test
    void toolCallsRecheckAuthorizationOnEveryUse() {
        var agent = enabledAgent();
        var run = send(agent, "巡检", "看下今早的账务差异", "k1").run();
        var claim = store.claim();
        assertEquals(agent.id(), store.toolContext(claim.id()).agentId());
        // 归属人被收回对话权限
        grants.put(1L, List.of("agent:view", "agent:manage"));
        assertThrows(AccessDeniedException.class, () -> store.toolContext(claim.id()));
        grants.put(1L, OWNER_GRANTS);
        assertEquals(agent.id(), store.toolContext(claim.id()).agentId());
        // 员工停用后本轮不能再使用工具（停用同时请求取消）
        var current = service.detail(agent.id(), "owner");
        service.setEnabled(agent.id(), current.version(), false, "owner");
        assertEquals("CANCELLING", mapper.findRun(run.id()).status());
        assertThrows(AccessDeniedException.class, () -> store.toolContext(claim.id()));
    }

    @Test
    void expiredLeaseWithoutUnresolvedCallPutsTheTurnBackInQueue() {
        var agent = enabledAgent();
        var run = send(agent, "巡检", "重启前刚领取", "k1").run();
        var lost = store.claim();
        clock.advance(AgentRunStore.LEASE_SECONDS + 1);
        store.recoverExpired(run.id());
        var requeued = store.get(run.id());
        assertEquals("QUEUED", requeued.status());
        assertNull(requeued.ownerToken());
        assertNull(requeued.toolToken(), "重新领取时换发新令牌，旧令牌作废");
        assertTrue(store.events(run.id()).stream().anyMatch(event -> "RECOVERY".equals(event.kind())));
        assertThrows(AgentRunStore.LeaseLost.class, () -> store.requireActive(run.id(), lost.ownerToken()));
        // 租约未过期的轮次不受恢复影响
        var again = store.claim();
        assertEquals(run.id(), again.id());
        assertNotEquals(lost.ownerToken(), again.ownerToken());
        assertNotEquals(lost.toolToken(), again.toolToken());
        store.recoverExpired(run.id());
        assertEquals("RUNNING", store.get(run.id()).status());
    }

    @Test
    void lostExecutorWhoseCliProcessIsGoneEndsAsFailedAndInvalidatesTheToolToken() {
        var agent = enabledAgent();
        var run = send(agent, "巡检", "执行中宕机", "k1").run();
        var claim = store.claim();
        store.beginNative(claim.id(), claim.ownerToken(), "cli:1", "HOST");
        store.nativeStarted(claim.id(), claim.ownerToken(), "cli:1", 4242L, "2026-11-03T18:00:00Z");
        when(processes.observe("HOST", 4242L, "2026-11-03T18:00:00Z")).thenReturn("PARENT_NOT_FOUND");
        clock.advance(AgentRunStore.LEASE_SECONDS + 1);
        store.recoverExpired(run.id());
        var settled = store.get(run.id());
        assertEquals("FAILED", settled.status());
        assertTrue(settled.errorMessage().contains("执行器失联"), settled.errorMessage());
        assertNull(settled.ownerToken());
        assertNull(settled.leaseUntil());
        assertNull(settled.toolToken());
        assertNull(settled.externalHandle());
        var result = store.event(run.id(), "cli:1:result");
        assertEquals("CLI_RESULT", result.kind());
        assertTrue(json.readTree(result.payloadJson()).path("processTreeStopped").asBoolean());
        assertThrows(IllegalArgumentException.class, () -> store.toolContext(claim.id()));
        // 失联收尾的轮次可以重发
        var message = conversations.detail(agent.id(), run.conversationId(), null, 20, "owner").messages().items().getFirst();
        assertEquals("FAILED", message.status());
        assertTrue(message.retryAllowed());
    }

    @Test
    void cancelRequestedWhileExecutorWasLostEndsAsCancelled() {
        var agent = enabledAgent();
        var run = send(agent, "巡检", "执行中停止", "k1").run();
        var claim = store.claim();
        store.beginNative(claim.id(), claim.ownerToken(), "cli:1", "HOST");
        store.nativeStarted(claim.id(), claim.ownerToken(), "cli:1", 4242L, "2026-11-03T18:00:00Z");
        assertEquals("CANCELLING", service.cancel(agent.id(), run.id(), mapper.findRun(run.id()).version(), "owner").status());
        when(processes.observe("HOST", 4242L, "2026-11-03T18:00:00Z")).thenReturn("PID_REUSED");
        clock.advance(AgentRunStore.LEASE_SECONDS + 1);
        store.recoverExpired(run.id());
        assertEquals("CANCELLED", store.get(run.id()).status());
        assertNull(store.get(run.id()).toolToken());
    }

    @Test
    void lostExecutorWithLiveProcessWaitsThenSettlesAfterTheRunBudget() {
        var agent = enabledAgent();
        var run = send(agent, "巡检", "进程还在但执行器失联", "k1").run();
        var claim = store.claim();
        store.beginNative(claim.id(), claim.ownerToken(), "cli:1", "HOST");
        store.nativeStarted(claim.id(), claim.ownerToken(), "cli:1", 4242L, "2026-11-03T18:00:00Z");
        when(processes.observe("HOST", 4242L, "2026-11-03T18:00:00Z")).thenReturn("RUNNING");
        clock.advance(AgentRunStore.LEASE_SECONDS + 1);
        store.recoverExpired(run.id());
        // 进程仍在运行：保留持有者、租约、令牌与句柄，等下一轮再探测；期间工具调用被拒绝
        var waiting = store.get(run.id());
        assertEquals("WAITING_RESOURCE", waiting.status());
        assertNotNull(waiting.ownerToken());
        assertNotNull(waiting.toolToken());
        assertNotNull(waiting.externalHandle());
        assertTrue(waiting.errorMessage().contains("待核实"), waiting.errorMessage());
        assertThrows(IllegalArgumentException.class, () -> store.toolContext(waiting.id()));
        clock.advance(60);
        store.recoverExpired(run.id());
        assertEquals("WAITING_RESOURCE", store.get(run.id()).status());
        // 超过运行预算（60 秒）加宽限（600 秒）仍无结果：按无结果收尾，并如实记录没有取得进程树停止的确认
        clock.advance(540);
        store.recoverExpired(run.id());
        var settled = store.get(run.id());
        assertEquals("FAILED", settled.status());
        assertTrue(settled.errorMessage().contains("超过运行预算"), settled.errorMessage());
        assertNull(settled.toolToken());
        assertFalse(json.readTree(store.event(run.id(), "cli:1:result").payloadJson()).path("processTreeStopped").asBoolean());
        assertEquals("TIME_SETTLED", json.readTree(store.event(run.id(), "cli:1:result").payloadJson()).path("processObservation").asText());
    }

    @Test
    void lateApiReceiptIsKeptAndTheTurnIsRecoveredWithoutBeingDeclaredLost() {
        var agent = enabledAgent();
        var run = send(agent, "巡检", "回执迟到", "k1").run();
        var claim = store.claim();
        store.beginModel(claim.id(), claim.ownerToken(), Map.of("providerConfigId", 1, "timeoutSeconds", 30));
        clock.advance(AgentRunStore.LEASE_SECONDS + 1);
        store.recoverExpired(run.id());
        var waiting = store.get(run.id());
        assertEquals("WAITING_RESOURCE", waiting.status());
        assertNotNull(waiting.externalHandle(), "调用结果未确认前不能重发");
        // 原执行者在租约失效后交回回执：回执留痕，但不能再据此收尾
        store.endModel(claim.id(), claim.ownerToken(), 1, Map.of("text", "迟到的回复"));
        assertEquals("MODEL_RESPONSE", store.event(run.id(), "step:1:response").kind());
        assertThrows(AgentRunStore.LeaseLost.class, () -> store.finishChat(claim.id(), claim.ownerToken(), "迟到的回复", null, null, null));
        clock.advance(AgentRunStore.LEASE_SECONDS + 90);
        store.recoverExpired(run.id());
        // 调用已有回执：不算“没有取得回复”，回到排队重新执行
        var recovered = store.get(run.id());
        assertEquals("QUEUED", recovered.status());
        assertNull(recovered.ownerToken());
        assertNull(recovered.externalHandle());
        assertThrows(AgentRunStore.LeaseLost.class, () -> store.requireActive(run.id(), claim.ownerToken()));
    }

    @Test
    void lostApiExecutorEndsAsFailedAfterTimeoutPlusGrace() {
        var agent = enabledAgent();
        var run = send(agent, "巡检", "调用超时无回执", "k1").run();
        var claim = store.claim();
        store.beginModel(claim.id(), claim.ownerToken(), Map.of("providerConfigId", 1, "timeoutSeconds", 30));
        clock.advance(AgentRunStore.LEASE_SECONDS + 1);
        store.recoverExpired(run.id());
        assertEquals("WAITING_RESOURCE", store.get(run.id()).status());
        clock.advance(89);
        store.recoverExpired(run.id());
        assertEquals("WAITING_RESOURCE", store.get(run.id()).status());
        clock.advance(1);
        store.recoverExpired(run.id());
        var settled = store.get(run.id());
        assertEquals("FAILED", settled.status());
        assertTrue(settled.errorMessage().contains("AI 调用已超时"), settled.errorMessage());
        assertNull(settled.toolToken());
    }

    private AgentDefinitionResponse enabledAgent() { return enabledAgent("owner"); }

    private AgentDefinitionResponse enabledAgent(String user) {
        var agent = service.create(new AgentSaveRequest(null, config("巡检", "first-model"), null), user);
        return service.setEnabled(agent.id(), agent.version(), true, user);
    }

    private AgentConversationTurnResponse send(AgentDefinitionResponse agent, String title, String content, String requestKey) {
        var conversation = conversations.create(agent.id(), new AgentConversationCreateRequest(title), "owner");
        return conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest(content, requestKey), "owner");
    }

    private AgentConfiguration config(String name, String model) {
        return new AgentConfiguration(name, "叉车业务线的运维数字员工，负责巡检并输出报告", 1L, model, List.of(testScope), 20, 60, 1);
    }

    /** 可拨动的时钟：验证“超时 + 宽限”“运行预算 + 宽限”这类按时间收尾的分支。 */
    private static final class MutableClock extends Clock {
        private Instant at;
        MutableClock(Instant at) { this.at = at; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return at; }
        void advance(long seconds) { at = at.plusSeconds(seconds); }
    }
}
