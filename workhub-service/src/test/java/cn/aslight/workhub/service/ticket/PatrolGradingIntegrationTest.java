package cn.aslight.workhub.service.ticket;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.agent.AgentReportMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.agent.AgentRunSpec;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.ops.NotifyPolicyEntity;
import cn.aslight.workhub.model.ticket.IterationTicketFilter;
import cn.aslight.workhub.service.agent.AgentReportService;
import cn.aslight.workhub.service.agent.AgentRunNotifier;
import cn.aslight.workhub.service.agent.PatrolReportAction;
import cn.aslight.workhub.service.ops.*;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.Mockito.*;

/** E01、E02、E04、E10。真实事务、行锁、事件唯一约束、工单与静默表，通道使用本地替身。 */
class PatrolGradingIntegrationTest extends PatrolClosedLoopTestBase {
    private static final AgentScope PROD = new AgentScope("BL000012", "PROD");
    private static final AgentScope TEST = new AgentScope("BL000012", "TEST");
    private final ObjectMapper json = new ObjectMapper();
    private final AgentReportService reports = mock(AgentReportService.class);
    private final PatrolNoticeSender sender = mock(PatrolNoticeSender.class);
    private AgentMapper agents;
    private IterationTicketService tickets;
    private AgentRunNotifier notifier;
    private TransactionTemplate tx;

