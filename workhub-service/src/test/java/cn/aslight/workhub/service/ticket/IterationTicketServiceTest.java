package cn.aslight.workhub.service.ticket;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.agent.AgentReportMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.dao.project.ProjectInvolvedSystemMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketLogMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketMapper;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentReportRows;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.agent.AgentRunSpec;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.model.project.ProjectInvolvedSystemEntity;
import cn.aslight.workhub.model.ticket.IterationTicketAiTriggerRequest;
import cn.aslight.workhub.model.ticket.IterationTicketCreateRequest;
import cn.aslight.workhub.model.ticket.IterationTicketEntity;
import cn.aslight.workhub.model.ticket.IterationTicketTransitionRequest;
import cn.aslight.workhub.model.ticket.IterationTicketUpdateRequest;
import cn.aslight.workhub.service.agent.AgentConversationService;
import cn.aslight.workhub.service.agent.AgentDeliveryVerificationService;
import cn.aslight.workhub.service.agent.AgentJenkinsClient;
import cn.aslight.workhub.service.agent.AgentJenkinsPolicy;
import cn.aslight.workhub.service.agent.AgentWorkbenchService;
import cn.aslight.workhub.service.ai.AiGatewayClient;
import cn.aslight.workhub.service.agent.AgentReportService;
import cn.aslight.workhub.service.intake.RepositoryBlameService;
import cn.aslight.workhub.service.intake.ZentaoClient;
import cn.aslight.workhub.service.notification.NotificationService;
import cn.aslight.workhub.service.system.DeveloperAccountMatcher;
import cn.aslight.workhub.service.system.SysConfigService;
import cn.aslight.workhub.model.agent.AgentEventEntity;
import cn.aslight.workhub.model.system.UserIdentity;
import org.apache.ibatis.session.Configuration;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 迭代工单核心服务测试（REQ-2c66af44）：
 * 覆盖手工建单、会话按需建单去重、默认纯手工四阶段闭环、四阶段按需开启自动化、回退/打回/关闭重开、乐观锁与 AI 开发交付回写；
 * v2.2 覆盖巡检报告自动建单（门槛、去重、防重建、责任人复核与账号匹配）与按开发人员筛选。
 */
class IterationTicketServiceTest {
    private final ObjectMapper json = new ObjectMapper();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-14T02:00:00Z"), ZoneOffset.UTC);
    private Connection keepAlive;
    private JdbcTemplate jdbc;
    private IterationTicketMapper ticketMapper;
    private IterationTicketLogMapper logMapper;
    private ProjectInvolvedSystemMapper involvedSystemMapper;
    private IterationTicketAutomationService automationMock;
    private NotificationService notifications;
    private AgentMapper agentMapper;
    private AgentReportMapper reports;
    private AgentReportService reportService;
    private RepositoryBlameService blame;
    private DeveloperAccountMatcher accountMatcher;
    private BusinessLineMapper lines;
    private IterationTicketService service;

