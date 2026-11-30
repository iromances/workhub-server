package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;

import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/** REQ-5e0a9e11 T-14：职责执行轮次回贴——duty+终态、归属人最近会话、无会话新建（轮次日期标题）、幂等与降级。 */
class AgentConversationPostbackServiceTest {
    private final ObjectMapper json = new ObjectMapper();
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-28T09:00:00Z"), ZoneOffset.UTC);
    private Connection keepAlive;
    private JdbcTemplate jdbc;
    private AgentMapper mapper;
    private AgentReportService reports;
    private AgentConversationPostbackService service;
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
        AgentConversationSchema.apply(keepAlive);
        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(AgentMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        var sessions = new SqlSessionTemplate(factory.getObject());
        mapper = sessions.getMapper(AgentMapper.class);
        reports = mock(AgentReportService.class);
        service = new AgentConversationPostbackService(mapper, reports, clock);
        insertAgent();
        dutyTaskId = insertTask("duty", "Asia/Shanghai");
    }

    @AfterEach
    void close() throws Exception {
        keepAlive.close();
    }

    @Test
    void postsReportSummaryToOwnersLatestConversation() {
        String conversationId = insertConversation("owner", "日常沟通", 5);
        String runId = insertTaskRun(dutyTaskId, "COMPLETED", "报告结论", null);
        when(reports.read(runId)).thenReturn(report("每日巡检", "账务核对完成，两笔差异待处理", "FAIL", 1, 2));
        service.postTaskRunReceipt(runId);
        var row = jdbc.queryForMap("SELECT conversation_id,role,content,run_id,request_key,ordinal FROM pm_agent_message WHERE run_id=?", runId);
        assertEquals(conversationId, row.get("CONVERSATION_ID"));
        assertEquals("ASSISTANT", row.get("ROLE"));
        assertNull(row.get("REQUEST_KEY"));
        String content = (String) row.get("CONTENT");
        assertTrue(content.contains("每日巡检"), content);
        assertTrue(content.contains("结论：账务核对完成，两笔差异待处理"), content);
        assertTrue(content.contains("评定：FAIL"), content);
        assertTrue(content.contains("P0 1 项") && content.contains("P1 2 项"), content);
        // 幂等：同 runId 重复回贴跳过
        service.postTaskRunReceipt(runId);
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_message WHERE run_id=?", Integer.class, runId));
        // 回执只进归属人自己的会话，不进其他用户会话
        String otherConversation = insertConversation("someone", "他人会话", 9);
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_message WHERE conversation_id=?", Integer.class, otherConversation));
    }

    @Test
    void createsDatedConversationWhenOwnerHasNone() {
        // 运行创建于 2026-11-28T18:30Z（任务时区 Asia/Shanghai 已是 11-29 凌晨）→ 标题取轮次日期
        String runId = insertTaskRunAt(dutyTaskId, "COMPLETED", "结果", null,
                LocalDateTime.of(2026, 11, 28, 18, 30));
        when(reports.read(anyString())).thenReturn(null);
        service.postTaskRunReceipt(runId);
        var conversation = jdbc.queryForMap("SELECT title,created_by FROM pm_agent_conversation");
        assertEquals("巡检回执 2026-11-29", conversation.get("TITLE"));
        assertEquals("owner", conversation.get("CREATED_BY"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_message", Integer.class));
    }

    @Test
    void skipsNonDutyNonTerminalAndChatRuns() {
        when(reports.read(anyString())).thenReturn(null);
        // 需求自动开发与问题修复任务不回贴
        String intakeTask = insertTask("intake-dev-42", "Asia/Shanghai");
        insertTaskRun(intakeTask, "COMPLETED", "开发结果", null);
        String fixTask = insertTask("fix-7", "Asia/Shanghai");
        insertTaskRun(fixTask, "COMPLETED", "修复结果", null);
        // 非终态与对话轮次（CHAT 挂在 duty 任务上）不回贴
        insertTaskRun(dutyTaskId, "RUNNING", null, null);
        insertChatRun(dutyTaskId);
        service.postTaskRunReceipt("run-0");
        service.postTaskRunReceipt("run-1");
        service.postTaskRunReceipt("run-2");
        service.postTaskRunReceipt("run-chat");
        service.postTaskRunReceipt("run-missing");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_conversation", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_message", Integer.class));
    }