    @BeforeEach
    void prepare() throws Exception {
        jdbc.execute("""
                CREATE TABLE pm_agent_run(id VARCHAR(36) PRIMARY KEY, agent_id VARCHAR(36), trigger_key VARCHAR(128),
                    requested_by VARCHAR(100), configuration_json TEXT, specification_json TEXT, provider_binding_json TEXT,
                    status VARCHAR(32), step_count INT, elapsed_millis BIGINT, cancel_requested BIT, owner_token VARCHAR(64),
                    lease_until DATETIME(6), external_handle TEXT, result_text TEXT, error_message TEXT, version BIGINT,
                    created_at DATETIME(6), updated_at DATETIME(6), conversation_id VARCHAR(36), message_id VARCHAR(36), tool_token VARCHAR(64),
                    ai_credential_json TEXT)
                """);
        jdbc.execute("""
                CREATE TABLE pm_agent_event(id VARCHAR(36) PRIMARY KEY, run_id VARCHAR(36), event_key VARCHAR(128),
                    ordinal BIGINT NOT NULL, kind VARCHAR(32), payload_json LONGTEXT, actor VARCHAR(100), created_at DATETIME(6),
                    UNIQUE(run_id, event_key), UNIQUE(run_id, ordinal))
                """);
        jdbc.execute("""
                CREATE TABLE pm_agent_audit(id VARCHAR(36) PRIMARY KEY, object_type VARCHAR(50), object_id VARCHAR(64),
                    action VARCHAR(50), actor VARCHAR(100), payload_json TEXT, created_at DATETIME(6))
                """);
        jdbc.execute("""
                CREATE TABLE pm_business_line(id BIGINT PRIMARY KEY, business_line_code VARCHAR(32) UNIQUE, business_line_name VARCHAR(80),
                    gitlab_group_name VARCHAR(80), description TEXT, supported_environments VARCHAR(100), enabled BIT,
                    created_at DATETIME(6), updated_at DATETIME(6))
                """);
        jdbc.update("""
                INSERT INTO pm_business_line(id, business_line_code, business_line_name, supported_environments, enabled)
                VALUES(1, 'BL000012', '演练业务', 'TEST,PROD', 1)
                """);
        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(AgentMapper.class);
        configuration.addMapper(BusinessLineMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(jdbc.getDataSource());
        factory.setConfiguration(configuration);
        var sessions = new SqlSessionTemplate(factory.getObject());
        agents = mock(AgentMapper.class, delegatesTo(sessions.getMapper(AgentMapper.class)));
        var now = LocalDateTime.now(clock);
        doReturn(new AgentDefinitionEntity("patrol", "演练巡检", "{}", true, "owner", 0, now, now, "MANUAL", null,
                "Asia/Shanghai", "RUN_ONCE", false, null, null, null, 0)).when(agents).findAgent("patrol");
        doReturn(new AgentConversationEntity("c", "patrol", "巡检", null, null, 0, "owner", 0, now, now,
                AgentConversationEntity.SCHEDULE, null)).when(agents).findConversation("c");
        var users = mock(UserMapper.class);
        var policies = mock(NotifyPolicyService.class);
        var roster = mock(OncallRosterService.class);
        when(policies.resolve(anyString(), anyString(), anyString())).thenAnswer(call -> {
            var policy = new NotifyPolicyEntity();
            policy.setChannels("INBOX,WECOM");
            policy.setSuppressHours(24);
            policy.setRespondMinutes(switch (call.getArgument(2, String.class)) {
                case "P0" -> 10;
                case "P1" -> 30;
                default -> 60;
            });
            return policy;
        });
        when(sender.send(anyString(), anyString(), anyList(), anyList(), anyString(), anyString(), anyString()))
                .thenReturn(new PatrolNoticeSender.Outcome(1, "SENT"));
        tickets = new IterationTicketService(ticketMapper, ticketLogMapper, sessions.getMapper(BusinessLineMapper.class),
                null, users, agents, mock(AgentReportMapper.class), reports, null, null, null, null, null, json, clock);
        var sla = new TicketSlaService(ticketMapper, ticketLogMapper, policies, roster, sender, switches(true, true), manager, clock);
        ReflectionTestUtils.setField(tickets, "slaService", sla);
        notifier = new AgentRunNotifier(agents, reports, json, ticketMapper, null);
        ReflectionTestUtils.setField(notifier, "patrolRouting",
                new PatrolAlertRouting(switches(true, true), policies, roster, stateMapper, sender, users,
                        ticketMapper, new cn.aslight.workhub.service.ops.grading.PatrolGradingSettings(
                                cn.aslight.workhub.service.ops.grading.PatrolGradingSettings.Mode.OFF, ""), manager));
        tx = new TransactionTemplate(manager);
    }

    @Test
    void concurrentReplayUpgradesOneTicketAndSendsOnlyOneUpgradeInsideSilence() throws Exception {
        var first = LocalDateTime.now(clock).minusMinutes(18);
        prepareReport("low", "P2", first, PROD);
        assertEquals(1, ingest("low").created());
        notifier.notifyCompletion("low");
        var ticket = ticketMapper.findActivePatrol("BL000012", "PROD", "disk");
        assertEquals(first.plusMinutes(60), ticket.getRespondDueAt());
        prepareReport("high", "P0", LocalDateTime.now(clock), PROD);
        var ingested = race(() -> ingest("high"));
        assertEquals(1, ingested.stream().mapToInt(IterationTicketService.IngestResult::merged).sum());
        race(() -> { notifier.notifyCompletion("high"); return true; });
        notifier.notifyCompletion("high");
        assertEquals(0, ingest("high").merged());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM pm_iteration_ticket", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM pm_iteration_ticket_log WHERE action_type='SEVERITY_UP'", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_event WHERE run_id='high' AND kind='REPORT_NOTIFICATION_CLAIMED'", Integer.class));
        var upgraded = ticketMapper.findById(ticket.getId());
        assertEquals("P2", upgraded.getInitialSeverity());
        assertEquals("P0", upgraded.getSeverity());
        assertEquals("P0", upgraded.getPeakSeverity());
        assertEquals(2, upgraded.getOccurrenceCount());
        assertEquals(first, upgraded.getFirstSeenAt());
        assertEquals(first.plusMinutes(10), upgraded.getRespondDueAt());
        assertEquals("P0", stateMapper.find("BL000012", "PROD", "disk").getSeverity());
        verify(sender, times(1)).send(contains("P0"), anyString(), anyList(), anyList(), eq("BL000012"), eq("PROD"),
                eq("PATROL_ALERT:BL000012:PROD:disk:high"));

        clock.advance(60);
        prepareReport("lower", "P2", LocalDateTime.now(clock), PROD);
        assertEquals(1, ingest("lower").merged());
        notifier.notifyCompletion("lower");
        var current = ticketMapper.findById(ticket.getId());
        assertEquals("P0", current.getSeverity());
        assertEquals("P0", current.getPeakSeverity());
        assertEquals(3, current.getOccurrenceCount());
        assertEquals(first.plusMinutes(10), current.getRespondDueAt());
        verify(sender, times(1)).send(anyString(), anyString(), anyList(), anyList(), anyString(), anyString(), anyString());
        var scope = new IterationTicketFilter("BL000012", "PROD", null, "P0", "AGENT_PATROL", null, null, null, false, true, false);
        assertEquals(ticket.getId(), tickets.list(null, scope, null, 1, 10).items().getFirst().id());
        assertEquals(1, new TicketDashboardService(ticketMapper, clock, ZoneOffset.UTC)
                .overview("BL000012", "PROD", "AGENT_PATROL", false).respondOverdueTotal());
    }

    @Test
    void twoFirstReportsWithTheSameSignatureCannotCreateTwoActiveTickets() throws Exception {
        prepareReport("a", "P2", LocalDateTime.now(clock), PROD);
        prepareReport("b", "P0", LocalDateTime.now(clock), PROD);
        var results = race(() -> ingest("a"), () -> ingest("b"));
        assertEquals(1, results.stream().mapToInt(IterationTicketService.IngestResult::created).sum());
        assertEquals(1, results.stream().mapToInt(IterationTicketService.IngestResult::merged).sum());
        var ticket = ticketMapper.findActivePatrol("BL000012", "PROD", "disk");
        assertEquals("P0", ticket.getSeverity());
        assertEquals(2, ticket.getOccurrenceCount());
    }

    @Test
    void uniqueScopeAndEvidenceTimeControlIdentityAndDeadline() {
        var first = LocalDateTime.now(clock).minusMinutes(18);
        prepareReport("production", "P1", first, PROD);
        prepareReport("test", "P2", first, TEST);
        prepareReport("ambiguous", "P0", first, TEST, PROD);
        assertEquals(1, ingest("production").created());
        assertEquals(1, ingest("test").created());
        assertEquals(0, ingest("ambiguous").merged());
        notifier.notifyCompletion("ambiguous");
        assertNull(agents.findEventByKey("ambiguous", PatrolReportAction.EVENT_KEY));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_audit WHERE action='PATROL_SCOPE_UNVERIFIED'", Integer.class));
        verifyNoInteractions(sender);
        var prod = ticketMapper.findActivePatrol("BL000012", "PROD", "disk");
        var test = ticketMapper.findActivePatrol("BL000012", "TEST", "disk");
        assertNotEquals(prod.getId(), test.getId());
        assertEquals("P1", prod.getSeverity());
        assertEquals("P2", test.getSeverity());
        assertEquals("REPORT", prod.getFirstSeenSource());
        assertEquals(first.plusMinutes(30), prod.getRespondDueAt());
        assertEquals(first.plusMinutes(18), prod.getCreatedAt());
    }

    @Test
    void rolledBackIngestCannotAuthorizeAnAlert() {
        prepareReport("retry", "P0", LocalDateTime.now(clock), PROD);
        tx.executeWithoutResult(status -> {
            assertEquals(1, tickets.ingestReport("retry").created());
            status.setRollbackOnly();
        });
        notifier.notifyCompletion("retry");
        verifyNoInteractions(sender);
        assertNull(ticketMapper.findActivePatrol("BL000012", "PROD", "disk"));
        assertEquals(1, ingest("retry").created());
        notifier.notifyCompletion("retry");
        verify(sender).send(anyString(), anyString(), anyList(), anyList(), anyString(), anyString(), anyString());
    }

    private void prepareReport(String id, String severity, LocalDateTime observed, AgentScope... scopes) {
        var now = LocalDateTime.now(clock);
        var spec = new AgentRunSpec("演练巡检", List.of(scopes));
        agents.insertRun(new AgentRunEntity(id, "patrol", id, "operator", "{}", json.writeValueAsString(spec), "{}",
                "COMPLETED", 0, 0, false, null, null, null, null, null, 0, now, now, "c", "message", null));
        var report = json.createObjectNode().put("reportType", "INSPECTION");
        report.putArray("findings").addObject().put("key", "f1").put("domain", "SYSTEM_ALERT").put("severity", severity)
                .put("title", "写入空间不足").put("trigger", "剩余空间下降").put("signature", "disk")
                .put("verificationStatus", "VERIFIED").put("disposition", "OPEN");
        report.putArray("evidence").addObject().put("targetType", "FINDING").put("targetKey", "f1")
                .put("source", "ELK").put("result", "写入量增大").put("observedAt", observed.atOffset(ZoneOffset.UTC).toString());
        when(reports.findings(id)).thenReturn(report);
    }

    private IterationTicketService.IngestResult ingest(String runId) {
        return tx.execute(status -> tickets.ingestReport(runId));
    }

    private static <V> List<V> race(Callable<V> operation) throws Exception {
        return race(operation, operation);
    }

    private static <V> List<V> race(Callable<V> left, Callable<V> right) throws Exception {
        var start = new CyclicBarrier(2);
        try (var threads = Executors.newFixedThreadPool(2)) {
            var first = threads.submit(() -> { start.await(5, TimeUnit.SECONDS); return left.call(); });
            var second = threads.submit(() -> { start.await(5, TimeUnit.SECONDS); return right.call(); });
            return List.of(first.get(15, TimeUnit.SECONDS), second.get(15, TimeUnit.SECONDS));
        }
    }
}