    @BeforeEach
    void setUp() throws Exception {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=5000");
        keepAlive = ds.getConnection();
        jdbc = new JdbcTemplate(ds);
        jdbc.execute("""
                CREATE TABLE pm_iteration_ticket (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  ticket_no VARCHAR(32) NOT NULL UNIQUE,
                  title VARCHAR(300) NOT NULL,
                  severity VARCHAR(16) NOT NULL,
                  status VARCHAR(32) NOT NULL,
                  business_line_code VARCHAR(32) NOT NULL,
                  environment_code VARCHAR(64) NOT NULL,
                  system_name VARCHAR(128),
                  source_type VARCHAR(32) NOT NULL,
                  source_agent_id VARCHAR(36),
                  source_agent_name VARCHAR(128),
                  source_conversation_id VARCHAR(36),
                  source_run_id VARCHAR(36),
                  source_report_id VARCHAR(36),
                  signature VARCHAR(200),
                  problem_summary CLOB,
                  evidence_summary CLOB,
                  root_cause CLOB,
                  fix_suggestion CLOB,
                  occurrence_count INT NOT NULL DEFAULT 1,
                  last_seen_at TIMESTAMP,
                  introducer_json CLOB,
                  dev_owner VARCHAR(64),
                  test_owner VARCHAR(64),
                  acceptance_owner VARCHAR(64),
                  release_owner VARCHAR(64),
                  auto_dev_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                  repo_name VARCHAR(200),
                  branch_name VARCHAR(200),
                  commit_sha VARCHAR(64),
                  mr_url VARCHAR(500),
                  dev_summary CLOB,
                  dev_agent_id VARCHAR(36),
                  dev_conversation_id VARCHAR(36),
                  dev_ai_status VARCHAR(32),
                  dev_completed_at TIMESTAMP,
                  test_env_code VARCHAR(64),
                  auto_test_review_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                  ai_review_status VARCHAR(32),
                  ai_review_summary CLOB,
                  ai_review_findings_json CLOB,
                  auto_zentao_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                  zentao_test_task_no VARCHAR(64),
                  zentao_test_task_url VARCHAR(500),
                  auto_jenkins_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                  jenkins_job_name VARCHAR(200),
                  jenkins_build_url VARCHAR(500),
                  jenkins_build_status VARCHAR(32),
                  test_result VARCHAR(16),
                  test_summary CLOB,
                  tested_at TIMESTAMP,
                  auto_acceptance_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                  acceptance_agent_id VARCHAR(36),
                  acceptance_conversation_id VARCHAR(36),
                  acceptance_result VARCHAR(16),
                  acceptance_summary CLOB,
                  accepted_at TIMESTAMP,
                  auto_release_check_enabled BOOLEAN NOT NULL DEFAULT FALSE,
                  release_version VARCHAR(128),
                  release_summary CLOB,
                  released_at TIMESTAMP,
                  release_check_agent_id VARCHAR(36),
                  release_check_conversation_id VARCHAR(36),
                  closed_reason VARCHAR(500),
                  acknowledged_at TIMESTAMP,
                  acknowledged_by VARCHAR(64),
                  respond_due_at TIMESTAMP,
                  resolve_due_at TIMESTAMP,
                  escalation_level INT NOT NULL DEFAULT 0,
                  last_escalated_at TIMESTAMP,
                  first_seen_at TIMESTAMP, first_seen_source VARCHAR(16),
                  initial_severity VARCHAR(16), peak_severity VARCHAR(16), assessment_id BIGINT,
                  closed_at TIMESTAMP,
                  created_by VARCHAR(64) NOT NULL,
                  version BIGINT NOT NULL DEFAULT 0,
                  created_at TIMESTAMP NOT NULL,
                  updated_at TIMESTAMP NOT NULL
                )
                """);
        // REQ-e28a2785：迁移 V20261225_010300 给工单表加的四个可空列（需求、轮次、用例、禅道缺陷号）
        jdbc.execute("ALTER TABLE pm_iteration_ticket ADD COLUMN intake_id BIGINT");
        jdbc.execute("ALTER TABLE pm_iteration_ticket ADD COLUMN test_round_id BIGINT");
        jdbc.execute("ALTER TABLE pm_iteration_ticket ADD COLUMN test_case_id BIGINT");
        jdbc.execute("ALTER TABLE pm_iteration_ticket ADD COLUMN zentao_bug_id VARCHAR(64)");
        jdbc.execute("""
                CREATE TABLE pm_iteration_ticket_log (
                  id BIGINT AUTO_INCREMENT PRIMARY KEY,
                  ticket_id BIGINT NOT NULL,
                  action_type VARCHAR(32) NOT NULL,
                  severity_snapshot VARCHAR(16),
                  status_snapshot VARCHAR(32),
                  from_status VARCHAR(32),
                  to_status VARCHAR(32),
                  operator_user_name VARCHAR(64) NOT NULL,
                  note CLOB,
                  created_at TIMESTAMP NOT NULL
                )
                """);
        var cfg = new Configuration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(IterationTicketMapper.class);
        cfg.addMapper(IterationTicketLogMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(ds);
        factory.setConfiguration(cfg);
        var sessions = new SqlSessionTemplate(factory.getObject());
        ticketMapper = sessions.getMapper(IterationTicketMapper.class);
        logMapper = sessions.getMapper(IterationTicketLogMapper.class);

        var lines = mock(BusinessLineMapper.class);
        this.lines = lines;
        var bl = new BusinessLineEntity();
        bl.setBusinessLineCode("BL000000");
        bl.setBusinessLineName("工作台");
        bl.setSupportedEnvironments("PROD,TEST");
        bl.setEnabled(true);
        var bl2 = new BusinessLineEntity();
        bl2.setBusinessLineCode("BL000001");
        bl2.setBusinessLineName("保费分期");
        bl2.setSupportedEnvironments("PROD,TEST");
        bl2.setEnabled(true);
        when(lines.findByCode("BL000000")).thenReturn(bl);
        when(lines.findByCode("BL000001")).thenReturn(bl2);
        when(lines.findAll(null)).thenReturn(List.of(bl, bl2));

        involvedSystemMapper = mock(ProjectInvolvedSystemMapper.class);
        var sys1 = systemEntity("BUSINESS_LINE", "BL000000", "工作台", "workhub-server");
        var sys2 = systemEntity("BUSINESS_LINE", "BL000001", "保费分期", "scf-order");
        var sysMid = systemEntity("MIDDLE_PLATFORM", "", "", "xxt-pay");
        when(involvedSystemMapper.findAll(null, null, true, null)).thenReturn(List.of(sys1, sys2, sysMid));
        when(involvedSystemMapper.findSelectableByBusinessLineCode("BL000000")).thenReturn(List.of(sys1, sysMid));
        when(involvedSystemMapper.findSelectableByBusinessLineCode("BL000001")).thenReturn(List.of(sys2, sysMid));

        automationMock = mock(IterationTicketAutomationService.class);
        notifications = mock(NotificationService.class);
        agentMapper = mock(AgentMapper.class);
        reports = mock(AgentReportMapper.class);
        reportService = mock(AgentReportService.class);
        blame = mock(RepositoryBlameService.class);
        accountMatcher = mock(DeveloperAccountMatcher.class);
        service = newService(clock);
    }

    private IterationTicketService newService(Clock withClock) {
        return new IterationTicketService(
                ticketMapper, logMapper, lines, involvedSystemMapper, mock(UserMapper.class), agentMapper,
                reports, reportService, blame, accountMatcher, mock(AgentJenkinsPolicy.class),
                automationMock, notifications, json, withClock);
    }

    @AfterEach
    void tearDown() throws Exception {
        keepAlive.close();
    }

    @Test
    void newP3WritesNeedALiveScopeButExistingP3RemainsReadableOnRollback() {
        var request = new IterationTicketCreateRequest("改进归档监控", "P3", "BL000000", "PROD", "补充指标",
                null, null, null, "dev1", null, null, null, null, null, null);
        assertFalse(service.dashboardOptions().queueDefault());
        assertThrows(IllegalArgumentException.class, () -> service.createManual(request, "admin"));
        var grading = mock(cn.aslight.workhub.service.ops.grading.PatrolReportIntake.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "grading", grading);
        when(grading.live("BL000000", "PROD")).thenReturn(true);
        when(grading.managed("BL000000", "PROD")).thenReturn(true);
        assertTrue(service.dashboardOptions().queueDefault());
        assertEquals(List.of("PROD"), service.dashboardOptions().businessLines().getFirst().p3Environments());
        var created = service.createManual(request, "admin");
        assertEquals("P3", created.severity());
        when(grading.live("BL000000", "PROD")).thenReturn(false);
        assertThrows(IllegalArgumentException.class, () -> service.createManual(request, "admin"));
        assertEquals("P3", service.detail(created.id()).severity());
    }

    @Test
    void testDefectsCarryTheTestSourceAndLinkBackToTheRoundCase() {
        // REQ-e28a2785：测试轮次一键提的缺陷来源是 TEST_BUG，并记下是哪个需求、哪一轮、哪条用例提的
        var created = service.createTestDefect(new IterationTicketCreateRequest("[测试缺陷] 登录失败", "P0", "BL000000", "TEST",
                "冒烟测试失败", null, null, null, "dev1", "qa1", null, null, null, null, "workhub-server"),
                303L, 5L, 77L, "qa1");

        assertEquals("TEST_BUG", created.sourceType());
        var row = jdbc.queryForMap("SELECT intake_id, test_round_id, test_case_id, test_owner, zentao_bug_id FROM pm_iteration_ticket WHERE id = ?", created.id());
        assertEquals(303L, ((Number) row.get("INTAKE_ID")).longValue());
        assertEquals(5L, ((Number) row.get("TEST_ROUND_ID")).longValue());
        assertEquals(77L, ((Number) row.get("TEST_CASE_ID")).longValue());
        assertEquals("qa1", row.get("TEST_OWNER"));
        assertNull(row.get("ZENTAO_BUG_ID"), "还没推禅道时缺陷号为空");
    }

    @Test
    void manualLifecycleRunsPurelyManuallyWithoutExternalAutomation() {
        var created = service.createManual(new IterationTicketCreateRequest(
                "ELK 采集任务滞留 RUNNING", "P1", "BL000000", "PROD",
                "sys_job_execution_log 出现 3 条长期 RUNNING", "id=1537768", "异常未兜底写终态", "finally 写终态",
                "dev1", "qa1", "pm1", "ops1", "workhub-server", "fix/elk-running", "workhub-server"), "admin");
        assertEquals("TK-20261214-001", created.ticketNo());
        assertEquals("PENDING_DEV", created.status());
        assertEquals("MANUAL", created.sourceType());
        assertFalse(created.autoDevEnabled());

        // 1. 开始开发（默认手工）
        var developing = service.transition(created.id(), tx(created.version(), "START_DEV"), "dev1");
        assertEquals("DEVELOPING", developing.status());
        assertFalse(developing.autoDevEnabled());

        // 2. 提交测试（默认纯手工，不触发 AI审核/禅道/Jenkins）
        var testing = service.transition(created.id(), new IterationTicketTransitionRequest(
                developing.version(), "SUBMIT_TEST", null, "已完成自测",
                null, "qa1", null, null,
                false, null, "workhub-server", "fix/elk-running", null, "http://mr/1", "补充 finally 兜底",
                "TEST", false, false, false, null, false, null, null,
                false, null, null, false, null, null, null, null), "dev1");
        assertEquals("TESTING", testing.status());
        assertEquals("TEST", testing.testEnvCode());
        verifyNoInteractions(automationMock);

        // 3. 测试通过 → 待验收（默认手工）
        var accept = service.transition(created.id(), new IterationTicketTransitionRequest(
                testing.version(), "TEST_PASS", null, "测试环境回归通过",
                null, null, "pm1", null,
                null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, "回归 3 轮无滞留",
                false, null, null, null, null, null, null, null), "qa1");
        assertEquals("PENDING_ACCEPTANCE", accept.status());
        assertEquals("PASS", accept.testResult());

        // 4. 验收通过 → 待上线
        var release = service.transition(created.id(), new IterationTicketTransitionRequest(
                accept.version(), "ACCEPT_PASS", null, "业务确认可上线",
                null, null, null, "ops1",
                null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null,
                null, null, "验收通过", null, null, null, null, null), "pm1");
        assertEquals("PENDING_RELEASE", release.status());

        // 5. 确认上线 → 已上线（默认手工）
        var done = service.transition(created.id(), new IterationTicketTransitionRequest(
                release.version(), "RELEASE_DONE", null, "已发布",
                null, null, null, null,
                null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null,
                null, null, null, false, null, "v2026.12.14", "生产发布平稳", null), "ops1");
        assertEquals("RELEASED", done.status());
        assertEquals("v2026.12.14", done.releaseVersion());
        assertNotNull(done.releasedAt());
        assertEquals(6, done.logs().size());
        verifyNoInteractions(automationMock);
        verify(notifications, atLeast(3)).createSystemNotification(anyString(), eq("ITERATION_TICKET"), anyString(), anyString(), eq("BL000000"), eq("PROD"), anyString());
    }

    @Test
    void enteringPendingReleaseOrReleasedRaisesARecheckAndClosingRaisesABackflowProposal() {
        // REQ-8537152e：流转提交之后才触发，触发出错也不影响这次流转
        var recheck = mock(TicketRecheckService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "ticketRecheck", recheck);
        var created = service.createManual(new IterationTicketCreateRequest(
                "ELK 采集任务滞留 RUNNING", "P1", "BL000000", "PROD",
                "sys_job_execution_log 出现 3 条长期 RUNNING", "id=1537768", "异常未兜底写终态", "finally 写终态",
                "dev1", "qa1", "pm1", "ops1", "workhub-server", "fix/elk-running", "workhub-server"), "admin");
        var developing = service.transition(created.id(), tx(created.version(), "START_DEV"), "dev1");
        var testing = service.transition(created.id(), tx(developing.version(), "SUBMIT_TEST"), "dev1");
        var accept = service.transition(created.id(), tx(testing.version(), "TEST_PASS"), "qa1");
        verifyNoInteractions(recheck);

        var release = service.transition(accept.id(), tx(accept.version(), "ACCEPT_PASS"), "pm1");
        assertEquals(IterationTicketStateRules.PENDING_RELEASE, release.status());

        org.mockito.Mockito.doThrow(new IllegalStateException("任务表不可用")).when(recheck).onTransitioned(any(), anyString());
        var done = service.transition(release.id(), tx(release.version(), "RELEASE_DONE"), "ops1");
        assertEquals(IterationTicketStateRules.RELEASED, done.status(), "复查触发出错不影响流转");

        var order = inOrder(recheck);
        order.verify(recheck).onTransitioned(created.id(), "PENDING_RELEASE");
        order.verify(recheck).onTransitioned(created.id(), "RELEASED");
        verify(recheck, times(2)).onTransitioned(any(), anyString());

        // 人关闭工单：起草应检项的提议
        var closedTicket = service.createManual(new IterationTicketCreateRequest(
                "另一张工单", "P2", "BL000000", "PROD", "现象", "证据", "根因", "建议",
                "dev1", "qa1", "pm1", "ops1", "workhub-server", "fix/other", "workhub-server"), "admin");
        service.transition(closedTicket.id(), txWithNote(closedTicket.version(), "CLOSE", "确认不是问题"), "pm1");
        verify(recheck).onTransitioned(closedTicket.id(), "CLOSED");
    }

    @Test
    void insideATransactionTheRecheckHookIsHandedToTheTaskExecutorAfterCommit() {
        // 提交回调里原事务的资源还没释放：就地起复查的话，刚建的轮次要等连接归还才可见，执行线程读不到它
        var recheck = mock(TicketRecheckService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "ticketRecheck", recheck);
        List<Runnable> submitted = new java.util.ArrayList<>();
        org.springframework.test.util.ReflectionTestUtils.setField(service, "afterCommitExecutor",
                (java.util.concurrent.Executor) submitted::add);
        var created = service.createManual(new IterationTicketCreateRequest(
                "ELK 采集任务滞留 RUNNING", "P1", "BL000000", "PROD",
                "sys_job_execution_log 出现 3 条长期 RUNNING", "id=1537768", "异常未兜底写终态", "finally 写终态",
                "dev1", "qa1", "pm1", "ops1", "workhub-server", "fix/elk-running", "workhub-server"), "admin");
        var developing = service.transition(created.id(), tx(created.version(), "START_DEV"), "dev1");
        var testing = service.transition(developing.id(), tx(developing.version(), "SUBMIT_TEST"), "dev1");
        var accept = service.transition(testing.id(), tx(testing.version(), "TEST_PASS"), "qa1");

        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        try {
            service.transition(accept.id(), tx(accept.version(), "ACCEPT_PASS"), "pm1");
            verifyNoInteractions(recheck);
            for (var hook : org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations()) {
                hook.afterCommit();
            }
            verifyNoInteractions(recheck);
            assertEquals(1, submitted.size(), "提交回调只把动作交给后台线程，不在原事务的连接上就地执行");
            submitted.getFirst().run();
            verify(recheck).onTransitioned(created.id(), "PENDING_RELEASE");
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test
    void optionalAutomationCanBeEnabledIndependentlyAtEveryStage() {
        var created = service.createManual(new IterationTicketCreateRequest(
                "MCP 审批缺参报错", "P0", "BL000000", "PROD", "缺 businessLine", "日志片段", "参数预检漏掉", "补预检",
                "dev1", "qa1", "pm1", "ops1", "workhub-server", "fix/mcp-param", "workhub-server"), "admin");

        when(automationMock.startAiDevelopment(any(), eq("agent-dev"), any(), eq("admin")))
                .thenReturn(new IterationTicketAutomationService.LaunchOutcome("agent-dev", "conv-dev-1", "fix/mcp-param"));
        var developing = service.transition(created.id(), new IterationTicketTransitionRequest(
                created.version(), "START_DEV", null, "请加单测",
                "dev1", null, null, null,
                true, "agent-dev", null, null, null, null, null,
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null), "admin");
        assertTrue(developing.autoDevEnabled());
        assertEquals("conv-dev-1", developing.devConversationId());
        assertEquals("RUNNING", developing.devAiStatus());

        // 提测开启三项自动：AI审核 + 禅道 + Jenkins
        when(automationMock.runSubmitTestAiReview(any()))
                .thenReturn(new IterationTicketAutomationService.ReviewOutcome("PASSED", "代码改动最小且单测完备", "[]"));
        when(automationMock.createZentaoTestTask(any(), eq("qa1"), any()))
                .thenReturn(new ZentaoClient.ZentaoTestTask("ZT-999", "http://zentao/testtask-999"));
        when(automationMock.triggerJenkinsTestBuild(any(), eq("jk-1"), eq("TEST")))
                .thenReturn(new IterationTicketAutomationService.JenkinsOutcome("workhub-test", "http://jenkins/queue/1", "QUEUED"));

        var testing = service.transition(created.id(), new IterationTicketTransitionRequest(
                developing.version(), "SUBMIT_TEST", null, null,
                null, "qa1", null, null,
                null, null, null, "fix/mcp-param", "0123456789abcdef0123456789abcdef01234567", null, "已修",
                "TEST", true, false, true, null, true, "jk-1", null,
                null, null, null, null, null, null, null, null), "dev1");
        assertEquals("TESTING", testing.status());
        assertEquals("PASSED", testing.aiReviewStatus());
        assertEquals("ZT-999", testing.zentaoTestTaskNo());
        assertEquals("workhub-test", testing.jenkinsJobName());

        // 待验收开启 AI 验收核查
        when(automationMock.startAiAcceptanceCheck(any(), eq("agent-qa"), any(), eq("qa1")))
                .thenReturn(new IterationTicketAutomationService.LaunchOutcome("agent-qa", "conv-acc-1", "fix/mcp-param"));
        var accept = service.transition(created.id(), new IterationTicketTransitionRequest(
                testing.version(), "TEST_PASS", null, null,
                null, null, "pm1", null,
                null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, "通过",
                true, "agent-qa", null, null, null, null, null, null), "qa1");
        assertTrue(accept.autoAcceptanceEnabled());
        assertEquals("conv-acc-1", accept.acceptanceConversationId());

        var release = service.transition(created.id(), tx(accept.version(), "ACCEPT_PASS"), "pm1");

        // 上线开启上线后 AI 生产复查
        when(automationMock.startPostReleaseCheck(any(), eq("agent-ops"), any(), eq("ops1")))
                .thenReturn(new IterationTicketAutomationService.LaunchOutcome("agent-ops", "conv-ver-1", "fix/mcp-param"));
        var done = service.transition(created.id(), new IterationTicketTransitionRequest(
                release.version(), "RELEASE_DONE", null, null,
                null, null, null, null,
                null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null,
                null, null, null, true, "agent-ops", "v1.2.3", "上线完成", null), "ops1");
        assertTrue(done.autoReleaseCheckEnabled());
        assertEquals("conv-ver-1", done.releaseCheckConversationId());
    }

    @Test
    void rejectRollbackCloseReopenAndOptimisticLockAreEnforced() {
        var t = service.createManual(new IterationTicketCreateRequest(
                "页面偶发白屏", "P2", "BL000000", "PROD", "描述", null, null, null,
                "dev1", "qa1", null, null, null, null, null), "admin");
        var dev = service.transition(t.id(), tx(t.version(), "START_DEV"), "dev1");
        // 乐观锁冲突
        assertThrows(IllegalStateException.class, () -> service.update(t.id(), new IterationTicketUpdateRequest(
                t.version(), "旧版本覆盖", null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, null, null, null, null, null, null), "admin"));

        // 回退上一阶段必填原因且不触发自动化
        assertThrows(IllegalArgumentException.class, () -> service.transition(t.id(), tx(dev.version(), "ROLLBACK_STAGE"), "admin"));
        var rolled = service.transition(t.id(), txWithNote(dev.version(), "ROLLBACK_STAGE", "先补需求细节"), "admin");
        assertEquals("PENDING_DEV", rolled.status());
        verifyNoInteractions(automationMock);

        // 关闭与重开
        var closed = service.transition(t.id(), txWithNote(rolled.version(), "CLOSE", "重复问题取消"), "admin");
        assertEquals("CLOSED", closed.status());
        assertEquals("重复问题取消", closed.closedReason());
        var reopened = service.transition(t.id(), tx(closed.version(), "REOPEN"), "admin");
        assertEquals("PENDING_DEV", reopened.status());
        assertNull(reopened.closedReason());

        // 手动补触发 AI 开发可直接把待开发推进到开发中
        when(automationMock.startAiDevelopment(any(), eq("agent-1"), any(), eq("admin")))
                .thenReturn(new IterationTicketAutomationService.LaunchOutcome("agent-1", "conv-ai-1", "fix/tk-1"));
        var triggered = service.triggerAiStage(t.id(), new IterationTicketAiTriggerRequest(
                reopened.version(), "DEV", "agent-1", "fix/tk-1", "重点看 KeepAlive"), "admin");
        assertEquals("DEVELOPING", triggered.status());
        assertEquals("conv-ai-1", triggered.devConversationId());
    }

    @Test
    void settleDevTurnAdvancesDevelopingTicketToDevelopmentCompletedWhenVerified() {
        var agentMapper = mock(AgentMapper.class);
        var deliveries = mock(AgentDeliveryVerificationService.class);
        var realAutomation = new IterationTicketAutomationService(
                ticketMapper, logMapper, agentMapper, mock(AgentWorkbenchService.class),
                mock(AgentConversationService.class), deliveries, mock(BusinessLineMapper.class),
                mock(SysConfigService.class), mock(ZentaoClient.class), mock(AgentJenkinsPolicy.class),
                mock(AgentJenkinsClient.class), mock(AiGatewayClient.class), notifications, json, clock);

        var t = service.createManual(new IterationTicketCreateRequest(
                "自动回写验证", "P1", "BL000000", "PROD", "现象", null, null, null,
                "dev1", null, null, null, null, null, null), "admin");
        var dev = service.transition(t.id(), tx(t.version(), "START_DEV"), "dev1");

        var now = LocalDateTime.now(clock);
        var specJson = json.writeValueAsString(new AgentRunSpec("开发", List.of(new AgentScope("BL000000", "PROD"))));
        when(agentMapper.findRun("run-dev-1")).thenReturn(new AgentRunEntity(
                "run-dev-1", "agent-1", "k", "admin", "{}", specJson, "{}",
                "COMPLETED", 1, 100, false, null, null, null, null, null, 0, now, now, "conv-dev-1", "msg-1", null));
        when(agentMapper.findConversation("conv-dev-1")).thenReturn(new AgentConversationEntity(
                "conv-dev-1", "agent-1", "开发", null, null, 0, "admin", 0, now, now,
                AgentConversationEntity.TICKET_DEV, String.valueOf(dev.id())));
        when(agentMapper.nextEventOrdinal("run-dev-1")).thenReturn(1L);
        var decl = json.createObjectNode();
        decl.put("status", "VERIFIED");
        decl.put("branch", "fix/tk-auto");
        decl.put("declaredCommit", "abcdef0123456789abcdef0123456789abcdef01");
        decl.put("mrUrl", "http://gitlab/mr/88");
        when(deliveries.finalDeclarations("run-dev-1")).thenReturn(Map.of("workhub-server", decl));

        realAutomation.settleDevTurn("run-dev-1");

        var after = service.detail(dev.id());
        assertEquals("DEVELOPMENT_COMPLETED", after.status());
        assertEquals("COMPLETED", after.devAiStatus());
        assertEquals("fix/tk-auto", after.branchName());
        assertEquals("http://gitlab/mr/88", after.mrUrl());
        assertNotNull(after.devCompletedAt());
    }

    @Test
    void listPaginatesAndFiltersBySeverityBusinessLineAndSystemAndOptionsExposesSystems() {
        var t1 = service.createManual(new IterationTicketCreateRequest(
                "工作台后端超时", "P0", "BL000000", "PROD", null, null, null, null,
                null, null, null, null, "workhub-server", null, "workhub-server"), "admin");
        var t2 = service.createManual(new IterationTicketCreateRequest(
                "保费订单限额异常", "P1", "BL000001", "PROD", null, null, null, null,
                null, null, null, null, "scf-order", null, "scf-order"), "admin");
        var t3 = service.createManual(new IterationTicketCreateRequest(
                "支付中台回调延迟", "P1", "BL000001", "PROD", null, null, null, null,
                null, null, null, null, "xxt-pay", null, "xxt-pay"), "admin");
        service.transition(t3.id(), tx(t3.version(), "START_DEV"), "dev1");

        // 默认分页 + 排序（P0 优先）
        var page1 = service.list(null, null, null, null, null, null, null, null, null, false, 1, 2);
        assertEquals(3L, page1.total());
        assertEquals(1, page1.page());
        assertEquals(2, page1.pageSize());
        assertEquals(2, page1.items().size());
        assertEquals(t1.id(), page1.items().getFirst().id());
        var page2 = service.list(null, null, null, null, null, null, null, null, null, false, 2, 2);
        assertEquals(1, page2.items().size());

        // 按级别 + 业务线 + 系统组合筛选，且 statusCounts 同步反映筛选结果
        var byBlAndSys = service.list(null, "BL000001", null, "scf-order", "P1", null, null, null, null, false, 1, 20);
        assertEquals(1L, byBlAndSys.total());
        assertEquals(t2.id(), byBlAndSys.items().getFirst().id());
        assertEquals("scf-order", byBlAndSys.items().getFirst().systemName());
        assertEquals(1L, byBlAndSys.statusCounts().get("ALL"));
        assertEquals(1L, byBlAndSys.statusCounts().get("PENDING_DEV"));
        assertEquals(0L, byBlAndSys.statusCounts().get("DEVELOPING"));

        // 仅按中台系统筛选
        var byMidSys = service.list(null, null, null, "xxt-pay", null, null, null, null, null, false, 1, 20);
        assertEquals(1L, byMidSys.total());
        assertEquals(t3.id(), byMidSys.items().getFirst().id());

        // options 返回启用的涉及系统与中台系统
        var opts = service.options();
        assertEquals(3, opts.systems().size());
        assertTrue(opts.systems().stream().anyMatch(s -> "workhub-server".equals(s.systemName()) && "BL000000".equals(s.businessLineCode())));
        assertTrue(opts.systems().stream().anyMatch(s -> "xxt-pay".equals(s.systemName()) && "MIDDLE_PLATFORM".equals(s.systemScope())));

        // 会话建单：未传 systemName 但 repoName 命中该业务线可选系统时自动回填
        var now = LocalDateTime.now(clock);
        var specJson = json.writeValueAsString(new AgentRunSpec("巡检", List.of(new AgentScope("BL000001", "PROD"))));
        var run = new AgentRunEntity("run-chat-1", "agent-1", "k", "admin", "{}", specJson, "{}",
                "RUNNING", 1, 100, false, null, null, null, null, null, 0, now, now, "conv-1", "msg-1", null);
        var autoFilled = service.createFromChatRun(run, null, "保费限额校验", "P1", "现象", null, null, null,
                "BL000001", "PROD", null, "scf-order", null, "sig-auto-sys");
        assertTrue(autoFilled.created());
        assertEquals("scf-order", autoFilled.ticket().systemName());
    }

    // ---------- v2.2 巡检报告自动建单、责任人与按开发人员筛选 ----------

    private static final String SHA = "89abcdef0123456789abcdef0123456789abcdef";
    private static final IterationTicketService.IngestResult NO_INGEST = new IterationTicketService.IngestResult(0, 0, 0, 0);

    @Test
    void ingestCreatesPatrolTicketsForVerifiedUnresolvedMonitoringFindingsAndAssignsMatchedDeveloper() {
        var report = report(
                finding("F1", "P1", "VERIFIED", "OPEN", "SYSTEM_ALERT", "sig-order-limit", """
                        {"repository": "scf-order", "file": "src/main/java/OrderLimit.java", "line": 88,
                         "commit": "%s", "committedAt": "2026-11-01T10:00:00+08:00", "authorName": "CaiRui",
                         "relatedRequirement": "202610190007 订单限额", "basis": "repository_blame 第 88 行"}
                        """.formatted(SHA)),
                finding("F2", "P2", "VERIFIED", "OPEN", "BUSINESS_MONITOR", "sig-bill-diff", null),
                finding("F3", "P0", "INFERRED", "OPEN", "SYSTEM_ALERT", "sig-inferred", null),
                finding("F4", "P1", "VERIFIED", "RESOLVED", "SYSTEM_ALERT", "sig-resolved", null),
                finding("F5", "UNASSESSED", "VERIFIED", "OPEN", "ACCOUNTING", "sig-unassessed", null),
                finding("F6", "P1", "VERIFIED", "OPEN", "SYSTEM_ALERT", "", null));
        when(reportService.findings("run-patrol-1")).thenReturn(report);
        patrolRun("run-patrol-1", "COMPLETED", "BL000001", "conv-patrol-1");
        var now = LocalDateTime.now(clock);
        when(agentMapper.findAgent("agent-patrol")).thenReturn(new AgentDefinitionEntity(
                "agent-patrol", "保费分期监测巡检助手", "{}", true, "admin", 0, now, now));
        when(blame.commitAuthor("BL000001", "scf-order", SHA)).thenReturn(Optional.of(new RepositoryBlameService.CommitAuthor(
                SHA, "cairui", "cairui@xxt.com", "2026-11-28T17:42:10.000+08:00", "限额校验")));
        when(accountMatcher.match("cairui", "cairui@xxt.com", "BL000001"))
                .thenReturn(Optional.of(new UserIdentity("cairui", "蔡锐", null)));

        var result = service.ingestReport("run-patrol-1");

        // 不看员工预警级别：已核实、未解决、带签名的 P0–P2 监测域问题都建单；间接推断 / 已解决 / 未定级 / 无签名的不建
        assertEquals(new IterationTicketService.IngestResult(2, 0, 0, 0), result);
        var patrol = service.list(null, "BL000001", null, null, null, "AGENT_PATROL", null, null, null, false, 1, 20);
        assertEquals(2L, patrol.total());

        var t1 = service.detail(ticketBySignature("sig-order-limit").getId());
        assertEquals("AGENT_PATROL", t1.sourceType());
        assertEquals("PENDING_DEV", t1.status());
        assertEquals("P1", t1.severity());
        assertEquals("问题 F1", t1.title());
        assertEquals("BL000001", t1.businessLineCode());
        assertEquals("PROD", t1.environmentCode());
        assertEquals("scf-order", t1.systemName());
        assertEquals("scf-order", t1.repoName());
        assertEquals("触发 F1", t1.problemSummary());
        assertEquals("3 条 ERROR：F1", t1.evidenceSummary());
        assertEquals("原因 F1", t1.rootCause());
        assertEquals("建议 F1", t1.fixSuggestion());
        assertEquals("agent-patrol", t1.sourceAgentId());
        assertEquals("保费分期监测巡检助手", t1.sourceAgentName());
        assertEquals("conv-patrol-1", t1.sourceConversationId());
        assertEquals("run-patrol-1", t1.sourceRunId());
        assertEquals("admin", t1.createdBy());
        assertEquals(1, t1.occurrenceCount());
        assertEquals(now, t1.lastSeenAt());

        // 责任人：提交经 GitLab 复核后以真实作者与提交时间为准，对上账号则指派研发负责人
        assertEquals("cairui", t1.devOwner());
        var introducer = t1.introducer();
        assertEquals("VERIFIED", introducer.attributionStatus());
        assertEquals(SHA, introducer.commit());
        assertEquals("2026-11-28T17:42:10.000+08:00", introducer.committedAt());
        assertEquals("cairui", introducer.authorName());
        assertEquals("cairui@xxt.com", introducer.authorEmail());
        assertEquals("src/main/java/OrderLimit.java", introducer.file());
        assertEquals(Integer.valueOf(88), introducer.line());
        assertEquals("202610190007 订单限额", introducer.relatedRequirement());
        assertEquals("cairui", introducer.matchedUserName());
        assertEquals("蔡锐", introducer.matchedDisplayName());
        assertTrue(t1.logs().getFirst().note().contains("巡检报告自动建单"), t1.logs().getFirst().note());
        assertTrue(t1.logs().getFirst().note().contains("已指派给 蔡锐"), t1.logs().getFirst().note());

        // 没有线索的问题照常建单，但不指派、不通知
        var t2 = service.detail(ticketBySignature("sig-bill-diff").getId());
        assertNull(t2.devOwner());
        assertNull(t2.introducer());
        assertEquals(1, t2.occurrenceCount());
        verify(notifications, times(1)).createSystemNotification(any(), any(), any(), any(), any(), any(), any());
        verify(notifications).createSystemNotification(eq("cairui"), eq("ITERATION_TICKET"), contains("巡检自动建单并指派给你"),
                anyString(), eq("BL000001"), eq("PROD"), anyString());

        // 同一轮次只摄取一次（事件键）
        var event = ArgumentCaptor.forClass(AgentEventEntity.class);
        verify(agentMapper).insertEvent(event.capture());
        assertEquals(IterationTicketService.INGEST_EVENT_KEY, event.getValue().eventKey());
        assertEquals("REPORT_TICKETS_INGESTED", event.getValue().kind());
    }

    @Test
    void onlyPatrolDetailsReadTheMatchingImpactAndMergeFollowsTheLatestReport() {
        var first = finding("first", "P1", "VERIFIED", "OPEN", "SYSTEM_ALERT", "sig-impact", null);
        var report = report(finding("other", "P1", "VERIFIED", "RESOLVED", "SYSTEM_ALERT", "unrelated", null), first);
        stubPatrolReport("before", "sig-impact", report);
        assertEquals(1, service.ingestReport("before").created());
        var id = ticketBySignature("sig-impact").getId();
        clearInvocations(reportService);
        var page = service.list(null, "BL000001", null, null, null, "AGENT_PATROL", null, null, null, false, 1, 20);
        assertEquals(1, page.items().size());
        assertNull(page.items().getFirst().impactSummary());
        verifyNoInteractions(reportService);
        assertEquals("影响 first", service.detail(id).impactSummary());

        var latest = finding("last", "P1", "VERIFIED", "PARTIAL", "SYSTEM_ALERT", "sig-impact", null);
        ((ObjectNode) latest).put("impact", "  经核实，未影响客户结算。 ");
        stubPatrolReport("after", "sig-impact", report(latest));
        assertEquals(1, service.ingestReport("after").merged());
        assertEquals("经核实，未影响客户结算。", service.detail(id).impactSummary());
        assertEquals("触发 first", ticketMapper.findById(id).getProblemSummary());
        assertEquals("  经核实，未影响客户结算。 ", latest.path("impact").asText());
    }

    @Test
    void missingMismatchedAmbiguousOrUnverifiedReportsCannotSupplyAnImpact() {
        var target = finding("target", "P2", "VERIFIED", "OPEN", "ACCOUNTING", "impact", null);
        var original = report(target);
        stubPatrolReport("origin", "impact", original);
        assertEquals(1, service.ingestReport("origin").created());
        var id = ticketBySignature("impact").getId();
        for (String failure : List.of("type", "scope", "signature", "unverified", "evidence", "duplicate", "empty", "missing")) {
            var value = (ObjectNode) original.deepCopy();
            var finding = (ObjectNode) value.at("/findings/0");
            switch (failure) {
                case "type" -> value.put("reportType", "CODE_REVIEW");
                case "scope" -> value.putObject("scope").putArray("businessLines").add("BL000002");
                case "signature" -> finding.put("signature", "other");
                case "unverified" -> finding.put("verificationStatus", "INFERRED");
                case "evidence" -> value.putArray("evidence");
                case "duplicate" -> value.withArray("findings").add(finding.deepCopy().put("key", "another"));
                case "empty" -> finding.put("impact", " ");
                case "missing" -> value = null;
            }
            when(reportService.findingsForImpact("origin", "report-origin", "impact")).thenReturn(value);
            assertNull(service.detail(id).impactSummary(), failure);
        }
    }

    @Test
    void gradedReportWithTheSameSignatureInTwoScopesUsesOnlyTheTicketsEvidence() {
        var target = finding("this", "P2", "VERIFIED", "OPEN", "ACCOUNTING", "same", null);
        stubPatrolReport("scoped", "same", report(target));
        service.ingestReport("scoped");
        var id = ticketBySignature("same").getId();
        var other = (ObjectNode) finding("other", "P1", "VERIFIED", "OPEN", "ACCOUNTING", "same", null);
        other.putObject("risk").put("businessLineCode", "BL000000").put("environmentCode", "TEST");
        ((ObjectNode) target).putObject("risk").put("businessLineCode", "BL000001").put("environmentCode", "PROD");
        var scoped = (ObjectNode) report(other, target);
        scoped.put("schemaVersion", 3).put("reportId", "report-scoped");
        var scope = scoped.putObject("scope");
        scope.putArray("businessLines").add("BL000000").add("BL000001");
        scope.putArray("environments").add("TEST").add("PROD");
        when(reportService.findingsForImpact("scoped", "report-scoped", "same")).thenReturn(scoped);
        assertEquals("影响 this", service.detail(id).impactSummary());
        ((ObjectNode) scoped.at("/evidence/1")).put("environment", "TEST");
        assertNull(service.detail(id).impactSummary());

        clearInvocations(reportService);
        jdbc.update("UPDATE pm_iteration_ticket SET source_type='AGENT_CHAT' WHERE id=?", id);
        assertNull(service.detail(id).impactSummary());
        jdbc.update("UPDATE pm_iteration_ticket SET source_type='AGENT_PATROL', source_report_id=NULL WHERE id=?", id);
        assertNull(service.detail(id).impactSummary());
        verifyNoInteractions(reportService);
    }

    private void stubPatrolReport(String runId, String signature, JsonNode value) {
        patrolRun(runId, "COMPLETED", "BL000001", "conversation-" + runId);
        String reportId = "report-" + runId;
        ((ObjectNode) value).put("reportId", reportId);
        when(reports.find(runId)).thenReturn(new AgentReportRows.Report(reportId, runId, "agent-patrol", 2, "INSPECTION",
                "巡检", "结论", "ISSUES_FOUND", "{}", "[]", "event", "hash", LocalDateTime.now(clock)));
        when(reportService.findings(runId)).thenReturn(value);
        when(reportService.findingsForImpact(runId, reportId, signature)).thenReturn(value);
    }

    @Test
    void ticketKeepsOnlyDistinctFactsOfItsFindingOnCreationAndMerge() {
        var report = report(finding("F1", "P1", "VERIFIED", "OPEN", "SYSTEM_ALERT", "sig-facts", null),
                finding("F2", "P1", "VERIFIED", "RESOLVED", "SYSTEM_ALERT", "other", null));
        var evidence = (tools.jackson.databind.node.ArrayNode) report.path("evidence");
        var first = (tools.jackson.databind.node.ObjectNode) evidence.get(0);
        first.put("source", "run_readonly_query / db-prod.example.task_log")
                .put("result", " 14 次调度失败。 ");
        evidence.addObject().put("targetType", "CHECK").put("targetKey", "F1")
                .put("source", "检查项").put("result", "不属于该问题");
        evidence.addObject().put("targetType", "REPORT").put("source", "报告").put("result", "整份报告的结论");
        evidence.addObject().put("targetType", "FINDING").put("targetKey", "F1")
                .put("source", " ").put("result", "缺少来源的结果");
        evidence.addObject().put("targetType", "FINDING").put("targetKey", "F1")
                .put("source", "空结果").put("result", " ");
        evidence.addObject().put("targetType", "FINDING").put("targetKey", "F1")
                .put("source", "监测记录").put("result", "14 次调度失败。");
        evidence.addObject().put("targetType", "FINDING").put("targetKey", "F1")
                .put("source", "任务历史").put("result", "任务 94 未执行。");
        when(reportService.findings(anyString())).thenReturn(report);
        patrolRun("run-new", "COMPLETED", "BL000001", "conv-new");
        assertEquals(1, service.ingestReport("run-new").created());
        assertEquals("14 次调度失败。\n任务 94 未执行。", ticketBySignature("sig-facts").getEvidenceSummary());
        assertEquals("run_readonly_query / db-prod.example.task_log", first.path("source").asText());
        assertEquals(" 14 次调度失败。 ", first.path("result").asText());

        first.put("result", "最近一次调度成功。");
        patrolRun("run-merge", "COMPLETED", "BL000001", "conv-merge");
        assertEquals(1, service.ingestReport("run-merge").merged());
        assertEquals("最近一次调度成功。\n14 次调度失败。\n任务 94 未执行。", ticketBySignature("sig-facts").getEvidenceSummary());
    }

    @Test
    void ingestMergesIntoActiveTicketSkipsManuallyClosedAndRecreatesAfterRelease() {
        when(reportService.findings(anyString())).thenReturn(report(
                finding("F1", "P1", "VERIFIED", "OPEN", "SYSTEM_ALERT", "sig-repeat", null),
                finding("F2", "P1", "VERIFIED", "OPEN", "SYSTEM_ALERT", "sig-again", null)));
        patrolRun("run-1", "COMPLETED", "BL000001", "conv-1");
        assertEquals(new IterationTicketService.IngestResult(2, 0, 0, 0), service.ingestReport("run-1"));
        var first = ticketBySignature("sig-repeat");

        // 未完结工单：不新建，只累加发现次数、刷新最近发现时间与来源，不写轨迹、不通知
        patrolRun("run-2", "COMPLETED", "BL000001", "conv-2");
        var later = Clock.offset(clock, Duration.ofHours(1));
        assertEquals(new IterationTicketService.IngestResult(0, 2, 0, 0), newService(later).ingestReport("run-2"));
        var merged = ticketBySignature("sig-repeat");
        assertEquals(first.getId(), merged.getId());
        assertEquals(2, merged.getOccurrenceCount());
        assertEquals(LocalDateTime.now(later), merged.getLastSeenAt());
        assertEquals("run-2", merged.getSourceRunId());
        assertEquals(1, service.detail(first.getId()).logs().size());
        verifyNoInteractions(notifications);

        // 后续轮次从此刻继续，不能把时钟拨回到 run-2 之前。
        service = newService(later);
        // 人工关闭后：同一问题不再自动重建
        var closed = service.transition(first.getId(), txWithNote(ticketBySignature("sig-repeat").getVersion(), "CLOSE", "按业务确认非问题"), "admin");
        assertEquals("CLOSED", closed.status());
        patrolRun("run-3", "COMPLETED", "BL000001", "conv-3");
        // 另一张未完结工单照常累加
        assertEquals(new IterationTicketService.IngestResult(0, 1, 1, 0), service.ingestReport("run-3"));
        assertEquals(2, ticketBySignature("sig-repeat").getOccurrenceCount());

        // 已上线的工单：问题再次出现时新建工单，轨迹注明「上线后再次发现」
        var released = ticketBySignature("sig-again");
        var v = released.getVersion();
        v = service.transition(released.getId(), tx(v, "START_DEV"), "dev1").version();
        v = service.transition(released.getId(), txWithOwners(v, "SUBMIT_TEST", "提测", null, "qa1", null, null), "dev1").version();
        v = service.transition(released.getId(), tx(v, "TEST_PASS"), "qa1").version();
        v = service.transition(released.getId(), tx(v, "ACCEPT_PASS"), "pm1").version();
        assertEquals("RELEASED", service.transition(released.getId(), tx(v, "RELEASE_DONE"), "ops1").status());

        patrolRun("run-4", "COMPLETED", "BL000001", "conv-4");
        assertEquals(new IterationTicketService.IngestResult(1, 0, 1, 0), service.ingestReport("run-4"));
        var recreated = ticketBySignature("sig-again");
        assertNotEquals(released.getId(), recreated.getId());
        assertEquals("PENDING_DEV", recreated.getStatus());
        assertEquals(1, recreated.getOccurrenceCount());
        assertTrue(service.detail(recreated.getId()).logs().getFirst().note().contains("上线后再次发现"));

        patrolRun("run-5", "COMPLETED", "BL000001", "conv-5");
        assertEquals(new IterationTicketService.IngestResult(0, 1, 1, 0), service.ingestReport("run-5"));
        assertEquals(Integer.valueOf(2), jdbc.queryForObject("SELECT COUNT(*) FROM pm_iteration_ticket WHERE signature = 'sig-again'", Integer.class));
        assertEquals(Integer.valueOf(1), jdbc.queryForObject("SELECT COUNT(*) FROM pm_iteration_ticket WHERE signature = 'sig-repeat'", Integer.class));
    }

    @Test
    void ingestIsIdempotentPerRunAndSkipsUnfinishedRunOrDisabledBusinessLine() {
        when(reportService.findings(anyString())).thenReturn(report(
                finding("F1", "P1", "VERIFIED", "OPEN", "SYSTEM_ALERT", "sig-idem", null)));

        // 轮次未完成：不建单
        patrolRun("run-failed", "FAILED", "BL000001", "conv-1");
        assertEquals(NO_INGEST, service.ingestReport("run-failed"));

        // 同一轮次已摄取过：直接返回，不再读报告
        patrolRun("run-done", "COMPLETED", "BL000001", "conv-1");
        when(agentMapper.findEventByKey("run-done", IterationTicketService.INGEST_EVENT_KEY)).thenReturn(new AgentEventEntity(
                "event-1", "run-done", IterationTicketService.INGEST_EVENT_KEY, 1, "REPORT_TICKETS_INGESTED", "{}", "agent-runtime",
                LocalDateTime.now(clock)));
        assertEquals(NO_INGEST, service.ingestReport("run-done"));
        verify(reportService, never()).findings(anyString());

        // 没有正式报告：不建单
        patrolRun("run-no-report", "COMPLETED", "BL000001", "conv-2");
        when(reportService.findings("run-no-report")).thenReturn(null);
        assertEquals(NO_INGEST, service.ingestReport("run-no-report"));

        // 授权范围的首个业务线未启用：整份报告跳过
        var disabled = new BusinessLineEntity();
        disabled.setBusinessLineCode("BL000009");
        disabled.setBusinessLineName("已停用业务线");
        disabled.setEnabled(false);
        when(lines.findByCode("BL000009")).thenReturn(disabled);
        patrolRun("run-disabled", "COMPLETED", "BL000009", "conv-9");
        assertEquals(new IterationTicketService.IngestResult(0, 0, 0, 1), service.ingestReport("run-disabled"));

        assertEquals(0L, service.list(null, null, null, null, null, null, null, null, null, false, 1, 20).total());
        verify(agentMapper, never()).insertEvent(any());
    }

    @Test
    void attributionFallsBackToReportedValuesWhenGitLabOrAccountMatchingFails() {
        when(reportService.findings(anyString())).thenReturn(report(
                finding("F1", "P1", "VERIFIED", "OPEN", "SYSTEM_ALERT", "sig-reported", """
                        {"repository": "scf-order", "commit": "%s", "committedAt": "2026-11-01T10:00:00+08:00",
                         "authorName": "lvliuhao", "basis": "blame 结果"}
                        """.formatted(SHA)),
                finding("F2", "P1", "VERIFIED", "OPEN", "ACCOUNTING", "sig-nomatch", """
                        {"repository": "scf-order", "authorName": "sh", "basis": "blame 结果"}
                        """),
                finding("F3", "P1", "VERIFIED", "OPEN", "BUSINESS_MONITOR", "sig-requirement-only", """
                        {"repository": "scf-order", "relatedRequirement": "202610190007 订单限额", "basis": "需求记录"}
                        """)));
        patrolRun("run-1", "COMPLETED", "BL000001", "conv-1");
        when(blame.commitAuthor("BL000001", "scf-order", SHA)).thenThrow(new IllegalStateException("GitLab 访问失败"));
        when(accountMatcher.match(any(), any(), any())).thenReturn(Optional.empty());

        assertEquals(new IterationTicketService.IngestResult(3, 0, 0, 0), service.ingestReport("run-1"));

        // GitLab 复核失败：保留报告里的作者与提交时间，标「待确认」，建单不受影响
        var t1 = service.detail(ticketBySignature("sig-reported").getId());
        assertNull(t1.devOwner());
        assertEquals("REPORTED", t1.introducer().attributionStatus());
        assertEquals(SHA, t1.introducer().commit());
        assertEquals("2026-11-01T10:00:00+08:00", t1.introducer().committedAt());
        assertEquals("lvliuhao", t1.introducer().authorName());
        assertTrue(t1.logs().getFirst().note().contains("疑似引入人 lvliuhao（未对上账号，待人工指派）"), t1.logs().getFirst().note());

        // 没给提交：不调 GitLab，只有报告里的作者
        var t2 = service.detail(ticketBySignature("sig-nomatch").getId());
        assertEquals("REPORTED", t2.introducer().attributionStatus());
        assertEquals("sh", t2.introducer().authorName());
        assertNull(t2.introducer().commit());
        verify(blame, times(1)).commitAuthor(any(), any(), any());

        // 只有需求、没有作者与提交：记为没有责任人线索
        var t3 = service.detail(ticketBySignature("sig-requirement-only").getId());
        assertEquals("NONE", t3.introducer().attributionStatus());
        assertEquals("202610190007 订单限额", t3.introducer().relatedRequirement());
        assertEquals("数字员工「agent-patrol」巡检报告自动建单", t3.logs().getFirst().note());

        verify(accountMatcher, never()).match(any(), any(), any());
        verify(notifications, never()).createSystemNotification(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void unassignedTicketUsesTheVerifiedCommitForItsExactLineAndKeepsAManualOwner() {
        String hint = """
                {"repository":"scf-order","file":"src/Order.java","line":88,"authorName":"report-user"}
                """;
        var withHint = report(finding("F1", "P1", "VERIFIED", "OPEN", "SYSTEM_ALERT", "sig-line", hint));
        when(reportService.findings("initial")).thenReturn(report(
                finding("F1", "P1", "VERIFIED", "OPEN", "SYSTEM_ALERT", "sig-line", null)));
        when(reportService.findings("follow")).thenReturn(withHint);
        when(reportService.findings("manual")).thenReturn(withHint);
        for (var run : List.of("initial", "follow", "manual")) patrolRun(run, "COMPLETED", "BL000001", "conv-" + run);
        var ranges = json.createObjectNode();
        ranges.putArray("ranges").addObject().put("startLine", 88).put("endLine", 88).put("commit", SHA);
        when(blame.blame("BL000001", "scf-order", "src/Order.java", 88, 88, null)).thenReturn(ranges);
        when(blame.commitAuthor("BL000001", "scf-order", SHA)).thenReturn(Optional.of(
                new RepositoryBlameService.CommitAuthor(SHA, "real-author", "dev@workhub.example", null, null)));
        when(accountMatcher.match("real-author", "dev@workhub.example", "BL000001"))
                .thenReturn(Optional.of(new UserIdentity("dev1", "研发", "dev@workhub.example")));
        assertEquals(1, service.ingestReport("initial").created());
        assertNull(ticketBySignature("sig-line").getDevOwner());
        assertEquals(1, service.ingestReport("follow").merged());
        var assigned = ticketBySignature("sig-line");
        assertEquals("dev1", assigned.getDevOwner());
        assertEquals(SHA, service.detail(assigned.getId()).introducer().commit());
        assigned.setDevOwner("manual-owner");
        ticketMapper.updateWithVersion(assigned);
        assertEquals(1, service.ingestReport("manual").merged());
        assertEquals("manual-owner", ticketBySignature("sig-line").getDevOwner());
        verify(blame, times(1)).commitAuthor(any(), any(), any());
    }

    @Test
    void confirmedClosureStopsTheSignalAndNewerEvidenceStartsASuccessor() {
        var hook = mock(cn.aslight.workhub.service.ops.signal.SignalLifecycleService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "signalLifecycle", hook);
        var issue = finding("F1", "P1", "VERIFIED", "OPEN", "SYSTEM_ALERT", "sig-recur", null);
        when(reportService.findings("first")).thenReturn(report(issue));
        patrolRun("first", "COMPLETED", "BL000001", "conv-first");
        service.ingestReport("first");
        var first = ticketBySignature("sig-recur");
        var request = json.createObjectNode().put("expectedVersion", first.getVersion()).put("action", "CLOSE")
                .put("note", "线上已验证").put("resolveSignal", true);
        service.transition(first.getId(), json.treeToValue(request, IterationTicketTransitionRequest.class), "ops");
        verify(hook).ticketResolved(any(), eq("ops"), contains("线上已验证"), any(), any());
        var later = Clock.offset(clock, Duration.ofMinutes(1));
        var fresh = report(issue);
        ((tools.jackson.databind.node.ObjectNode) fresh.at("/evidence/0")).put("observedAt", later.instant().toString())
                .put("environment", "PROD");
        when(reportService.findings("next")).thenReturn(fresh);
        patrolRun("next", "COMPLETED", "BL000001", "conv-next");
        assertEquals(1, newService(later).ingestReport("next").created());
        assertNotEquals(first.getId(), ticketBySignature("sig-recur").getId());
        assertEquals("CLOSED", ticketMapper.findById(first.getId()).getStatus());
    }

    @Test
    void listFiltersByDeveloperAndUnassigned() {
        when(reportService.findings(anyString())).thenReturn(report(
                finding("F1", "P1", "VERIFIED", "OPEN", "SYSTEM_ALERT", "sig-assigned", """
                        {"repository": "scf-order", "commit": "%s", "authorName": "不可信姓名", "basis": "blame 结果"}
                        """.formatted(SHA)),
                finding("F2", "P1", "VERIFIED", "OPEN", "SYSTEM_ALERT", "sig-unassigned", null)));
        patrolRun("run-1", "COMPLETED", "BL000001", "conv-1");
        when(blame.commitAuthor("BL000001", "scf-order", SHA)).thenReturn(Optional.of(
                new RepositoryBlameService.CommitAuthor(SHA, "cairui", null, null, null)));
        when(accountMatcher.match("cairui", null, "BL000001")).thenReturn(Optional.of(new UserIdentity("cairui", "蔡锐", null)));
        service.ingestReport("run-1");
        service.createManual(new IterationTicketCreateRequest(
                "手工单", "P2", "BL000001", "PROD", "描述", null, null, null,
                "dev1", null, null, null, null, null, null), "admin");

        var byOwner = service.list(null, null, null, null, null, null, null, null, "cairui", false, 1, 20);
        assertEquals(1L, byOwner.total());
        assertEquals("sig-assigned", byOwner.items().getFirst().signature());
        assertEquals(1L, byOwner.statusCounts().get("ALL"));
        assertEquals(1L, byOwner.statusCounts().get("PENDING_DEV"));

        var unassigned = service.list(null, null, null, null, null, null, null, null, null, true, 1, 20);
        assertEquals(1L, unassigned.total());
        assertNull(unassigned.items().getFirst().devOwner());
        assertEquals("sig-unassigned", unassigned.items().getFirst().signature());
        assertEquals(0L, unassigned.statusCounts().get("DEVELOPING"));

        // 两个条件同时给时按研发负责人精确筛选
        assertEquals(1L, service.list(null, null, null, null, null, null, null, null, "dev1", true, 1, 20).total());
        // 与来源、级别等其他条件组合
        assertEquals(1L, service.list(null, null, null, null, "P1", "AGENT_PATROL", null, null, null, true, 1, 20).total());
        assertEquals(0L, service.list(null, null, null, null, "P2", "AGENT_PATROL", null, null, null, true, 1, 20).total());
    }

    @Test
    void patrolUpgradePreservesOwnerAndClockEvenWhenReopened() {
        patrolRun("low", "COMPLETED", "BL000001", "c1");
        when(reportService.findings("low")).thenReturn(report(
                finding("a", "P2", "VERIFIED", "OPEN", "SYSTEM_ALERT", "disk", null)));
        service.ingestReport("low");
        var first = ticketBySignature("disk");
        service.acknowledge(first.getId(), first.getVersion(), "bob");
        patrolRun("high", "COMPLETED", "BL000001", "c2");
        when(reportService.findings("high")).thenReturn(report(
                finding("b", "P0", "VERIFIED", "PARTIAL", "SYSTEM_ALERT", "disk", null)));
        var later = newService(Clock.offset(clock, Duration.ofMinutes(18)));
        assertEquals(1, later.ingestReport("high").merged());
        var upgraded = ticketBySignature("disk");
        assertEquals(first.getId(), upgraded.getId());
        assertEquals("P0", upgraded.getSeverity());
        assertTrue(upgraded.getVersion() > first.getVersion());
        assertThrows(IllegalArgumentException.class, () -> later.update(upgraded.getId(),
                infoUpdate(upgraded.getVersion(), "P2", null, null), "bob"));
        var closed = later.transition(first.getId(), txWithNote(upgraded.getVersion(), "CLOSE", "误关"), "bob");
        var reopened = later.transition(first.getId(), tx(closed.version(), "REOPEN"), "bob");
        assertEquals("bob", reopened.sla().acknowledgedBy());
        assertEquals(LocalDateTime.now(clock), reopened.sla().acknowledgedAt());
    }

    @Test
    void olderReportArrivingLateCannotReplaceTheLatestObservation() {
        patrolRun("new", "COMPLETED", "BL000001", "c1");
        patrolRun("stale", "COMPLETED", "BL000001", "c2");
        when(reportService.findings("new")).thenReturn(report(
                finding("a", "P1", "VERIFIED", "OPEN", "SYSTEM_ALERT", "disk", null)));
        var stale = report(finding("b", "P0", "VERIFIED", "OPEN", "SYSTEM_ALERT", "disk", null));
        ((tools.jackson.databind.node.ObjectNode) stale.path("evidence").get(0))
                .put("observedAt", clock.instant().minusSeconds(60).toString());
        when(reportService.findings("stale")).thenReturn(stale);
        service.ingestReport("new");
        assertEquals(new IterationTicketService.IngestResult(0, 0, 0, 1), service.ingestReport("stale"));
        var ticket = ticketBySignature("disk");
        assertEquals("P1", ticket.getSeverity());
        assertEquals("new", ticket.getSourceRunId());
        assertEquals(1, ticket.getOccurrenceCount());
        assertEquals(LocalDateTime.now(clock), ticket.getLastSeenAt());
    }

    @Test
    void uncertainEvidenceOrDispositionCannotCreateTickets() {
        patrolRun("mixed", "COMPLETED", "BL000001", "c1");
        var report = report(finding("unknown", "P1", "VERIFIED", "UNKNOWN", "SYSTEM_ALERT", "s1", null),
                finding("other", "P2", "VERIFIED", "OPEN", "ACCOUNTING", "s2", null),
                finding("good", "P1", "VERIFIED", "PARTIAL", "ACCOUNTING", "s3", null));
        ((tools.jackson.databind.node.ObjectNode) report.path("evidence").get(1)).put("environment", "TEST");
        when(reportService.findings("mixed")).thenReturn(report);
        assertEquals(1, service.ingestReport("mixed").created());
        assertNotNull(ticketBySignature("s3"));
        assertNull(ticketBySignature("s1"));
        assertNull(ticketBySignature("s2"));
    }

    private void patrolRun(String runId, String status, String businessLineCode, String conversationId) {
        var now = LocalDateTime.now(clock);
        var specJson = json.writeValueAsString(new AgentRunSpec("巡检", List.of(new AgentScope(businessLineCode, "PROD"))));
        when(agentMapper.findConversation(conversationId)).thenReturn(new AgentConversationEntity(conversationId,
                "agent-patrol", "巡检", null, null, 0, "admin", 0, now, now, AgentConversationEntity.SCHEDULE, null));
        when(agentMapper.lockRun(runId)).thenReturn(new AgentRunEntity(runId, "agent-patrol", "trigger", "admin", "{}", specJson, "{}",
                status, 1, 100, false, null, null, null, null, null, 0, now, now, conversationId, runId + "-msg", null));
    }

    private JsonNode report(JsonNode... findings) {
        var report = json.createObjectNode();
        report.put("reportType", "INSPECTION");
        var items = report.putArray("findings");
        var evidence = report.putArray("evidence");
        for (JsonNode finding : findings) {
            items.add(finding);
            String key = finding.path("key").asText();
            evidence.addObject().put("targetType", "FINDING").put("targetKey", key)
                    .put("source", "ELK").put("result", "3 条 ERROR：" + key);
        }
        return report;
    }

    private JsonNode finding(String key, String severity, String verification, String disposition, String domain,
                             String signature, String introducerJson) {
        var node = (tools.jackson.databind.node.ObjectNode) json.readTree("""
                {"key": "%s", "title": "问题 %s", "severity": "%s", "verificationStatus": "%s", "disposition": "%s",
                 "trigger": "触发 %s", "analysis": "原因 %s", "impact": "影响 %s", "recommendation": "建议 %s",
                 "signature": "%s", "domain": "%s"}
                """.formatted(key, key, severity, verification, disposition, key, key, key, key, signature, domain));
        if (introducerJson != null) node.set("introducer", json.readTree(introducerJson));
        return node;
    }

    private IterationTicketEntity ticketBySignature(String signature) {
        return ticketMapper.findLatestBySignature("BL000001", "PROD", signature);
    }

    private static ProjectInvolvedSystemEntity systemEntity(String scope, String blCode, String blName, String name) {
        var entity = new ProjectInvolvedSystemEntity();
        entity.setSystemScope(scope);
        entity.setBusinessLineCode(blCode);
        entity.setBusinessLine(blName);
        entity.setSystemName(name);
        entity.setEnabled(true);
        return entity;
    }

    // ---------- REQ-8537152e 工单闭环 ----------

    @Test
    void slaFieldsStayEmptyWhileTheClosedLoopIsNotWired() {
        var t = service.createManual(new IterationTicketCreateRequest(
                "闭环未启用", "P1", "BL000000", "PROD", "描述", null, null, null,
                "dev1", null, null, null, null, null, null), "admin");

        assertNull(t.sla().respondDueAt());
        assertNull(t.sla().resolveDueAt());
        assertNull(t.sla().acknowledgedAt());
        assertNull(t.sla().acknowledgedBy());
        assertEquals(0, t.sla().escalationLevel());
        assertNull(t.sla().closedAt());
    }

    @Test
    void acknowledgeRecordsWhoAndWhenWithoutChangingTheStage() {
        var t = service.createManual(new IterationTicketCreateRequest(
                "确认工单", "P1", "BL000000", "PROD", "描述", null, null, null,
                "dev1", null, null, null, null, null, null), "admin");

        var acknowledged = service.acknowledge(t.id(), t.version(), "alice");

        assertEquals("PENDING_DEV", acknowledged.status(), "确认不是状态流转");
        assertEquals(LocalDateTime.of(2026, 12, 14, 2, 0), acknowledged.sla().acknowledgedAt());
        assertEquals("alice", acknowledged.sla().acknowledgedBy());
        assertEquals(t.version() + 1, acknowledged.version());
        assertEquals("ACKNOWLEDGE", acknowledged.logs().getFirst().actionType(), "轨迹按时间倒序，最新一条在最前");
        assertEquals("alice", acknowledged.logs().getFirst().operatorUserName());

        // 重复确认：不换确认人、不加版本、不写轨迹
        var again = service.acknowledge(t.id(), acknowledged.version(), "bob");
        assertEquals("alice", again.sla().acknowledgedBy());
        assertEquals(acknowledged.version(), again.version());
        assertEquals(1, again.logs().stream().filter(item -> "ACKNOWLEDGE".equals(item.actionType())).count());

        assertThrows(IllegalStateException.class, () -> service.acknowledge(t.id(), t.version(), "bob"), "版本已变化");
        assertThrows(IllegalArgumentException.class, () -> service.acknowledge(999L, 0, "bob"));
    }

    @Test
    void closingRecordsTheTimeAndReopeningClearsItWithTheAcknowledgement() {
        var t = service.createManual(new IterationTicketCreateRequest(
                "关闭与重开", "P1", "BL000000", "PROD", "描述", null, null, null,
                "dev1", null, null, null, null, null, null), "admin");
        var acknowledged = service.acknowledge(t.id(), t.version(), "alice");

        var closed = service.transition(t.id(), txWithNote(acknowledged.version(), "CLOSE", "重复问题取消"), "admin");

        assertEquals(LocalDateTime.of(2026, 12, 14, 2, 0), closed.sla().closedAt());
        assertEquals("alice", closed.sla().acknowledgedBy(), "关闭不清确认记录");
        // 已关闭的工单再点确认：直接返回，不记录
        var noop = service.acknowledge(t.id(), closed.version(), "bob");
        assertEquals("alice", noop.sla().acknowledgedBy());

        var reopened = service.transition(t.id(), tx(closed.version(), "REOPEN"), "admin");

        assertEquals("PENDING_DEV", reopened.status());
        assertNull(reopened.sla().closedAt(), "重新打开后关闭时间清空");
        assertNull(reopened.sla().acknowledgedAt(), "重新打开后需要重新确认");
        assertNull(reopened.sla().acknowledgedBy());
    }

    @Test
    void dueTimesAreAppliedOnCreateAndReopenAndReopenDropsTheEscalation() {
        var sla = mock(TicketSlaService.class);
        LocalDateTime base = LocalDateTime.of(2026, 12, 14, 2, 0);
        doAnswer(invocation -> {
            IterationTicketEntity entity = invocation.getArgument(0);
            LocalDateTime from = invocation.getArgument(1);
            entity.setRespondDueAt(from.plusMinutes(30));
            entity.setResolveDueAt(from.plusMinutes(240));
            return null;
        }).when(sla).applyDueTimes(any(), any());
        org.springframework.test.util.ReflectionTestUtils.setField(service, "slaService", sla);

        var t = service.createManual(new IterationTicketCreateRequest(
                "按策略计时", "P1", "BL000000", "PROD", "描述", null, null, null,
                "dev1", null, null, null, null, null, null), "admin");

        assertEquals(base.plusMinutes(30), t.sla().respondDueAt(), "建单时写入到期时间");
        assertEquals(base.plusMinutes(240), t.sla().resolveDueAt());
        // 指派研发负责人的提醒：站内信之外按策略补企微
        verify(sla).sendTicketWecom(any(), eq("[迭代工单] " + t.ticketNo() + " 指派研发负责人"),
                eq("您被指派为该迭代工单的研发负责人，请及时跟进。"));
        clearInvocations(sla);

        var dev = service.transition(t.id(), tx(t.version(), "START_DEV"), "admin");
        verify(sla).sendTicketWecom(any(), eq("[迭代工单] " + t.ticketNo() + " 状态更新为「开发中」"),
                eq("admin 执行了 START_DEV，工单当前进入「开发中」。"));

        jdbc.update("UPDATE pm_iteration_ticket SET escalation_level = 2, last_escalated_at = ? WHERE id = ?", base, t.id());
        var closed = service.transition(t.id(), txWithNote(dev.version(), "CLOSE", "先关掉"), "admin");
        var reopened = service.transition(t.id(), tx(closed.version(), "REOPEN"), "admin");

        assertEquals(0, reopened.sla().escalationLevel(), "重新打开后升级记录清零");
        assertNull(reopened.sla().lastEscalatedAt());
        assertEquals(base.plusMinutes(30), reopened.sla().respondDueAt(), "重新打开时按当前时间重算");
        // 建单那一次在上面 clearInvocations 时已清掉，这里数的是重新打开那一次
        verify(sla, times(1)).applyDueTimes(any(), eq(base));
    }

    @Test
    void changingSeverityOrEnvironmentInEditRecalculatesDueTimes() {
        var sla = mock(TicketSlaService.class);
        LocalDateTime base = LocalDateTime.of(2026, 12, 14, 2, 0);
        doAnswer(invocation -> {
            IterationTicketEntity entity = invocation.getArgument(0);
            LocalDateTime from = invocation.getArgument(1);
            entity.setRespondDueAt(from.plusMinutes(15));
            return null;
        }).when(sla).applyDueTimes(any(), any());
        org.springframework.test.util.ReflectionTestUtils.setField(service, "slaService", sla);
        var t = service.createManual(new IterationTicketCreateRequest(
                "改级别", "P2", "BL000000", "PROD", "描述", null, null, null,
                "dev1", null, null, null, null, null, null), "admin");

        // 只改标题：到期时间不动
        var titled = service.update(t.id(), infoUpdate(t.version(), null, null, "只改标题"), "admin");
        assertEquals(base.plusMinutes(15), titled.sla().respondDueAt());
        verify(sla, times(1)).applyDueTimes(any(), any());

        // 改级别或环境：按新级别的策略从修改时刻起重算
        var escalated = service.update(t.id(), infoUpdate(titled.version(), "P0", "TEST", null), "admin");
        assertEquals("P0", escalated.severity());
        assertEquals("TEST", escalated.environmentCode());
        assertEquals(base.plusMinutes(15), escalated.sla().respondDueAt());
        verify(sla, times(2)).applyDueTimes(any(), eq(base));
    }

    @Test
    void slaServiceFailureWhileNotifyingDoesNotBreakTheTransition() {
        var sla = mock(TicketSlaService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "slaService", sla);
        doThrow(new IllegalStateException("企微不可用")).when(sla).sendTicketWecom(any(), any(), any());
        var t = service.createManual(new IterationTicketCreateRequest(
                "企微失败", "P1", "BL000000", "PROD", "描述", null, null, null,
                "dev1", null, null, null, null, null, null), "admin");

        assertDoesNotThrow(() -> service.transition(t.id(), tx(t.version(), "START_DEV"), "admin"));
    }

    /** 编辑信息：只带级别、环境与标题，其余不动。 */
    private static IterationTicketUpdateRequest infoUpdate(long version, String severity, String environmentCode, String title) {
        return new IterationTicketUpdateRequest(
                version, title, severity, environmentCode, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    private static IterationTicketTransitionRequest tx(long version, String action) {
        return txWithNote(version, action, null);
    }

    /** 带各阶段负责人的流转请求（其余可选项为空）。 */
    private static IterationTicketTransitionRequest txWithOwners(long version, String action, String note,
                                                                 String devOwner, String testOwner,
                                                                 String acceptanceOwner, String releaseOwner) {
        return new IterationTicketTransitionRequest(
                version, action, null, note,
                devOwner, testOwner, acceptanceOwner, releaseOwner,
                null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null);
    }

    private static IterationTicketTransitionRequest txWithNote(long version, String action, String note) {
        return new IterationTicketTransitionRequest(
                version, action, null, note,
                null, null, null, null,
                null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null);
    }
}
