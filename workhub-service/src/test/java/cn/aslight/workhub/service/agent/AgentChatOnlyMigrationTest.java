package cn.aslight.workhub.service.agent;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.sql.Connection;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REQ-c051a911 T-01：对话化收口迁移在 H2（MODE=MySQL）下对存量形态数据的验收——
 * 定时与预警地址迁到员工、任务轮次及其数据删除、对话轮次保留、工单改键去重、提测 AI 开发置为待重启、旧表与种子清理。
 * 真实 MySQL 8.4 上的全量预演见需求目录的验证证据；本测试保证迁移文本被改动后数据逻辑不悄悄走样。
 */
class AgentChatOnlyMigrationTest {
    /** 只存在于旧任务模式的表：除 pm_agent_task、pm_agent_artifact 由 V20261104 建出外，其余用最小表代替。 */
    private static final List<String> LEGACY_ONLY_TABLES = List.of(
            "pm_agent_code_workspace", "pm_agent_code_operation", "pm_agent_observation", "pm_agent_change_set",
            "pm_agent_delivery", "pm_agent_release_approval", "pm_agent_deployment", "pm_agent_release_resource",
            "pm_agent_release_plan", "pm_agent_release_plan_step", "pm_agent_release_review", "pm_agent_release_step_dependency",
            "pm_agent_inspection_stream", "pm_agent_inspection_item", "pm_agent_inspection_analysis", "pm_agent_inspection_call",
            "pm_agent_verification", "pm_agent_verification_sample", "pm_agent_verification_call",
            "pm_agent_build_test", "pm_agent_build_test_call",
            "pm_autonomy_case", "pm_autonomy_signal", "pm_autonomy_proposal", "pm_autonomy_case_run",
            "pm_autonomy_bug_link", "pm_autonomy_bug_link_request", "pm_autonomy_case_resolution");
    private static final String MIGRATIONS = "../workhub-bootstrap/src/main/resources/db/schema/mysql/";

