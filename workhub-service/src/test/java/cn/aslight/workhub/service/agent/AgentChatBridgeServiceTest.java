package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentIssueMapper;
import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.agent.AgentTaskSpecification;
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
import tools.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** REQ-5e0a9e11 T-13：对话驱动闭环工具——update_duty_schedule 校验与审计、create_issue 签名去重、list_issues 归属。 */
class AgentChatBridgeServiceTest {
    private final ObjectMapper json = new ObjectMapper();
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-28T09:00:00Z"), ZoneOffset.UTC);
    private Connection keepAlive;
    private JdbcTemplate jdbc;
    private AgentChatBridgeService service;
    private final String agentId = "agent-1";
    private String dutyTaskId;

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
        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(AgentMapper.class);
        configuration.addMapper(AgentIssueMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        var sessions = new SqlSessionTemplate(factory.getObject());
        var mapper = sessions.getMapper(AgentMapper.class);
        service = new AgentChatBridgeService(mapper, new AgentIssueService(sessions.getMapper(AgentIssueMapper.class), mapper, json), json, clock);
        insertAgent(agentId, "owner");
        dutyTaskId = insertTask(agentId, "duty");
        insertChatRun("run-1", agentId, dutyTaskId, "RUNNING");
    }

    @AfterEach
    void close() throws Exception {
        keepAlive.close();
    }

    @Test
    void updateDutyScheduleEnablesCronThenRestoresManualWithAudit() {
        var updated = service.updateDutyScheduleForChatRun("0 0 9 * * *", null);
        assertEquals("CRON", updated.get("mode"));
        assertEquals("0 0 9 * * *", updated.get("cronExpression"));
        assertEquals(Boolean.TRUE, updated.get("enabled"));
        assertNotNull(updated.get("nextRunAt"), "启用周期后计算下一次执行时间");
        var task = jdbc.queryForMap("SELECT schedule_mode,cron_expression,schedule_enabled,next_run_at FROM pm_agent_task WHERE id=?", dutyTaskId);
        assertEquals("CRON", task.get("SCHEDULE_MODE"));
        assertEquals(1, ((Number) task.get("SCHEDULE_ENABLED")).intValue());
        // 审计 SCHEDULE/UPDATE：含旧值摘要与新值与发起人
        var audit = jdbc.queryForMap("SELECT object_type,object_id,action,payload_json FROM pm_agent_audit WHERE object_type='SCHEDULE' AND action='UPDATE'");
        assertEquals(dutyTaskId, audit.get("OBJECT_ID"));
        String payload = (String) audit.get("PAYLOAD_JSON");
        assertTrue(payload.contains("\"previous\"") && payload.contains("\"MANUAL\""), payload);
        assertTrue(payload.contains("\"cron\":\"0 0 9 * * *\"") && payload.contains("\"initiatedBy\":\"owner\""), payload);
        // enabled=false 恢复手动：清 cron、停调度、清 next_run_at
        var restored = service.updateDutyScheduleForChatRun("0 0 9 * * *", "false");
        assertEquals("MANUAL", restored.get("mode"));
        assertNull(restored.get("cronExpression"));
        assertEquals(Boolean.FALSE, restored.get("enabled"));
        assertNull(restored.get("nextRunAt"));
        var taskAfter = jdbc.queryForMap("SELECT schedule_mode,cron_expression,schedule_enabled,next_run_at FROM pm_agent_task WHERE id=?", dutyTaskId);
        assertEquals("MANUAL", taskAfter.get("SCHEDULE_MODE"));
        assertNull(taskAfter.get("NEXT_RUN_AT"));
        // 省略 cron 同样恢复手动（enabled 省略时按有无 cron 判定）
        service.updateDutyScheduleForChatRun("0 0 9 * * *", "true");
        assertEquals("CRON", jdbc.queryForMap("SELECT schedule_mode FROM pm_agent_task WHERE id=?", dutyTaskId).get("SCHEDULE_MODE"));
        assertEquals("MANUAL", service.updateDutyScheduleForChatRun(null, null).get("mode"));
    }

