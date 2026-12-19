package cn.aslight.workhub.service.agent;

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
import cn.aslight.workhub.service.ops.patrol.PatrolReconcileService;
import cn.aslight.workhub.service.ops.patrol.PatrolTaskService;
import org.apache.ibatis.session.Configuration;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 员工定时派发（REQ-c051a911）：到点新开来源为 SCHEDULE 的会话并写入首条使用者消息，先推进“下次执行时间”再发起；
 * 用真实迁移与生产 Mapper 验证，不调用 AI。固定时钟 2026-11-03T18:00:00Z（北京时间 2026-11-04 02:00）。
 */
class AgentScheduleDispatcherTest {
    private static final LocalDateTime NOW = LocalDateTime.parse("2026-11-03T18:00:00");
    private static final List<String> OWNER_GRANTS = List.of("agent:view", "agent:manage", "agent:task:view", "agent:task:operate");
    private final ObjectMapper json = new ObjectMapper();
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-03T18:00:00Z"), ZoneOffset.UTC);
    private Connection keepAlive;
    private JdbcTemplate jdbc;
    private AgentMapper mapper;
    private AgentWorkbenchService workbench;
    private AgentConversationService conversations;
    private AgentScheduleDispatcher dispatcher;
    private final Map<Long, List<String>> grants = new ConcurrentHashMap<>();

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
        configuration.addMapper(DictMapper.class);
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
        grants.put(1L, OWNER_GRANTS);
        grants.put(2L, List.of("agent:view", "agent:task:view", "agent:task:operate"));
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
        provider.setChannelType("API");
        provider.setDefaultModel("configured-model");
        when(providers.requireExisting(1L)).thenReturn(provider);
        when(providers.getEnabledById(1L)).thenReturn(provider);
        var cryptoProperties = new cn.aslight.workhub.config.PaymentProperties();
        cryptoProperties.setMasterKey("test-master-key");
        var manager = new DataSourceTransactionManager(dataSource);
        var interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(manager);
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var workbenchProxy = new ProxyFactory(new AgentWorkbenchService(mapper, access, providers,
                new cn.aslight.workhub.service.payment.PaymentCryptoService(cryptoProperties), json, clock));
        workbenchProxy.addAdvice(interceptor);
        workbench = (AgentWorkbenchService) workbenchProxy.getProxy();
        var reportProxy = new ProxyFactory(new AgentReportService(sessions.getMapper(AgentReportMapper.class), json));
        reportProxy.addAdvice(interceptor);
        var monitorRuns = sessions.getMapper(AgentMonitorRunMapper.class);
        workbench.setReports((AgentReportService) reportProxy.getProxy());
        workbench.setMonitorRuns(monitorRuns);
        var conversationProxy = new ProxyFactory(new AgentConversationService(mapper, access, workbench,
                (AgentReportService) reportProxy.getProxy(), monitorRuns, json, clock));
        conversationProxy.addAdvice(interceptor);
        conversations = (AgentConversationService) conversationProxy.getProxy();
        dispatcher = new AgentScheduleDispatcher(mapper, conversations, json, new TransactionTemplate(manager), clock);
    }

    @AfterEach
    void close() throws Exception {
        keepAlive.close();
    }

    @Test
    void dueScheduleOpensANewConversationWithInstructionAndBaselineThenAdvances() {
        var agent = enabledAgent("owner");
        schedule(agent, "0 */5 * * * *", "RUN_ONCE", "汇总昨日账务差异", "owner");
        // 时间走到到期点：本次计划 18:00（UTC），上次实际执行 17:55
        dueAt(agent.id(), "2026-11-03 18:00:00", "2026-11-03 17:55:00");
        dispatcher.dispatchDue();
        var items = conversations.list(agent.id(), null, 1, 20, "owner").items();
        assertEquals(1, items.size());
        assertEquals("SCHEDULE", items.getFirst().source());
        assertEquals("定时执行 2026-11-04 02:00", items.getFirst().title());
        var detail = conversations.detail(agent.id(), items.getFirst().id(), null, 20, "owner");
        assertEquals("SCHEDULE", detail.source());
        assertEquals("owner", detail.createdBy(), "定时轮次以员工归属人为发起人");
        // 消息倒序：员工消息在前，平台写入的使用者消息在后
        assertEquals("ASSISTANT", detail.messages().items().get(0).role());
        assertEquals("USER", detail.messages().items().get(1).role());
        String content = detail.messages().items().get(1).content();
        assertTrue(content.startsWith("汇总昨日账务差异\n\n本次为定时执行，计划时间 2026-11-04 02:00（Asia/Shanghai）。"), content);
        assertTrue(content.contains("上次定时执行时间：2026-11-04 01:55"), content);
        assertFalse(content.contains("首次执行"), content);
        var run = mapper.findRun(detail.messages().items().get(0).runId());
        assertEquals("QUEUED", run.status());
        assertEquals("owner", run.requestedBy());
        assertEquals(items.getFirst().id(), run.conversationId());
        assertEquals("system:" + detail.messages().items().get(1).id(), run.triggerKey());
        assertEquals(content, json.readValue(run.specificationJson(), AgentRunSpec.class).objective());
        // 先推进下次执行时间再发起：同一到期点不会重复发起；员工配置版本不受定时影响
        var after = mapper.findAgent(agent.id());
        assertEquals(LocalDateTime.parse("2026-11-03T18:05:00"), after.nextRunAt());
        assertEquals(NOW, after.lastScheduledAt());
        assertEquals(2, after.scheduleVersion());
        assertEquals(agent.version(), after.version());
        dispatcher.dispatchDue();
        assertEquals(1, conversations.list(agent.id(), null, 1, 20, "owner").total());
        assertEquals(1, mapper.countRunsByAgent(agent.id()));
    }

    @Test
    void firstScheduledRunTellsTheEmployeeThereIsNoBaseline() {
        var agent = enabledAgent("owner");
        schedule(agent, "0 */5 * * * *", "RUN_ONCE", "巡检账务", "owner");
        dueAt(agent.id(), "2026-11-03 18:00:00", null);
        dispatcher.dispatchDue();
        String content = firstUserMessage(agent);
        assertTrue(content.startsWith("巡检账务\n\n本次为定时执行，计划时间 2026-11-04 02:00（Asia/Shanghai）。"), content);
        assertTrue(content.contains("首次执行"), content);
        assertFalse(content.contains("上次定时执行时间"), content);
        assertEquals(NOW, mapper.findAgent(agent.id()).lastScheduledAt());
    }

    @Test
    void missedTriggersRunOnceOrAreSkippedByPolicy() {
        var runner = enabledAgent("owner");
        var skipper = enabledAgent("owner");
        schedule(runner, "0 */5 * * * *", "RUN_ONCE", "补跑", "owner");
        schedule(skipper, "0 */5 * * * *", "SKIP", "跳过", "owner");
        // 服务停机期间错过了 17:40、17:45、17:50、17:55、18:00 共五个触发点
        dueAt(runner.id(), "2026-11-03 17:40:00", "2026-11-03 17:35:00");
        dueAt(skipper.id(), "2026-11-03 17:40:00", "2026-11-03 17:35:00");
        dispatcher.dispatchDue();
        // RUN_ONCE：只补一轮，基线仍是上次实际执行的时间，停机期间的数据不会被跳过
        assertEquals(1, conversations.list(runner.id(), null, 1, 20, "owner").total());
        String content = firstUserMessage(runner);
        assertTrue(content.startsWith("补跑\n\n本次为定时执行，计划时间 2026-11-04 01:40（Asia/Shanghai）。"), content);
        assertTrue(content.contains("上次定时执行时间：2026-11-04 01:35"), content);
        assertEquals(0, auditCount("MISFIRE_SKIPPED", runner.id()));
        // SKIP：整个跳过，不发起轮次，只留审计
        assertEquals(0, conversations.list(skipper.id(), null, 1, 20, "owner").total());
        assertEquals(0, mapper.countRunsByAgent(skipper.id()));
        assertEquals(1, auditCount("MISFIRE_SKIPPED", skipper.id()));
        for (var agent : List.of(runner, skipper)) {
            var after = mapper.findAgent(agent.id());
            assertEquals(LocalDateTime.parse("2026-11-03T18:05:00"), after.nextRunAt());
            assertEquals(NOW, after.lastScheduledAt());
        }
    }

    @Test
    void scheduleWithoutInstructionOnlyAdvancesTheNextRun() {
        var agent = enabledAgent("owner");
        schedule(agent, "0 */5 * * * *", "RUN_ONCE", "   ", "owner");
        dueAt(agent.id(), "2026-11-03 18:00:00", null);
        dispatcher.dispatchDue();
        assertEquals(0, conversations.list(agent.id(), null, 1, 20, "owner").total());
        assertEquals(0, mapper.countRunsByAgent(agent.id()));
        assertEquals(1, auditCount("SCHEDULE_NO_INSTRUCTION", agent.id()));
        assertEquals(LocalDateTime.parse("2026-11-03T18:05:00"), mapper.findAgent(agent.id()).nextRunAt());
    }

    @Test
    void failedTurnStartIsAuditedAndDoesNotCountAsAnExecution() {
        var agent = enabledAgent("owner");
        var other = enabledAgent("other");
        schedule(agent, "0 */5 * * * *", "RUN_ONCE", "巡检", "owner");
        schedule(other, "0 * * * * *", "RUN_ONCE", "巡检", "other");
        dueAt(agent.id(), "2026-11-03 18:00:00", "2026-11-03 17:55:00");
        dueAt(other.id(), "2026-11-03 18:00:00", null);
        // 归属人被收回对话权限：到点的轮次无法入队
        grants.put(1L, List.of("agent:view", "agent:manage"));
        dispatcher.dispatchDue();
        // 会话随发起一起回滚，不留空会话；下次执行时间已推进，不在同一到期点反复重试
        assertEquals(0, mapper.countRunsByAgent(agent.id()));
        assertEquals(0, mapper.countConversationsByAgent(agent.id()), "会话随发起一起回滚，不留空会话");
        var audits = jdbc.queryForList("SELECT payload_json FROM pm_agent_audit WHERE object_type='AGENT' AND action='SCHEDULE_TURN_FAILED' AND object_id=?",
                String.class, agent.id());
        assertEquals(1, audits.size());
        assertTrue(audits.getFirst().contains("agent:task:operate"), audits.getFirst());
        assertTrue(audits.getFirst().contains("2026-11-03T18:00"), audits.getFirst());
        var after = mapper.findAgent(agent.id());
        assertEquals(LocalDateTime.parse("2026-11-03T18:05:00"), after.nextRunAt());
        assertEquals(LocalDateTime.parse("2026-11-03T17:55:00"), after.lastScheduledAt(), "没有真正执行的到期点不算“上次执行”");
        // 一个员工发起失败不影响其余到期的员工
        assertEquals(1, mapper.countRunsByAgent(other.id()));
        assertEquals(LocalDateTime.parse("2026-11-03T18:01:00"), mapper.findAgent(other.id()).nextRunAt());
    }

    @Test
    void pausedOrDisabledSchedulesAreNotDispatched() {
        var paused = enabledAgent("owner");
        var disabled = enabledAgent("owner");
        schedule(paused, "0 */5 * * * *", "RUN_ONCE", "巡检", "owner");
        schedule(disabled, "0 */5 * * * *", "RUN_ONCE", "巡检", "owner");
        workbench.setScheduleEnabled(paused.id(), new AgentScheduleUpdateRequest(workbench.schedule(paused.id(), "owner").version(), false), "owner");
        workbench.setEnabled(disabled.id(), disabled.version(), false, "owner");
        dueAt(paused.id(), "2026-11-03 17:40:00", null);
        dueAt(disabled.id(), "2026-11-03 17:40:00", null);
        dispatcher.dispatchDue();
        assertEquals(0, mapper.countRunsByAgent(paused.id()));
        assertEquals(0, mapper.countRunsByAgent(disabled.id()));
        assertEquals(0, conversations.list(paused.id(), null, 1, 20, "owner").total());
        assertEquals(0, conversations.list(disabled.id(), null, 1, 20, "owner").total());
    }

    // ---- REQ-8537152e：定时轮次附应检清单与对账事实，并记成巡检任务 ----

    @Test
    void theScheduledTurnCarriesTheChecklistAndReconcileFactsAndRecordsTheTask() {
        var agent = enabledAgent("owner");
        schedule(agent, "0 */5 * * * *", "RUN_ONCE", "巡检", "owner");
        dueAt(agent.id(), "2026-11-03 18:00:00", "2026-11-03 17:55:00");
        PatrolTaskService patrolTasks = mock(PatrolTaskService.class);
        PatrolReconcileService patrolReconcile = mock(PatrolReconcileService.class);
        when(patrolTasks.checklistText(anyString())).thenReturn("\n\n应检清单：业务线 BL000012 在 TEST 必须检查下面这些项\n1. A 检查 A\n");
        when(patrolReconcile.reconcileText(agent.id())).thenReturn("\n\n【巡检对账】平台按最近 24 小时算好的事实。\n- 业务线 BL000012/TEST：缺项 0 次\n");
        dispatcher.wirePatrol(patrolTasks, patrolReconcile);

        dispatcher.dispatchDue();

        String content = firstUserMessage(agent);
        assertTrue(content.startsWith("巡检\n\n本次为定时执行，计划时间 2026-11-04 02:00（Asia/Shanghai）。"), content);
        int instructionEnd = content.indexOf("不改变本次结论。");
        int checklistAt = content.indexOf("应检清单：业务线 BL000012");
        int reconcileAt = content.indexOf("【巡检对账】");
        assertTrue(instructionEnd > 0 && checklistAt > instructionEnd && reconcileAt > checklistAt, "指令在前，然后是应检清单与对账事实");
        assertTrue(content.endsWith("缺项 0 次\n"));
        var item = conversations.list(agent.id(), null, 1, 20, "owner").items().getFirst();
        String runId = conversations.detail(agent.id(), item.id(), null, 20, "owner").messages().items().get(0).runId();
        // 按员工授权范围里的每个业务线与环境各记一条，带上本次的轮次标识；nextRunAt 是本次计划时间、lastScheduledAt 是上次基线
        var recorded = ArgumentCaptor.forClass(AgentDefinitionEntity.class);
        verify(patrolTasks).recordScheduled(recorded.capture(), eq(runId));
        assertEquals(LocalDateTime.parse("2026-11-03T18:00:00"), recorded.getValue().nextRunAt());
        assertEquals(LocalDateTime.parse("2026-11-03T17:55:00"), recorded.getValue().lastScheduledAt());
    }

    @Test
    void aFailingPatrolStepNeverBreaksTheScheduledTurn() {
        var agent = enabledAgent("owner");
        schedule(agent, "0 */5 * * * *", "RUN_ONCE", "巡检", "owner");
        dueAt(agent.id(), "2026-11-03 18:00:00", null);
        PatrolTaskService patrolTasks = mock(PatrolTaskService.class);
        PatrolReconcileService patrolReconcile = mock(PatrolReconcileService.class);
        when(patrolTasks.checklistText(anyString())).thenThrow(new IllegalStateException("任务表不可用"));
        when(patrolReconcile.reconcileText(anyString())).thenThrow(new IllegalStateException("组织关系不可用"));
        doThrow(new IllegalStateException("写不进去")).when(patrolTasks).recordScheduled(any(), anyString());
        dispatcher.wirePatrol(patrolTasks, patrolReconcile);

        dispatcher.dispatchDue();

        assertEquals(1, conversations.list(agent.id(), null, 1, 20, "owner").total(), "轮次照常发起");
        assertFalse(firstUserMessage(agent).contains("应检清单"), "读不到清单就不附");
        assertEquals(0, auditCount("SCHEDULE_TURN_FAILED", agent.id()), "巡检记录失败不算定时执行失败");
        assertEquals(NOW, mapper.findAgent(agent.id()).lastScheduledAt(), "这次执行照常算数");
    }

    @Test
    void thePatrolTextGivesWayWhenTheInstructionItselfIsLong() {
        var agent = enabledAgent("owner");
        schedule(agent, "0 */5 * * * *", "RUN_ONCE", "巡检", "owner");
        jdbc.update("UPDATE pm_agent_definition SET schedule_instruction=? WHERE id=?", "巡".repeat(10900), agent.id());
        dueAt(agent.id(), "2026-11-03 18:00:00", null);
        PatrolTaskService patrolTasks = mock(PatrolTaskService.class);
        PatrolReconcileService patrolReconcile = mock(PatrolReconcileService.class);
        when(patrolTasks.checklistText(anyString())).thenReturn("清".repeat(2400));
        when(patrolReconcile.reconcileText(agent.id())).thenReturn("账".repeat(2000));
        dispatcher.wirePatrol(patrolTasks, patrolReconcile);

        dispatcher.dispatchDue();

        String content = firstUserMessage(agent);
        assertTrue(content.length() <= 12000, "不超过使用者消息上限，轮次不会因此发不出去");
        assertTrue(content.contains("清清清"), "清单尽量保留");
        assertFalse(content.contains("账账账"), "放不下的对账事实让位");
    }

    @Test
    void withoutThePatrolServicesTheScheduledTurnIsUnchanged() {
        var agent = enabledAgent("owner");
        schedule(agent, "0 */5 * * * *", "RUN_ONCE", "巡检", "owner");
        dueAt(agent.id(), "2026-11-03 18:00:00", "2026-11-03 17:55:00");

        dispatcher.dispatchDue();

        assertTrue(firstUserMessage(agent).endsWith("不改变本次结论。"));
    }

    private AgentDefinitionResponse enabledAgent(String user) {
        var agent = workbench.create(new AgentSaveRequest(null, new AgentConfiguration("巡检助手", "按职责巡检并输出报告", 1L, "first-model",
                List.of(new AgentScope("BL000012", "TEST")), 20, 60, 1), null), user);
        return workbench.setEnabled(agent.id(), agent.version(), true, user);
    }

    private void schedule(AgentDefinitionResponse agent, String cron, String misfirePolicy, String instruction, String owner) {
        workbench.updateSchedule(agent.id(), new AgentScheduleRequest(0L, "CRON", cron, "Asia/Shanghai", misfirePolicy, true), instruction, owner, "owner");
    }

    /** 把定时拨到指定状态：下次执行时间与上次执行时间（UTC）。 */
    private void dueAt(String agentId, String nextRunAt, String lastScheduledAt) {
        jdbc.update("UPDATE pm_agent_definition SET next_run_at=?,last_scheduled_at=? WHERE id=?", nextRunAt, lastScheduledAt, agentId);
    }

    private String firstUserMessage(AgentDefinitionResponse agent) {
        var item = conversations.list(agent.id(), null, 1, 20, "owner").items().getFirst();
        return conversations.detail(agent.id(), item.id(), null, 20, "owner").messages().items().get(1).content();
    }

    private int auditCount(String action, String agentId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_audit WHERE object_type='AGENT' AND action=? AND object_id=?", Integer.class, action, agentId);
    }
}
