package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.agent.AgentReportMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketLogMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketMapper;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.ai.AiProviderConfigService;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.notification.NotificationService;
import cn.aslight.workhub.service.ticket.IterationTicketAutomationService;
import cn.aslight.workhub.service.ticket.IterationTicketService;
import jakarta.servlet.http.HttpServletRequest;
import org.apache.ibatis.session.Configuration;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Proxy;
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
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * REQ-5e0a9e11 T-13、REQ-c051a911：对话内工具——按本轮工具令牌定位员工（update_schedule 写员工定时并审计）、
 * create_issue 签名去重（同一员工内）、list_issues 归属；令牌缺失时回落到“全平台唯一进行中的轮次”。
 */
class AgentChatBridgeServiceTest {
    private final cn.aslight.workhub.service.ops.grading.PatrolReportIntake grading =
            mock(cn.aslight.workhub.service.ops.grading.PatrolReportIntake.class);
    private final ObjectMapper json = new ObjectMapper();
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-28T09:00:00Z"), ZoneOffset.UTC);
    private Connection keepAlive;
    private JdbcTemplate jdbc;
    private AgentChatBridgeService service;
    private final Map<Long, List<String>> grants = new ConcurrentHashMap<>();
    private final String scope = "BL000012";

    @BeforeEach
    void setUp() throws Exception {
        var dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=5000");
        keepAlive = dataSource.getConnection();
        jdbc = new JdbcTemplate(dataSource);
        createPermissionTables();
        ScriptUtils.executeSqlScript(keepAlive, new FileSystemResource("../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261104_014200__add_agent_workbench.sql"));
        ScriptUtils.executeSqlScript(keepAlive, new FileSystemResource("../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261114_200000__add_agent_issue.sql"));
        AgentConversationSchema.apply(keepAlive);
        AgentChatOnlySchema.upgradeToChatOnly(keepAlive, jdbc);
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
        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(AgentMapper.class);
        configuration.addMapper(AgentReportMapper.class);
        configuration.addMapper(cn.aslight.workhub.dao.agent.AgentMonitorRunMapper.class);
        configuration.addMapper(IterationTicketMapper.class);
        configuration.addMapper(IterationTicketLogMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        var sessions = new SqlSessionTemplate(factory.getObject());
        var mapper = sessions.getMapper(AgentMapper.class);

        var permissions = mock(PermissionContextService.class);
        when(permissions.requireActiveUser(anyString())).thenAnswer(invocation -> {
            String name = invocation.getArgument(0);
            var user = new SysUserEntity();
            user.setId(name.equals("owner") ? 1L : 2L);
            user.setUserName(name);
            return user;
        });
        for (long id : new long[]{1L, 2L}) grants.put(id, List.of("agent:view", "agent:task:view", "agent:task:operate"));
        when(permissions.permissionCodes(anyLong())).thenAnswer(invocation -> grants.get(invocation.getArgument(0)));
        var lines = mock(BusinessLineMapper.class);
        var line = new BusinessLineEntity();
        line.setBusinessLineCode(scope);
        line.setBusinessLineName("工作台");
        line.setEnabled(true);
        line.setSupportedEnvironments("TEST,PROD");
        when(lines.findByCode(scope)).thenReturn(line);
        when(lines.findAll(null)).thenReturn(List.of(line));
        var access = new AgentAccessService(permissions, lines, mapper, json);
        var providers = mock(AiProviderConfigService.class);
        var provider = new AiProviderConfigEntity();
        provider.setId(1L);
        provider.setEnabled(true);
        provider.setChannelType("CLI");
        provider.setDefaultModel("configured-model");
        when(providers.getEnabledById(1L)).thenReturn(provider);
        var store = new AgentRunStore(mapper, json, access, new AgentToolData(json), providers, new AgentCliProcessProbe(), clock);
        var workbench = new AgentWorkbenchService(mapper, access, providers, json, clock);
        var involvedSystems = mock(cn.aslight.workhub.dao.project.ProjectInvolvedSystemMapper.class);
        var ticketService = new IterationTicketService(
                sessions.getMapper(IterationTicketMapper.class),
                sessions.getMapper(IterationTicketLogMapper.class),
                lines,
                involvedSystems,
                mock(UserMapper.class),
                mapper,
                sessions.getMapper(AgentReportMapper.class),
                mock(AgentReportService.class),
                mock(cn.aslight.workhub.service.intake.RepositoryBlameService.class),
                mock(cn.aslight.workhub.service.system.DeveloperAccountMatcher.class),
                mock(AgentJenkinsPolicy.class),
                mock(IterationTicketAutomationService.class),
                mock(NotificationService.class),
                json);
        org.springframework.test.util.ReflectionTestUtils.setField(ticketService, "grading", grading);
        service = new AgentChatBridgeService(mapper, workbench, store, ticketService);
        insertAgent("agent-1", "owner");
        insertAgent("agent-2", "other");
        insertRun("run-1", "agent-1", "token-1");
        insertRun("run-2", "agent-2", "token-2");
    }

    @AfterEach
    void close() throws Exception {
        RequestContextHolder.resetRequestAttributes();
        keepAlive.close();
    }

    @Test
    void updateScheduleEnablesCronThenRestoresManualWithAudit() {
        turn("token-1");
        var updated = service.updateScheduleForChatTurn("0 0 9 * * *", null, "每天巡检账务差异");
        assertEquals("agent-1", updated.get("agentId"));
        assertEquals("CRON", updated.get("mode"));
        assertEquals("0 0 9 * * *", updated.get("cronExpression"));
        assertEquals(Boolean.TRUE, updated.get("enabled"));
        assertEquals("2026-11-29 09:00", updated.get("nextRunAt"), "下次执行时间按员工时区给出");
        assertEquals("每天巡检账务差异", updated.get("instruction"));
        var agent = scheduleRow("agent-1");
        assertEquals("CRON", agent.get("SCHEDULE_MODE"));
        assertEquals(1, ((Number) agent.get("SCHEDULE_ENABLED")).intValue());
        assertEquals("每天巡检账务差异", agent.get("SCHEDULE_INSTRUCTION"));
        assertEquals(1, ((Number) agent.get("SCHEDULE_VERSION")).intValue());
        // 审计落在员工上：含旧值摘要、新值与发起人，不落正文全文以外的敏感信息
        var audit = jdbc.queryForMap("SELECT object_type,object_id,action,payload_json FROM pm_agent_audit WHERE object_type='AGENT' AND action='SCHEDULE'");
        assertEquals("agent-1", audit.get("OBJECT_ID"));
        String payload = (String) audit.get("PAYLOAD_JSON");
        assertTrue(payload.contains("\"previous\"") && payload.contains("\"MANUAL\""), payload);
        assertTrue(payload.contains("\"cron\":\"0 0 9 * * *\"") && payload.contains("\"initiatedBy\":\"owner\""), payload);
        // enabled=false 恢复手动：清 cron、停调度、清 next_run_at；定时指令保留
        var restored = service.updateScheduleForChatTurn("0 0 9 * * *", "false", null);
        assertEquals("MANUAL", restored.get("mode"));
        assertNull(restored.get("cronExpression"));
        assertEquals(Boolean.FALSE, restored.get("enabled"));
        assertNull(restored.get("nextRunAt"));
        assertEquals("每天巡检账务差异", restored.get("instruction"));
        var after = scheduleRow("agent-1");
        assertEquals("MANUAL", after.get("SCHEDULE_MODE"));
        assertNull(after.get("CRON_EXPRESSION"));
        assertNull(after.get("NEXT_RUN_AT"));
        assertEquals(2, ((Number) after.get("SCHEDULE_VERSION")).intValue());
    }

    @Test
    void updateScheduleWithoutCronOrEnabledOnlyChangesInstruction() {
        turn("token-1");
        service.updateScheduleForChatTurn("0 0 9 * * *", null, null);
        // 只给指令：周期与启停保持
        var kept = service.updateScheduleForChatTurn(null, null, "只看增量");
        assertEquals("CRON", kept.get("mode"));
        assertEquals(Boolean.TRUE, kept.get("enabled"));
        assertEquals("只看增量", kept.get("instruction"));
        // enabled=true 且未给 cron：沿用现有周期
        assertEquals("0 0 9 * * *", service.updateScheduleForChatTurn(null, "true", null).get("cronExpression"));
        // 没有周期的员工只存指令：保持手动
        turn("token-2");
        var manual = service.updateScheduleForChatTurn(null, null, "待启用");
        assertEquals("MANUAL", manual.get("mode"));
        assertEquals(Boolean.FALSE, manual.get("enabled"));
        assertEquals("待启用", manual.get("instruction"));
        assertEquals(1, ((Number) scheduleRow("agent-2").get("SCHEDULE_VERSION")).intValue());
    }

    @Test
    void updateScheduleRejectsInvalidCronBadEnabledAndMissingCron() {
        turn("token-1");
        var invalidCron = assertThrows(IllegalArgumentException.class,
                () -> service.updateScheduleForChatTurn("每天 9 点执行", null, null));
        assertTrue(invalidCron.getMessage().contains("cron 表达式不合法"), invalidCron.getMessage());
        // 五字段表达式同样拒绝（须为六字段 Spring cron）
        assertThrows(IllegalArgumentException.class, () -> service.updateScheduleForChatTurn("0 9 * * *", null, null));
        var badEnabled = assertThrows(IllegalArgumentException.class,
                () -> service.updateScheduleForChatTurn("0 0 9 * * *", "yes", null));
        assertTrue(badEnabled.getMessage().contains("enabled"), badEnabled.getMessage());
        var missingCron = assertThrows(IllegalArgumentException.class,
                () -> service.updateScheduleForChatTurn(null, "true", null));
        assertTrue(missingCron.getMessage().contains("cron"), missingCron.getMessage());
        // 拒绝后员工定时与审计均未变化
        assertEquals("MANUAL", scheduleRow("agent-1").get("SCHEDULE_MODE"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_audit WHERE object_type='AGENT' AND action='SCHEDULE'", Integer.class));
    }

    @Test
    void tokenAttributesTheTurnToItsOwnEmployeeWhileOthersRunConcurrently() {
        turn("token-2");
        assertEquals("agent-2", service.updateScheduleForChatTurn("0 0 8 * * *", null, "另一个员工的定时").get("agentId"));
        assertEquals("CRON", scheduleRow("agent-2").get("SCHEDULE_MODE"));
        assertEquals("MANUAL", scheduleRow("agent-1").get("SCHEDULE_MODE"), "并发的另一员工不受影响");
        assertEquals(Boolean.TRUE, service.createIssueForChatTurn("员工二的问题", "P2", null, "sig-agent-2").get("created"));
        assertEquals(1, service.listIssuesForChatTurn().get("count"));
        // 另一员工按自身签名各自建单且归属独立
        turn("token-1");
        assertEquals(Boolean.TRUE, service.createIssueForChatTurn("员工一的问题", "P1", null, "sig-agent-1").get("created"));
        assertEquals(1, service.listIssuesForChatTurn().get("count"));
        assertEquals("P1", ((Map<?, ?>) ((List<?>) service.listIssuesForChatTurn().get("items")).getFirst()).get("severity"));
    }

    @Test
    void missingTokenFallsBackToTheSingleActiveTurnAndRejectsAmbiguity() {
        // 两个员工同时在对话：没有令牌时无法区分归属，明确拒绝而不是猜
        var ambiguous = assertThrows(IllegalArgumentException.class, () -> service.updateScheduleForChatTurn("0 0 9 * * *", null, null));
        assertTrue(ambiguous.getMessage().contains("多个数字员工"), ambiguous.getMessage());
        setStatus("run-2", "COMPLETED");
        // 只剩一个进行中的轮次：回落到它
        assertEquals("agent-1", service.updateScheduleForChatTurn("0 0 9 * * *", null, null).get("agentId"));
        assertEquals("CRON", scheduleRow("agent-1").get("SCHEDULE_MODE"));
    }

    @Test
    void staleTokenAndFinishedTurnsAreRejected() {
        setStatus("run-1", "COMPLETED");
        turn("token-1");
        var stale = assertThrows(IllegalArgumentException.class, () -> service.updateScheduleForChatTurn("0 0 9 * * *", null, null));
        assertTrue(stale.getMessage().contains("令牌已失效"), stale.getMessage());
        // 令牌不是租约凭据：不能凭它停止或收尾轮次
        var run = jdbc.queryForMap("SELECT owner_token FROM pm_agent_run WHERE id='run-2'");
        assertEquals("lease-run-2", run.get("OWNER_TOKEN"));
        turn(null);
        setStatus("run-2", "COMPLETED");
        assertThrows(IllegalArgumentException.class, service::listIssuesForChatTurn);
        assertThrows(IllegalArgumentException.class, () -> service.createIssueForChatTurn("标题", "P0", null, null));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_audit WHERE object_type='AGENT' AND action='SCHEDULE'", Integer.class));
    }

    @Test
    void createIssuePersistsDedupsBySignatureAndWritesAudit() {
        turn("token-1");
        var created = service.createIssueForChatTurn("账务差异未消除", "P1", "昨日巡检发现两笔差异", "sig-1");
        assertEquals(Boolean.TRUE, created.get("created"));
        var ticket = (Map<?, ?>) created.get("ticket");
        assertEquals("账务差异未消除", ticket.get("title"));
        assertEquals("P1", ticket.get("severity"));
        assertEquals("PENDING_DEV", ticket.get("status"));
        assertEquals("待开发", ticket.get("statusLabel"));
        assertEquals("工作台（" + scope + "）", ticket.get("businessLineLabel"), "名称（编码）（REQ-a4dda753）");
        assertTrue(String.valueOf(created.get("pagePath")).startsWith("/demands/tickets?ticketId="));
        var row = jdbc.queryForMap("SELECT business_line_code,environment_code,problem_summary,source_run_id,source_type FROM pm_iteration_ticket WHERE id=?", ticket.get("id"));
        assertEquals(scope, row.get("BUSINESS_LINE_CODE"));
        assertEquals("TEST", row.get("ENVIRONMENT_CODE"));
        assertEquals("run-1", row.get("SOURCE_RUN_ID"));
        assertEquals("AGENT_CHAT", row.get("SOURCE_TYPE"));
        assertTrue(((String) row.get("PROBLEM_SUMMARY")).contains("昨日巡检发现两笔差异"));
        // 签名去重：同业务线未终态工单返回既有工单并说明，不重复创建
        var duplicate = service.createIssueForChatTurn("账务差异未消除（新标题）", "P0", "再次出现", "sig-1");
        assertEquals(Boolean.FALSE, duplicate.get("created"));
        assertEquals(ticket.get("id"), ((Map<?, ?>) duplicate.get("ticket")).get("id"));
        assertNotNull(duplicate.get("note"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM pm_iteration_ticket", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM pm_iteration_ticket_log WHERE action_type='CREATE'", Integer.class));
        // 非法严重级别与空标题拒绝
        assertThrows(IllegalArgumentException.class, () -> service.createIssueForChatTurn("标题", "P4", null, null));
        assertThrows(IllegalArgumentException.class, () -> service.createIssueForChatTurn(" ", "P0", null, null));
        // 关停期间 MCP 也不能新增 P3。开启当前运行范围后同标题仍按派生签名去重。
        assertThrows(IllegalArgumentException.class, () -> service.createIssueForChatTurn("接口超时", "P3", null, null));
        when(grading.live(scope, "PROD")).thenReturn(true);
        assertThrows(IllegalArgumentException.class, () -> service.createIssueForChatTurn("接口超时", "P3", null, null));
        when(grading.live(scope, "TEST")).thenReturn(true);
        var derived = service.createIssueForChatTurn("接口超时", "P3", null, null);
        assertEquals(Boolean.TRUE, derived.get("created"));
        var derivedAgain = service.createIssueForChatTurn("接口超时", "P3", "描述不同", null);
        assertEquals(Boolean.FALSE, derivedAgain.get("created"));
        assertEquals(((Map<?, ?>) derived.get("ticket")).get("id"), ((Map<?, ?>) derivedAgain.get("ticket")).get("id"));
    }

    // ---- 夹具 ----

    /** 把 MCP 请求携带的轮次令牌放进当前请求上下文（地址参数 turn）。 */
    private static void turn(String token) {
        HttpServletRequest request = (HttpServletRequest) Proxy.newProxyInstance(AgentChatBridgeServiceTest.class.getClassLoader(),
                new Class<?>[]{HttpServletRequest.class},
                (proxy, method, args) -> "getParameter".equals(method.getName()) && args != null && "turn".equals(args[0]) ? token : null);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    /** 迁移脚本含权限与字典种子；先建最小结构（同 AgentConversationServiceTest）。 */
    private void createPermissionTables() {
        jdbc.execute("CREATE TABLE sys_permission(permission_code VARCHAR(100) PRIMARY KEY,permission_name VARCHAR(100),permission_type VARCHAR(30),parent_code VARCHAR(100),route_path VARCHAR(200),sort_order INT,enabled INT,remark VARCHAR(500))");
        jdbc.execute("CREATE TABLE sys_role(id BIGINT PRIMARY KEY,role_code VARCHAR(100))");
        jdbc.execute("CREATE TABLE sys_role_permission(role_id BIGINT,permission_code VARCHAR(100),UNIQUE(role_id,permission_code))");
        jdbc.update("INSERT INTO sys_role VALUES (1,'SUPER_ADMIN')");
        jdbc.execute("CREATE TABLE dict(id BIGINT AUTO_INCREMENT PRIMARY KEY, dict_type VARCHAR(64), dict_desc VARCHAR(128), enum_code VARCHAR(128), enum_desc VARCHAR(256), parent_code VARCHAR(128), root_code VARCHAR(128), sort_order INT DEFAULT 0, create_time DATETIME DEFAULT CURRENT_TIMESTAMP, create_by VARCHAR(64), modify_time DATETIME, delete_time DATETIME, delete_by VARCHAR(64), is_delete TINYINT DEFAULT 0, version INT DEFAULT 0, remark VARCHAR(512))");
    }

    private AgentConfiguration configuration(String name) {
        return new AgentConfiguration(name, "按职责执行", 1L, "model", List.of(new AgentScope(scope, "TEST")), null);
    }

    private void insertAgent(String id, String owner) {
        var at = LocalDateTime.of(2026, 11, 28, 8, 0);
        jdbc.update("INSERT INTO pm_agent_definition(id,name,configuration_json,enabled,owner_name,version,created_at,updated_at) VALUES (?,?,?,1,?,0,?,?)",
                id, "员工" + id, json.writeValueAsString(configuration("员工" + id)), owner, at, at);
    }

    /** 进行中的一轮：带本轮工具令牌；配置与接入快照与员工一致（准入复核用）。 */
    private void insertRun(String id, String agentId, String token) {
        var at = LocalDateTime.of(2026, 11, 28, 8, 30);
        String owner = agentId.equals("agent-1") ? "owner" : "other";
        jdbc.update("INSERT INTO pm_agent_conversation(id,agent_id,title,context_version,created_by,version,created_at,updated_at,source) VALUES (?,?,?,0,?,0,?,?,'USER')",
                "conv-" + id, agentId, "对话 " + id, owner, at, at);
        jdbc.update("INSERT INTO pm_agent_message(id,conversation_id,agent_id,ordinal,role,content,created_by,created_at) VALUES (?,?,?,0,'USER','问题',?,?),(?,?,?,1,'ASSISTANT','',?,?)",
                "msg-u-" + id, "conv-" + id, agentId, owner, at, "msg-a-" + id, "conv-" + id, agentId, owner, at);
        var provider = new AiProviderConfigEntity();
        provider.setId(1L);
        provider.setChannelType("CLI");
        jdbc.update("INSERT INTO pm_agent_run(id,agent_id,trigger_key,requested_by,configuration_json,specification_json,provider_binding_json,"
                        + "status,step_count,elapsed_millis,cancel_requested,owner_token,version,created_at,updated_at,conversation_id,message_id,tool_token) "
                        + "VALUES (?,?,?,?,?,?,?,'RUNNING',0,0,0,'lease-" + id + "',0,?,?,?,'msg-a-" + id + "',?)",
                id, agentId, "chat:" + id, owner, json.writeValueAsString(configuration("员工" + agentId)),
                json.writeValueAsString(new AgentRunSpec("问题", List.of(new AgentScope(scope, "TEST")))),
                json.writeValueAsString(AgentProviderBinding.from(provider)), at, at, "conv-" + id, token);
    }

    private Map<String, Object> scheduleRow(String agentId) {
        return jdbc.queryForMap("SELECT schedule_mode,cron_expression,schedule_enabled,next_run_at,schedule_instruction,schedule_version FROM pm_agent_definition WHERE id=?", agentId);
    }

    private void setStatus(String runId, String status) {
        jdbc.update("UPDATE pm_agent_run SET status=?,tool_token=CASE WHEN ? IN ('COMPLETED','FAILED','CANCELLED') THEN NULL ELSE tool_token END WHERE id=?", status, status, runId);
    }
}
