package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.ops.grading.PatrolAssessmentMapper;
import cn.aslight.workhub.dao.ops.grading.PatrolAttemptMapper;
import cn.aslight.workhub.dao.ops.grading.PatrolDeliveryMapper;
import cn.aslight.workhub.dao.ops.signal.SignalIncidentMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.model.ops.*;
import cn.aslight.workhub.model.ops.grading.PatrolAssessment;
import cn.aslight.workhub.model.system.SysConfigResponse;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.agent.AgentReportService;
import cn.aslight.workhub.service.agent.AgentAccessService;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.ticket.TicketRecheckService;
import org.springframework.test.util.ReflectionTestUtils;
import cn.aslight.workhub.model.system.UserOptionResponse;
import cn.aslight.workhub.service.collaboration.PatrolEvidence;
import cn.aslight.workhub.service.collaboration.TicketBaselineGuard;
import cn.aslight.workhub.service.intake.ChinaWorkdayCalendar;
import cn.aslight.workhub.service.ops.*;
import cn.aslight.workhub.service.ops.signal.SignalBinding;
import cn.aslight.workhub.service.system.SysConfigService;
import cn.aslight.workhub.service.ticket.PatrolTicketProjection;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeEach;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;

import static org.mockito.Mockito.*;

/** 完全隔离的试行环境，MyBatis、DDL、事务、工单投影和判级均走实际代码。 */
public abstract class PatrolWorkflowFixture extends PatrolClosedLoopTestBase {
    protected static final String LINE = "BL000012";
    protected static final AgentScope PROD = new AgentScope(LINE, "PROD");
    protected static final AgentScope TEST = new AgentScope(LINE, "TEST");
    protected final ObjectMapper json = new ObjectMapper();
    protected final UserMapper users = mock(UserMapper.class);
    protected final AgentMapper agents = mock(AgentMapper.class);
    protected final SignalIncidentMapper incidents = mock(SignalIncidentMapper.class);
    protected final SignalBinding binding = mock(SignalBinding.class);
    protected final PatrolEvidence evidence = mock(PatrolEvidence.class);
    protected final SysConfigService configs = mock(SysConfigService.class);
    protected final TicketBaselineGuard guard = mock(TicketBaselineGuard.class);
    protected BusinessLineMapper lines;
    protected PatrolAssessmentMapper store;
    protected PatrolDeliveryMapper deliveries;
    protected PatrolAttemptMapper attempts;
    protected PatrolJournal journal;
    protected PatrolTicketProjection projection;
    protected PatrolSeverityStandardService standards;
    protected PatrolEvaluation evaluation;
    protected PatrolDecisionService decisions;
    protected PatrolReportIntake intake;
    protected TransactionTemplate tx;
    protected PatrolGradingSettings settings;
    protected NotifyPolicyService policies;
    protected OncallRosterService roster;
    protected SqlSessionTemplate sessions;
    protected final AgentReportService reports = mock(AgentReportService.class);
    protected final cn.aslight.workhub.dao.agent.AgentReportMapper reportRows = mock(cn.aslight.workhub.dao.agent.AgentReportMapper.class);
    protected final cn.aslight.workhub.service.intake.RepositoryBlameService blame = mock(cn.aslight.workhub.service.intake.RepositoryBlameService.class);
    protected final AgentAccessService agentAccess = mock(AgentAccessService.class);
    protected final PermissionContextService permissions = mock(PermissionContextService.class);
    protected final PatrolSecurityAudit audit = mock(PatrolSecurityAudit.class);
    protected final TicketRecheckService legacy = mock(TicketRecheckService.class);
    protected PatrolRechecks rechecks;
    protected PatrolAccess access;
    protected PatrolActionPolicy actionPolicy;
    protected PatrolHandlingService handling;
    protected PatrolProof proof;
    protected final ClosedLoopSwitches gates = new ClosedLoopSwitches(true, true, true, true, "platform-owner", 24);