    @Test
    void updateDutyScheduleRejectsInvalidCronBadEnabledAndMissingCron() {
        var invalidCron = assertThrows(IllegalArgumentException.class,
                () -> service.updateDutyScheduleForChatRun("每天 9 点执行", null));
        assertTrue(invalidCron.getMessage().contains("cron 表达式不合法"), invalidCron.getMessage());
        // 五字段表达式同样拒绝（须为六字段 Spring cron）
        assertThrows(IllegalArgumentException.class, () -> service.updateDutyScheduleForChatRun("0 9 * * *", null));
        var badEnabled = assertThrows(IllegalArgumentException.class,
                () -> service.updateDutyScheduleForChatRun("0 0 9 * * *", "yes"));
        assertTrue(badEnabled.getMessage().contains("enabled"), badEnabled.getMessage());
        var missingCron = assertThrows(IllegalArgumentException.class,
                () -> service.updateDutyScheduleForChatRun(null, "true"));
        assertTrue(missingCron.getMessage().contains("cron"), missingCron.getMessage());
        // 拒绝后任务与审计均未变化
        assertEquals("MANUAL", jdbc.queryForMap("SELECT schedule_mode FROM pm_agent_task WHERE id=?", dutyTaskId).get("SCHEDULE_MODE"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_audit WHERE object_type='SCHEDULE'", Integer.class));
    }

    @Test
    void updateDutyScheduleRequiresActiveChatTurnAndDutyTask() {
        setStatus("run-1", "COMPLETED");
        var noTurn = assertThrows(IllegalArgumentException.class, () -> service.updateDutyScheduleForChatRun("0 0 9 * * *", null));
        assertTrue(noTurn.getMessage().contains("对话"), noTurn.getMessage());
        // 多个员工同时在对话中：共享 MCP 令牌无法区分归属
        insertAgent("agent-2", "other");
        insertTask("agent-2", "duty");
        insertChatRun("run-2", "agent-2", "task-duty-agent-2", "RUNNING");
        insertChatRun("run-4", agentId, dutyTaskId, "RUNNING");
        var multiAgent = assertThrows(IllegalArgumentException.class, () -> service.updateDutyScheduleForChatRun("0 0 9 * * *", null));
        assertTrue(multiAgent.getMessage().contains("多个数字员工"), multiAgent.getMessage());
        setStatus("run-2", "COMPLETED");
        setStatus("run-4", "COMPLETED");
        // 员工没有职责执行任务时明确拒绝（只作用于 request_key='duty'，其余任务不可经工具改调度）
        insertAgent("agent-3", "someone");
        insertTask("agent-3", "intake-dev-42");
        insertChatRun("run-3", "agent-3", "task-intake-dev-42-agent-3", "RUNNING");
        var noDuty = assertThrows(IllegalArgumentException.class, () -> service.updateDutyScheduleForChatRun("0 0 9 * * *", null));
        assertTrue(noDuty.getMessage().contains("职责执行任务"), noDuty.getMessage());
        // 非 duty 任务与未改动的任务调度保持原样
        assertEquals("MANUAL", jdbc.queryForMap("SELECT schedule_mode FROM pm_agent_task WHERE id='task-intake-dev-42-agent-3'").get("SCHEDULE_MODE"));
    }

    @Test
    void createIssuePersistsDedupsBySignatureAndWritesAudit() {
        var created = service.createIssueForChatRun("账务差异未消除", "P1", "昨日巡检发现两笔差异", "sig-1");
        assertEquals(Boolean.TRUE, created.get("created"));
        var issue = (Map<?, ?>) created.get("issue");
        assertEquals("账务差异未消除", issue.get("title"));
        assertEquals("P1", issue.get("severity"));
        assertEquals("ANALYZED", issue.get("status"));
        assertEquals("CHAT", issue.get("domain"));
        var row = jdbc.queryForMap("SELECT business_line_code,environment_code,evidence_json,first_run_id FROM pm_agent_issue WHERE id=?", issue.get("id"));
        assertEquals("BL000012", row.get("BUSINESS_LINE_CODE"));
        assertEquals("TEST", row.get("ENVIRONMENT_CODE"));
        assertEquals("run-1", row.get("FIRST_RUN_ID"));
        assertTrue(((String) row.get("EVIDENCE_JSON")).contains("昨日巡检发现两笔差异"));
        // 签名去重：同签名返回既有工单并说明，不重复创建
        var duplicate = service.createIssueForChatRun("账务差异未消除（新标题）", "P0", "再次出现", "sig-1");
        assertEquals(Boolean.FALSE, duplicate.get("created"));
        assertEquals(issue.get("id"), ((Map<?, ?>) duplicate.get("issue")).get("id"));
        assertNotNull(duplicate.get("note"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_issue", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_audit WHERE object_type='ISSUE' AND action='CREATE'", Integer.class));
        // 非法严重级别与空标题拒绝
        assertThrows(IllegalArgumentException.class, () -> service.createIssueForChatRun("标题", "P3", null, null));
        assertThrows(IllegalArgumentException.class, () -> service.createIssueForChatRun(" ", "P0", null, null));
        // 签名缺省按标题派生：同标题自然去重（与摄取“同签名聚合”口径一致）
        var derived = service.createIssueForChatRun("接口超时", "P2", null, null);
        assertEquals(Boolean.TRUE, derived.get("created"));
        var derivedAgain = service.createIssueForChatRun("接口超时", "P2", "描述不同", null);
        assertEquals(Boolean.FALSE, derivedAgain.get("created"));
        assertEquals(((Map<?, ?>) derived.get("issue")).get("id"), ((Map<?, ?>) derivedAgain.get("issue")).get("id"));
    }

    @Test
    void listIssuesReturnsCurrentAgentIssuesWithStatus() {
        service.createIssueForChatRun("问题A", "P0", null, "sig-a");
        setStatus("run-1", "COMPLETED");
        // 另一员工的工单（task 维度隔离，同签名也互不去重）
        insertAgent("agent-2", "other");
        insertTask("agent-2", "duty");
        insertChatRun("run-2", "agent-2", "task-duty-agent-2", "RUNNING");
        assertEquals(Boolean.TRUE, service.createIssueForChatRun("问题B", "P2", null, "sig-b").get("created"));
        setStatus("run-2", "COMPLETED");
        // 回到 agent-1 的对话轮次，只看到自己的工单
        insertChatRun("run-3", agentId, dutyTaskId, "RUNNING");
        var listed = service.listIssuesForChatRun();
        assertEquals(1, listed.get("count"));
        var first = (Map<?, ?>) ((List<?>) listed.get("items")).getFirst();
        assertEquals("问题A", first.get("title"));
        assertEquals("P0", first.get("severity"));
        assertEquals("ANALYZED", first.get("status"));
    }

    @Test
    void toolsOutsideChatTurnAreRejected() {
        setStatus("run-1", "COMPLETED");
        assertThrows(IllegalArgumentException.class, service::listIssuesForChatRun);
        assertThrows(IllegalArgumentException.class, () -> service.createIssueForChatRun("标题", "P0", null, null));
    }

    // ---- 夹具 ----

    /** 迁移脚本含权限与字典种子；先建最小结构（同 AgentConversationServiceTest）。 */
    private void createPermissionTables() {
        jdbc.execute("CREATE TABLE sys_permission(permission_code VARCHAR(100) PRIMARY KEY,permission_name VARCHAR(100),permission_type VARCHAR(30),parent_code VARCHAR(100),route_path VARCHAR(200),sort_order INT,enabled INT,remark VARCHAR(500))");
        jdbc.execute("CREATE TABLE sys_role(id BIGINT PRIMARY KEY,role_code VARCHAR(100))");
        jdbc.execute("CREATE TABLE sys_role_permission(role_id BIGINT,permission_code VARCHAR(100),UNIQUE(role_id,permission_code))");
        jdbc.update("INSERT INTO sys_role VALUES (1,'SUPER_ADMIN')");
        jdbc.execute("CREATE TABLE dict(id BIGINT AUTO_INCREMENT PRIMARY KEY, dict_type VARCHAR(64), dict_desc VARCHAR(128), enum_code VARCHAR(128), enum_desc VARCHAR(256), parent_code VARCHAR(128), root_code VARCHAR(128), sort_order INT DEFAULT 0, create_time DATETIME DEFAULT CURRENT_TIMESTAMP, create_by VARCHAR(64), modify_time DATETIME, delete_time DATETIME, delete_by VARCHAR(64), is_delete TINYINT DEFAULT 0, version INT DEFAULT 0, remark VARCHAR(512))");
        jdbc.update("INSERT INTO dict(dict_type,enum_code,enum_desc) VALUES ('agentPosition','OPS','运维')");
    }

    private void insertAgent(String id, String owner) {
        jdbc.update("INSERT INTO pm_agent_definition(id,name,configuration_json,enabled,owner_name,version,created_at,updated_at) VALUES (?,?,?,1,?,0,?,?)",
                id, "员工" + id, json.writeValueAsString(new AgentConfiguration("员工" + id, "OPS", "按职责执行", 1L,
                        "model", List.of(new AgentScope("BL000012", "TEST")), 20, 60, 1)),
                owner, LocalDateTime.of(2026, 11, 28, 8, 0), LocalDateTime.of(2026, 11, 28, 8, 0));
    }

    private String insertTask(String agentId, String requestKey) {
        String id = "task-" + requestKey + "-" + agentId;
        var specification = json.writeValueAsString(new AgentTaskSpecification("按职责执行", null, "", List.of(),
                List.of(new AgentScope("BL000012", "TEST")), List.of(), "FULL", null));
        jdbc.update("INSERT INTO pm_agent_task(id,agent_id,request_key,request_hash,specification_json,requested_by,schedule_mode,zone_id,misfire_policy,schedule_enabled,version,created_at,updated_at) "
                        + "VALUES (?,?,?,?,?,'owner','MANUAL','Asia/Shanghai','RUN_ONCE',0,0,?,?)",
                id, agentId, requestKey, "hash-" + requestKey, specification,
                LocalDateTime.of(2026, 11, 28, 8, 0), LocalDateTime.of(2026, 11, 28, 8, 0));
        return id;
    }

    private void insertChatRun(String id, String agentId, String taskId, String status) {
        jdbc.update("INSERT INTO pm_agent_run(id,task_id,agent_id,trigger_key,requested_by,configuration_json,specification_json,provider_binding_json,"
                        + "status,step_count,elapsed_millis,cancel_requested,version,created_at,updated_at,interaction,conversation_id,message_id) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,0,0,0,0,?,?,'CHAT',NULL,NULL)",
                id, taskId, agentId, "chat:" + id, "owner", "{}", "{}", "{}", status,
                LocalDateTime.of(2026, 11, 28, 8, 30), LocalDateTime.of(2026, 11, 28, 8, 30));
    }

    private void setStatus(String runId, String status) {
        jdbc.update("UPDATE pm_agent_run SET status=? WHERE id=?", status, runId);
    }
}