    private Connection keepAlive;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=5000");
        keepAlive = source.getConnection();
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE sys_permission(permission_code VARCHAR(100) PRIMARY KEY,permission_name VARCHAR(100),permission_type VARCHAR(30),parent_code VARCHAR(100),route_path VARCHAR(200),sort_order INT,enabled INT,remark VARCHAR(500))");
        jdbc.execute("CREATE TABLE sys_role(id BIGINT PRIMARY KEY,role_code VARCHAR(100))");
        jdbc.execute("CREATE TABLE sys_role_permission(role_id BIGINT,permission_code VARCHAR(100))");
        jdbc.execute("CREATE TABLE sys_job_config(id BIGINT AUTO_INCREMENT PRIMARY KEY,job_code VARCHAR(64) UNIQUE)");
        jdbc.execute("CREATE TABLE ai_use_case_config(id BIGINT AUTO_INCREMENT PRIMARY KEY, use_case_code VARCHAR(100), prompt_template TEXT, "
                + "prompt_version INT, prompt_checksum VARCHAR(64), is_delete TINYINT(1) DEFAULT 0, delete_time TIMESTAMP, delete_by VARCHAR(64), "
                + "modify_time TIMESTAMP, modify_by VARCHAR(64))");
        // 任务模式的三份真实迁移：工作台（含任务、运行、事件、产物、调度锁与权限种子）、工单、结构化报告
        ScriptUtils.executeSqlScript(keepAlive, new FileSystemResource(MIGRATIONS + "V20261104_014200__add_agent_workbench.sql"));
        ScriptUtils.executeSqlScript(keepAlive, new FileSystemResource(MIGRATIONS + "V20261114_200000__add_agent_issue.sql"));
        ScriptUtils.executeSqlScript(keepAlive, new FileSystemResource(MIGRATIONS + "V20261122_150000__agent_structured_reports.sql"));
        AgentConversationSchema.apply(keepAlive);
        for (String table : LEGACY_ONLY_TABLES) jdbc.execute("CREATE TABLE " + table + "(id INT)");
        jdbc.execute("CREATE TABLE pm_agent_monitor_run(agent_run_id VARCHAR(36),config_id BIGINT,monitor_run_id BIGINT)");
        jdbc.execute("CREATE TABLE pm_intake_ai_development(id BIGINT PRIMARY KEY,intake_id BIGINT,agent_task_id VARCHAR(64),"
                + "execution_status VARCHAR(32),execution_message VARCHAR(512))");
        seed();
    }

    @AfterEach
    void close() throws Exception {
        keepAlive.close();
    }

    /** 存量形态：三个员工；A 有职责执行任务（增量、带预警地址）、需求开发任务与两类运行；B 没有职责执行任务；C 的职责执行任务规格里指令与预警地址都是 JSON null。 */
    private void seed() {
        // V20261104 已种下 agent:view/manage/task:assign/task:view/task:operate 与 autonomy:release:review；这里补另外两个任务模式专属权限
        jdbc.update("INSERT INTO sys_permission(permission_code) VALUES ('agent:code:use'),('autonomy:case:view')");
        jdbc.update("INSERT INTO sys_role(id,role_code) VALUES (1,'SUPER_ADMIN')");
        jdbc.update("INSERT INTO sys_role_permission SELECT 1, permission_code FROM sys_permission");
        jdbc.update("INSERT INTO sys_job_config(job_code) VALUES ('AGENT_EXECUTION_DISPATCH'),('AGENT_RELEASE_DISPATCH'),('AGENT_BUILD_TEST_DISPATCH'),('AGENT_VERIFICATION_WAKE')");
        jdbc.update("INSERT INTO ai_use_case_config(use_case_code,prompt_version,is_delete) VALUES ('agent.api.step',5,0),('agent.cli.step',6,0),('agent.chat.context',2,0)");
        jdbc.update("INSERT INTO pm_agent_dispatch_lock(id) VALUES ('AUTONOMY_SIGNAL'),('RELEASE')");
        jdbc.update("INSERT INTO pm_agent_definition(id,name,configuration_json,enabled,owner_name,version,created_at,updated_at) VALUES "
                + "('agent-a','A','{\"name\":\"A\",\"description\":\"a\"}',1,'alice',0,NOW(),NOW()),"
                + "('agent-b','B','{\"name\":\"B\",\"description\":\"b\"}',1,'bob',0,NOW(),NOW()),"
                + "('agent-c','C','{\"name\":\"C\",\"description\":\"c\"}',1,'carol',0,NOW(),NOW())");
        jdbc.update("INSERT INTO pm_agent_task(id,agent_id,request_key,request_hash,specification_json,requested_by,schedule_mode,zone_id,misfire_policy,schedule_enabled,version,created_at,updated_at) VALUES "
                + "('task-duty','agent-a','duty','h','{\"objective\":\"巡检智能柜\",\"analysisScope\":\"INCREMENTAL\",\"webhookUrl\":\"enc:secret\"}','alice','CRON','Asia/Shanghai','RUN_ONCE',true,0,NOW(),NOW()),"
                + "('task-duty-c','agent-c','duty','h','{\"objective\":null,\"webhookUrl\":null}','carol','MANUAL','Asia/Shanghai','RUN_ONCE',false,0,NOW(),NOW()),"
                + "('task-dev','agent-a','intake-dev-1','h','{\"objective\":\"开发\"}','alice','MANUAL','Asia/Shanghai','RUN_ONCE',false,0,NOW(),NOW())");
        jdbc.update("UPDATE pm_agent_task SET cron_expression='0 0 9 * * *', next_run_at=NOW() WHERE id='task-duty'");
        String runColumns = "INSERT INTO pm_agent_run(id,task_id,agent_id,trigger_key,requested_by,configuration_json,specification_json,provider_binding_json,status,step_count,elapsed_millis,cancel_requested,version,created_at,updated_at,interaction,conversation_id,message_id) VALUES ";
        jdbc.update(runColumns + "('run-done','task-duty','agent-a','k1','alice','{}','{}','{}','COMPLETED',1,0,false,0,NOW(),NOW(),'TASK',NULL,NULL),"
                + "('run-stuck','task-duty','agent-a','k2','alice','{}','{}','{}','WAITING_RESOURCE',1,0,false,0,NOW(),NOW(),'TASK',NULL,NULL),"
                + "('run-chat','task-duty','agent-a','chat:m1','alice','{}','{\"objective\":\"你好\"}','{}','COMPLETED',1,0,false,0,NOW(),NOW(),'CHAT','conv-1','msg-2'),"
                + "('run-orphan','task-duty','agent-a','chat:m9','alice','{}','{}','{}','COMPLETED',1,0,false,0,NOW(),NOW(),'CHAT',NULL,NULL)");
        for (String run : List.of("run-done", "run-stuck", "run-chat", "run-orphan")) {
            jdbc.update("INSERT INTO pm_agent_event(id,run_id,event_key,ordinal,kind,payload_json,actor,created_at) VALUES (?,?,'created',0,'QUEUED','{}','system',NOW())", UUID.randomUUID().toString(), run);
        }
        jdbc.update("INSERT INTO pm_agent_artifact(id,run_id,artifact_key,kind,provenance,payload_json,content_hash,created_at) VALUES ('art-1','run-done','report:x','REPORT','AI_REPORT','{\"text\":\"结论\"}','h',NOW())");
        jdbc.update("INSERT INTO pm_agent_conversation(id,agent_id,title,context_version,created_by,version,created_at,updated_at) VALUES ('conv-1','agent-a','新对话',0,'alice',0,NOW(),NOW())");
        jdbc.update("INSERT INTO pm_agent_message(id,conversation_id,agent_id,ordinal,role,content,run_id,created_by,created_at) VALUES "
                + "('msg-1','conv-1','agent-a',1,'USER','你好',NULL,'alice',NOW()),"
                + "('msg-2','conv-1','agent-a',2,'ASSISTANT','回复','run-chat','alice',NOW()),"
                + "('msg-3','conv-1','agent-a',3,'ASSISTANT','职责执行轮次已完成','run-done','agent-runtime',NOW())");
        jdbc.update("INSERT INTO pm_agent_monitor_run(agent_run_id,config_id,monitor_run_id) VALUES ('run-done',7,700)");
        jdbc.update("INSERT INTO pm_agent_report(id,run_id,task_id,agent_id,schema_version,report_type,title,conclusion,assessment,scope_json,limitations_json,payload_hash,created_at) VALUES "
                + "('report-1','run-done','task-duty','agent-a',2,'INSPECTION','巡检','有异常','ATTENTION','{}','[]','h',NOW())");
        jdbc.update("INSERT INTO pm_agent_report_check(id,report_id,item_key,ordinal,title) VALUES ('check-1','report-1','c1',0,'检查')");
        jdbc.update("INSERT INTO pm_agent_report_finding(id,report_id,item_key,ordinal,title,signature,issue_id) VALUES ('finding-1','report-1','f1',0,'问题','sig-keep','issue-keep')");
        jdbc.update("INSERT INTO pm_agent_report_evidence(id,report_id,item_key,ordinal) VALUES ('evidence-1','report-1','e1',0)");
        jdbc.update("INSERT INTO pm_agent_report_action(id,report_id,item_key,ordinal) VALUES ('action-1','report-1','a1',0)");
        jdbc.update("INSERT INTO pm_agent_issue(id,task_id,agent_id,business_line_code,environment_code,domain,signature,title,severity,status,analysis_json,evidence_json,fix_json,first_run_id,last_run_id,first_seen_at,last_seen_at,version,created_at,updated_at) VALUES "
                + "('issue-keep','task-duty','agent-a','BL','PROD','SYSTEM_ALERT','sig-keep','问题','P0','ANALYZED','{}','{}',NULL,'run-done','run-done',NOW(),NOW(),0,NOW(),NOW()),"
                + "('issue-dup','task-dev','agent-a','BL','PROD','SYSTEM_ALERT','sig-keep','问题旧','P1','ANALYZED','{}','{}',NULL,'run-done','run-stuck',NOW(),NOW(),0,NOW(),'2026-01-01'),"
                + "('issue-fixing','task-dev','agent-a','BL','PROD','BUSINESS_MONITOR','sig-fix','修复中','P1','FIXING','{}','{}','{\"taskId\":\"task-dev\"}','run-stuck','run-stuck',NOW(),NOW(),0,NOW(),NOW()),"
                + "('issue-chat','task-duty','agent-a','','','CHAT','chat:abc','对话工单','P2','ANALYZED','{}','{}',NULL,'run-chat','run-chat',NOW(),NOW(),0,NOW(),NOW())");
        jdbc.update("INSERT INTO pm_intake_ai_development(id,intake_id,agent_task_id,execution_status) VALUES (1,277,'task-dev','SUCCEEDED'),(2,278,NULL,'FAILED')");
    }

    @Test
    void migrationMovesScheduleDropsTaskModeAndKeepsConversations() throws Exception {
        jdbc.execute("CREATE ALIAS IF NOT EXISTS SHA2 FOR 'cn.aslight.workhub.service.agent.AgentConversationSchema.sha2'");
        jdbc.execute("CREATE ALIAS IF NOT EXISTS JSON_VALUE_TEXT FOR 'cn.aslight.workhub.service.agent.AgentChatOnlySchema.jsonValueText'");
        AgentChatOnlySchema.applyFile(keepAlive, AgentChatOnlySchema.MIGRATION_FILE);

        // 员工：定时指令与预警地址迁到员工；没有职责执行任务的员工保持手动
        var a = jdbc.queryForMap("SELECT * FROM pm_agent_definition WHERE id='agent-a'");
        assertEquals("CRON", a.get("SCHEDULE_MODE"));
        assertEquals("0 0 9 * * *", a.get("CRON_EXPRESSION"));
        assertEquals(1, ((Number) a.get("SCHEDULE_ENABLED")).intValue());
        assertEquals("巡检智能柜\n\n数据范围：增量，只分析上次定时执行以来新增或变化的数据。", a.get("SCHEDULE_INSTRUCTION"));
        assertEquals("enc:secret", a.get("ALERT_WEBHOOK"));
        var b = jdbc.queryForMap("SELECT * FROM pm_agent_definition WHERE id='agent-b'");
        assertEquals("MANUAL", b.get("SCHEDULE_MODE"));
        assertNull(b.get("SCHEDULE_INSTRUCTION"));
        assertNull(b.get("ALERT_WEBHOOK"));
        // 规格里的 JSON null 经 JSON_UNQUOTE 得到字符串 'null'（开发库迁移时的实况）：主迁移之后就是这个值
        var c = jdbc.queryForMap("SELECT * FROM pm_agent_definition WHERE id='agent-c'");
        assertEquals("MANUAL", c.get("SCHEDULE_MODE"));
        assertEquals("null", c.get("ALERT_WEBHOOK"));
        assertEquals("null", c.get("SCHEDULE_INSTRUCTION"));
        // 订正迁移把这两个值改回空值（未配置），已配置的值不受影响
        AgentChatOnlySchema.applyFile(keepAlive, AgentChatOnlySchema.FIX_MIGRATION_FILE);
        c = jdbc.queryForMap("SELECT * FROM pm_agent_definition WHERE id='agent-c'");
        assertNull(c.get("ALERT_WEBHOOK"));
        assertNull(c.get("SCHEDULE_INSTRUCTION"));
        assertEquals("enc:secret", jdbc.queryForObject("SELECT alert_webhook FROM pm_agent_definition WHERE id='agent-a'", String.class));

        // 运行：任务轮次与缺少会话关联的轮次被删除，对话轮次保留；任务键消失，幂等键改为员工 + 触发键
        assertEquals(List.of("run-chat"), jdbc.queryForList("SELECT id FROM pm_agent_run", String.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_event", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns WHERE table_name='PM_AGENT_RUN' AND column_name IN ('TASK_ID','INTERACTION')", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns WHERE table_name='PM_AGENT_RUN' AND column_name='TOOL_TOKEN'", Integer.class));
        assertEquals("NO", jdbc.queryForObject("SELECT is_nullable FROM information_schema.columns WHERE table_name='PM_AGENT_RUN' AND column_name='CONVERSATION_ID'", String.class));

        // 会话与消息保留；回执消息保留文字并解除对任务轮次的引用
        assertEquals("USER", jdbc.queryForObject("SELECT source FROM pm_agent_conversation WHERE id='conv-1'", String.class));
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_message", Integer.class));
        assertNull(jdbc.queryForObject("SELECT run_id FROM pm_agent_message WHERE id='msg-3'", String.class));
        assertEquals("run-chat", jdbc.queryForObject("SELECT run_id FROM pm_agent_message WHERE id='msg-2'", String.class));

        // 报告与监测关联随任务轮次删除
        for (String table : List.of("pm_agent_report", "pm_agent_report_check", "pm_agent_report_finding", "pm_agent_report_evidence", "pm_agent_report_action", "pm_agent_monitor_run")) {
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class), table + " 应被清空");
        }
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns WHERE table_name='PM_AGENT_REPORT' AND column_name='TASK_ID'", Integer.class));

        // 工单：同签名去重保留最近发现的一条，修复中的退回开放，任务键取消
        assertEquals(List.of("issue-chat", "issue-fixing", "issue-keep"), jdbc.queryForList("SELECT id FROM pm_agent_issue ORDER BY id", String.class));
        var fixing = jdbc.queryForMap("SELECT * FROM pm_agent_issue WHERE id='issue-fixing'");
        assertEquals("OPEN", fixing.get("STATUS"));
        assertNull(fixing.get("FIX_JSON"));
        var kept = jdbc.queryForMap("SELECT * FROM pm_agent_issue WHERE id='issue-keep'");
        assertEquals("P0", kept.get("SEVERITY"));
        assertNull(kept.get("FIRST_RUN_ID"));
        assertNull(kept.get("LAST_RUN_ID"));
        assertEquals("run-chat", jdbc.queryForMap("SELECT * FROM pm_agent_issue WHERE id='issue-chat'").get("LAST_RUN_ID"));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns WHERE table_name='PM_AGENT_ISSUE' AND column_name='TASK_ID'", Integer.class));
        // 唯一键 (agent_id, signature) 以行为验证：同员工同签名不能再插入第二条（与元数据表的具体列名无关）
        assertThrows(org.springframework.dao.DuplicateKeyException.class, () -> jdbc.update("INSERT INTO pm_agent_issue(id,agent_id,business_line_code,environment_code,domain,signature,title,severity,status,analysis_json,evidence_json,first_seen_at,last_seen_at,version,created_at,updated_at) "
                + "VALUES ('issue-dup-again','agent-a','BL','PROD','SYSTEM_ALERT','sig-keep','重复','P1','ANALYZED','{}','{}',NOW(),NOW(),0,NOW(),NOW())"));

        // 提测 AI 开发：列改名，在途记录置为失败待重启
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns WHERE table_name='PM_INTAKE_AI_DEVELOPMENT' AND column_name='AGENT_TASK_ID'", Integer.class));
        assertEquals("FAILED", jdbc.queryForObject("SELECT execution_status FROM pm_intake_ai_development WHERE id=1", String.class));
        assertEquals("任务模式已下线，请重新启动 AI 开发", jdbc.queryForObject("SELECT execution_message FROM pm_intake_ai_development WHERE id=1", String.class));
        assertNull(jdbc.queryForObject("SELECT agent_conversation_id FROM pm_intake_ai_development WHERE id=1", String.class));
        // 早已失败且未关联任务的记录不改写
        assertNull(jdbc.queryForObject("SELECT execution_message FROM pm_intake_ai_development WHERE id=2", String.class));

        // 旧表、种子数据清理
        for (String table : LEGACY_ONLY_TABLES) {
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_name='" + table.toUpperCase() + "'", Integer.class), table + " 应被删除");
        }
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_name IN ('PM_AGENT_TASK','PM_AGENT_ARTIFACT')", Integer.class));
        assertEquals(List.of("agent:manage", "agent:task:operate", "agent:task:view", "agent:view"), jdbc.queryForList("SELECT permission_code FROM sys_permission ORDER BY permission_code", String.class));
        assertEquals(4, jdbc.queryForObject("SELECT COUNT(*) FROM sys_role_permission", Integer.class));
        assertEquals(List.of("DISPATCH"), jdbc.queryForList("SELECT id FROM pm_agent_dispatch_lock", String.class));
        assertEquals(List.of("AGENT_EXECUTION_DISPATCH"), jdbc.queryForList("SELECT job_code FROM sys_job_config", String.class));

        // AI 场景：两个步进场景软删，工位指引升版且 checksum 与模板一致
        assertEquals(Integer.valueOf(1), jdbc.queryForObject("SELECT is_delete FROM ai_use_case_config WHERE use_case_code='agent.api.step'", Integer.class));
        assertEquals(Integer.valueOf(1), jdbc.queryForObject("SELECT is_delete FROM ai_use_case_config WHERE use_case_code='agent.cli.step'", Integer.class));
        assertEquals(Integer.valueOf(0), jdbc.queryForObject("SELECT is_delete FROM ai_use_case_config WHERE use_case_code='agent.chat.context'", Integer.class));
        assertEquals(Integer.valueOf(3), jdbc.queryForObject("SELECT prompt_version FROM ai_use_case_config WHERE use_case_code='agent.chat.context'", Integer.class));
        var context = jdbc.queryForMap("SELECT prompt_template, prompt_checksum FROM ai_use_case_config WHERE use_case_code='agent.chat.context'");
        assertEquals(AgentChatOnlySchema.templateText(), context.get("PROMPT_TEMPLATE"));
        assertEquals(AgentConversationSchema.sha2(AgentChatOnlySchema.templateText(), 256), context.get("PROMPT_CHECKSUM"));
        assertTrue(AgentChatOnlySchema.templateText().contains("submit_report"));
        assertFalse(AgentChatOnlySchema.templateText().contains("${taskSpecification}"));
    }
}