    @BeforeEach
    protected void prepareWorkflow() throws Exception {
        jdbc.execute("""
                CREATE TABLE pm_business_line(id BIGINT PRIMARY KEY, business_line_code VARCHAR(32) UNIQUE, business_line_name VARCHAR(80),
                    gitlab_group_name VARCHAR(80), description TEXT, supported_environments VARCHAR(100), enabled BIT,
                    created_at DATETIME(6), updated_at DATETIME(6))
                """);
        jdbc.update("""
                INSERT INTO pm_business_line(id, business_line_code, business_line_name, supported_environments, enabled)
                VALUES(1,'BL000012','演练业务','TEST,PROD',1)
                """);
        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(PatrolAssessmentMapper.class);
        configuration.addMapper(PatrolDeliveryMapper.class);
        configuration.addMapper(PatrolAttemptMapper.class);
        configuration.addMapper(BusinessLineMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(jdbc.getDataSource());
        factory.setConfiguration(configuration);
        sessions = new SqlSessionTemplate(factory.getObject());
        store = sessions.getMapper(PatrolAssessmentMapper.class);
        deliveries = sessions.getMapper(PatrolDeliveryMapper.class);
        attempts = sessions.getMapper(PatrolAttemptMapper.class);
        lines = sessions.getMapper(BusinessLineMapper.class);
        tx = new TransactionTemplate(manager);
        when(evidence.permits(anyString(), anyString(), anyString())).thenReturn(true);
        when(users.findActiveUsers()).thenReturn(List.of("primary", "backup", "lead", "dev", "biz", "fund", "data",
                        "platform-owner", "other").stream().map(n -> new UserOptionResponse(n, n, null)).toList());
        when(configs.list("wecom.agent", null)).thenReturn(List.of(
                new SysConfigResponse(1L, "wecom.agent", "webhook", "", "", "", true, null, null, null)));
        policies = new NotifyPolicyService(policyMapper, lines);
        for (String level : List.of("P0", "P1", "P2", "P3")) {
            policies.create(new NotifyPolicyRequest(LINE, "", level, List.of("INBOX", "WECOM"), null, null,
                    24, "FIX", null, "CN-2026"), "admin");
        }
        roster = new OncallRosterService(rosterMapper, lines, users, null);
        for (var role : OncallRole.values()) {
            var user = switch (role) {
                case PRIMARY -> "primary";
                case BACKUP -> "backup";
                case DUTY_LEAD -> "lead";
                case DEV_OWNER -> "dev";
                case BIZ_OWNER -> "biz";
                case FUND_OWNER -> "fund";
                case DATA_OWNER -> "data";
            };
            jdbc.update("""
                    INSERT INTO ops_oncall_roster(business_line_code,environment_code,role,user_name,enabled,created_by,created_at,updated_at)
                    VALUES(?, '', ?, ?, 1, 'admin', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                    """, LINE, role.name(), user);
        }
        standards = installStandards();
        evaluation = new PatrolEvaluation(new PatrolGradingService(standards), new PatrolClockService(new ChinaWorkdayCalendar()),
                policies, roster, users, switches(true, true), configs);
        journal = new PatrolJournal(store, deliveries, json);
        projection = new PatrolTicketProjection(ticketMapper, ticketLogMapper, guard,
                new cn.aslight.workhub.service.ticket.PatrolTicketAttribution(blame,
                        new cn.aslight.workhub.service.system.DeveloperAccountMatcher(users), reportRows, json), stateMapper);
        when(agentAccess.allEnabledScopes()).thenReturn(List.of(PROD, TEST));
        when(permissions.requireActiveUser(anyString())).thenAnswer(call -> {
            var user = new SysUserEntity();
            String name = call.getArgument(0, String.class);
            user.setId((long)name.hashCode());
            user.setUserName(name);
            return user;
        });
        when(permissions.permissionCodes(anyLong())).thenReturn(List.of("demand:ticket:view", "demand:ticket:operate",
                "ops:system-alert:manage", "agent:task:view", "agent:patrol-center:view"));
        access = new PatrolAccess(permissions, agentAccess, agents, rosterMapper, users, gates);
        mode(PatrolGradingSettings.Mode.LIVE);
    }

    protected void mode(PatrolGradingSettings.Mode mode) {
        settings = new PatrolGradingSettings(mode, LINE + "/PROD," + LINE + "/TEST");
        decisions = new PatrolDecisionService(store, journal, evaluation, projection, lines, incidents, settings);
        intake = new PatrolReportIntake(settings, store, decisions, evaluation, lines, binding, agents, evidence, json);
        proof = new PatrolProof(access, agents, reports, incidents, store, evidence, settings, json);
        actionPolicy = new PatrolActionPolicy(settings, gates);
        rechecks = new PatrolRechecks(store, attempts, ticketMapper, legacy, agents, reports, journal, gates,
                settings, manager, json, clock);
        handling = new PatrolHandlingService(store, deliveries, ticketMapper, journal, decisions, evaluation, projection, proof,
                access, audit, actionPolicy, new PatrolApprovals(proof, evaluation), rechecks, json);
        ReflectionTestUtils.setField(handling, "clock", clock);
    }

    protected PatrolQueryService queryService() {
        var service = new PatrolQueryService(access, store, deliveries, attempts, incidents, journal, actionPolicy,
                evaluation, settings, reports, agents, binding, decisions, json);
        ReflectionTestUtils.setField(service, "clock", clock);
        return service;
    }

    protected ObjectNode legacyReport(String id, String severity) {
        var r = json.createObjectNode().put("schemaVersion", 2).put("reportType", "INSPECTION").put("reportId", id);
        r.putArray("findings").addObject().put("key", "f1").put("domain", "SYSTEM_ALERT").put("signature", "disk")
                .put("title", "演练磁盘").put("severity", severity).put("verificationStatus", "VERIFIED").put("disposition", "OPEN");
        r.putArray("evidence").addObject().put("key", "e1").put("targetType", "FINDING").put("targetKey", "f1")
                .put("source", "检查").put("result", "核实").put("observedAt", clock.instant().toString());
        return r;
    }

    protected ObjectNode report(String id, String severity) {
        return graded(id, severity, switch (severity) {
            case "P0" -> "CATASTROPHIC";
            case "P1" -> "SEVERE";
            case "P2" -> "MODERATE";
            default -> null;
        });
    }

    protected ObjectNode graded(String id, String severity, String impact) {
        var r = legacyReport(id, severity).put("schemaVersion", 3);
        var risk = ((ObjectNode) r.at("/findings/0")).putObject("risk");
        risk.put("nature", impact == null ? "IMPROVEMENT" : "FAULT").putArray("evidenceKeys").add("e1");
        if (impact != null) risk.put("actualImpact", impact);
        return r;
    }

    protected boolean accept(ObjectNode report, AgentScope... scopes) {
        return acceptFrom(report, AgentConversationEntity.SCHEDULE, scopes);
    }

    protected boolean acceptFrom(ObjectNode report, String source, AgentScope... scopes) {
        return prepareIntake(report, source, scopes).get();
    }

    /** 桩数据在提交并发任务之前准备，工作线程只竞争数据库事务。 */
    protected java.util.function.Supplier<Boolean> prepareIntake(ObjectNode report, String source, AgentScope... scopes) {
        String id = report.path("reportId").asText();
        LocalDateTime at = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        var run = new AgentRunEntity(id, "agent", "chat", "owner", "{}",
                json.writeValueAsString(new AgentRunSpec("", List.of(scopes))), "{}", "COMPLETED",
                1, 1, false, null, null, null, null, null, 1, at, at, "conversation", null, null);
        doReturn(run).when(agents).findRun(id);
        doReturn(report).when(reports).findings(id);
        var conversation = new AgentConversationEntity("conversation", "agent", "演练", null, null, 0, "owner",
                0, at, at, source, null);
        doReturn(conversation).when(agents).findConversation(run.conversationId());
        return () -> Boolean.TRUE.equals(tx.execute(t -> intake.route(run, conversation, report, List.of(scopes), at, at)));
    }

    protected ObjectNode command(PatrolAssessment a, String action) {
        return json.createObjectNode().put("action", action).put("expectedVersion", a.version)
                .put("requestId", "req-" + a.version + "-" + action);
    }

    protected PatrolAssessment act(PatrolAssessment a, String actor, ObjectNode body) {
        return tx.execute(t -> handling.execute(a.id, PatrolAction.parse(body), actor));
    }

    protected PatrolAssessment acknowledge(PatrolAssessment a, String actor) {
        return act(a, actor, command(a, "ACK").put("nextAction", "核对容量和写入趋势")
                .put("nextUpdateAt", clock.instant().plusSeconds(900).toString()));
    }

    protected PatrolAssessment active() { return journal.read(store.find(store.active(LINE, "PROD", "disk"))); }
    protected int count(String table) { return jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class); }
}