    @Test
    void fallsBackToResultTextWhenReportMissingOrUnreadable() {
        String runId = insertTaskRun(dutyTaskId, "COMPLETED", "x".repeat(600), null);
        when(reports.read(runId)).thenReturn(null);
        service.postTaskRunReceipt(runId);
        String content = messageContent(runId);
        assertTrue(content.contains("未生成结构化报告"), content);
        assertTrue(content.contains("摘要：" + "x".repeat(500)), content);
        assertFalse(content.contains("摘要：" + "x".repeat(501)), "回退摘要截断到 500 字符");
        // 报告读取异常同样降级为 resultText，不丢回执
        String failedRead = insertTaskRun(dutyTaskId, "COMPLETED", "结论B", null);
        when(reports.read(failedRead)).thenThrow(new IllegalStateException("report table missing"));
        service.postTaskRunReceipt(failedRead);
        assertTrue(messageContent(failedRead).contains("结论B"));
        // 失败轮次回贴失败原因
        String failedRun = insertTaskRun(dutyTaskId, "FAILED", null, "CLI 运行资源不可用");
        when(reports.read(failedRun)).thenReturn(null);
        service.postTaskRunReceipt(failedRun);
        assertTrue(messageContent(failedRun).contains("职责执行轮次失败"));
        assertTrue(messageContent(failedRun).contains("CLI 运行资源不可用"));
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

    private JsonNode report(String title, String conclusion, String assessment, int p0, int p1) {
        var node = json.createObjectNode();
        node.put("title", title).put("conclusion", conclusion).put("assessment", assessment);
        ArrayNode findings = node.putArray("findings");
        for (int i = 0; i < p0; i++) findings.add(finding("P0"));
        for (int i = 0; i < p1; i++) findings.add(finding("P1"));
        node.putArray("checks");
        return node;
    }

    private JsonNode finding(String severity) {
        var node = json.createObjectNode();
        node.put("severity", severity).put("summary", severity + " 问题");
        return node;
    }

    private String messageContent(String runId) {
        return jdbc.queryForObject("SELECT content FROM pm_agent_message WHERE run_id=?", String.class, runId);
    }

    private void insertAgent() {
        jdbc.update("INSERT INTO pm_agent_definition(id,name,configuration_json,enabled,owner_name,version,created_at,updated_at) VALUES (?,?,?,1,'owner',0,?,?)",
                agentId, "员工", "{}", LocalDateTime.of(2026, 11, 28, 8, 0), LocalDateTime.of(2026, 11, 28, 8, 0));
    }

    private String insertTask(String requestKey, String zoneId) {
        String id = "task-" + requestKey;
        jdbc.update("INSERT INTO pm_agent_task(id,agent_id,request_key,request_hash,specification_json,requested_by,schedule_mode,zone_id,misfire_policy,schedule_enabled,version,created_at,updated_at) "
                        + "VALUES (?,?,?,?, '{}','owner','MANUAL',?,'RUN_ONCE',0,0,?,?)",
                id, agentId, requestKey, "hash", zoneId, LocalDateTime.of(2026, 11, 28, 8, 0), LocalDateTime.of(2026, 11, 28, 8, 0));
        return id;
    }

    private String insertConversation(String createdBy, String title, int minutesAgo) {
        String id = "conv-" + createdBy + "-" + title;
        jdbc.update("INSERT INTO pm_agent_conversation(id,agent_id,title,native_session_id,cli_type,context_version,created_by,version,created_at,updated_at) "
                        + "VALUES (?,?,?,NULL,NULL,0,?,0,?,?)",
                id, agentId, title, createdBy, LocalDateTime.of(2026, 11, 28, 8, 0).minusMinutes(minutesAgo),
                LocalDateTime.of(2026, 11, 28, 8, 0).minusMinutes(minutesAgo));
        return id;
    }

    private String insertTaskRun(String taskId, String status, String resultText, String error) {
        return insertTaskRunAt(taskId, status, resultText, error, LocalDateTime.of(2026, 11, 28, 9, 0));
    }

    private String insertTaskRunAt(String taskId, String status, String resultText, String error, LocalDateTime createdAt) {
        String id = "run-" + jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_run", Integer.class);
        jdbc.update("INSERT INTO pm_agent_run(id,task_id,agent_id,trigger_key,requested_by,configuration_json,specification_json,provider_binding_json,"
                        + "status,step_count,elapsed_millis,cancel_requested,version,created_at,updated_at,result_text,error_message,interaction,conversation_id,message_id) "
                        + "VALUES (?,?,?,?,?,?,?,?,?,0,0,0,0,?,?,?,?,'TASK',NULL,NULL)",
                id, taskId, agentId, "trigger:" + id, "scheduler", "{}", "{}", "{}", status, createdAt, createdAt, resultText, error);
        return id;
    }

    private void insertChatRun(String taskId) {
        jdbc.update("INSERT INTO pm_agent_run(id,task_id,agent_id,trigger_key,requested_by,configuration_json,specification_json,provider_binding_json,"
                        + "status,step_count,elapsed_millis,cancel_requested,version,created_at,updated_at,interaction,conversation_id,message_id) "
                        + "VALUES ('run-chat',?,?,?, 'owner','{}','{}','{}','COMPLETED',0,0,0,0,?,?,'CHAT',NULL,NULL)",
                taskId, agentId, "chat:trigger", LocalDateTime.of(2026, 11, 28, 9, 0), LocalDateTime.of(2026, 11, 28, 9, 0));
    }
}
