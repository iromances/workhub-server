package cn.aslight.workhub.service.agent;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REQ-5e0a9e11 T-01：会话迁移在 H2（MODE=MySQL）下的验收——结构可应用、
 * 存量运行 interaction 回填为 TASK、agent.chat.context 场景行 guarded 插入可重复执行。
 * H2 缺少 SET @tpl := 与 SHA2 两个 MySQL 方言，测试内做等价替换（:= 改 =、SHA2 以别名提供），语句语义不变。
 */
class AgentConversationMigrationTest {
    private Connection keepAlive;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=5000");
        keepAlive = source.getConnection();
        jdbc = new JdbcTemplate(source);
        // 迁移前基线：权限表（V20261104 的种子依赖）与 ai 场景表的最小结构。
        jdbc.execute("CREATE TABLE sys_permission(permission_code VARCHAR(100) PRIMARY KEY,permission_name VARCHAR(100),permission_type VARCHAR(30),parent_code VARCHAR(100),route_path VARCHAR(200),sort_order INT,enabled INT,remark VARCHAR(500))");
        jdbc.execute("CREATE TABLE sys_role(id BIGINT PRIMARY KEY,role_code VARCHAR(100))");
        jdbc.execute("CREATE TABLE sys_role_permission(role_id BIGINT,permission_code VARCHAR(100),UNIQUE(role_id,permission_code))");
        ScriptUtils.executeSqlScript(keepAlive, new FileSystemResource(
                "../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261104_014200__add_agent_workbench.sql"));
        jdbc.update("INSERT INTO pm_agent_run(id,task_id,agent_id,trigger_key,requested_by,configuration_json,specification_json,"
                + "provider_binding_json,status,step_count,elapsed_millis,cancel_requested,version,created_at,updated_at) "
                + "VALUES ('legacy-run','task','agent','legacy','owner','{}','{}','{}','COMPLETED',0,0,false,0,NOW(),NOW())");
        jdbc.execute("CREATE TABLE ai_provider_config(id BIGINT PRIMARY KEY)");
        jdbc.execute("CREATE TABLE ai_use_case_config(id BIGINT AUTO_INCREMENT PRIMARY KEY, use_case_code VARCHAR(100), "
                + "use_case_name VARCHAR(100), domain VARCHAR(30), description VARCHAR(500), provider_config_id BIGINT, "
                + "model VARCHAR(128), reasoning_level VARCHAR(30), speed_mode VARCHAR(30), timeout_seconds INT, "
                + "json_schema_enabled INT, schema_classpath VARCHAR(500), prompt_template TEXT, "
                + "prompt_variables_desc VARCHAR(2000), prompt_version INT, prompt_checksum VARCHAR(64), enabled INT, remark VARCHAR(500))");
    }

    @AfterEach
    void close() throws Exception {
        keepAlive.close();
    }

    @Test
    void migrationAppliesBackfillsTaskAndSeedsSceneIdempotently() throws Exception {
        // 结构部分（三张新表 + pm_agent_run 新列与索引；ALTER 拆分见 AgentConversationSchema）
        AgentConversationSchema.apply(keepAlive);
        assertEquals("TASK", jdbc.queryForObject("SELECT interaction FROM pm_agent_run WHERE id='legacy-run'", String.class),
                "存量运行的 interaction 应回填为 TASK");
        assertNull(jdbc.queryForObject("SELECT conversation_id FROM pm_agent_run WHERE id='legacy-run'", String.class));
        assertNull(jdbc.queryForObject("SELECT message_id FROM pm_agent_run WHERE id='legacy-run'", String.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_conversation", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_message", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_deliverable", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_run", Integer.class));

        // 场景部分：guarded 插入首次落一行，重复执行不重复（可重复启动语义）
        executeScene();
        assertEquals(1, jdbc.queryForObject("SELECT enabled FROM ai_use_case_config WHERE use_case_code='agent.chat.context'", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT prompt_version FROM ai_use_case_config WHERE use_case_code='agent.chat.context'", Integer.class));
        assertEquals(AgentConversationSchema.sha2(templateText(), 256),
                jdbc.queryForObject("SELECT prompt_checksum FROM ai_use_case_config WHERE use_case_code='agent.chat.context'", String.class),
                "场景 checksum 应与模板 SHA-256 一致");
        executeScene();
        executeScene();
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM ai_use_case_config WHERE use_case_code='agent.chat.context'", Integer.class),
                "重复执行不得重复落场景行");
    }

    private void executeScene() {
        jdbc.execute("CREATE ALIAS IF NOT EXISTS SHA2 FOR 'cn.aslight.workhub.service.agent.AgentConversationSchema.sha2'");
        // H2 不支持 SET @tpl := 赋值语法，等价替换为 =（MySQL 两者等价）。
        String scene = AgentConversationSchema.sceneText().replace("SET @tpl := ", "SET @tpl = ");
        ScriptUtils.executeSqlScript(keepAlive, new ByteArrayResource(scene.getBytes(StandardCharsets.UTF_8)));
    }

    /**
     * 与 V20261128 迁移中 @tpl 一致的模板文本：从被测迁移自身的场景文本截取（同口径正则），
     * 而不是 TestPromptTemplates 的最新版——agent.chat.context 后续已由 V20261202 升版，本测试只验证首版种子。
     */
    private String templateText() {
        var matcher = java.util.regex.Pattern.compile("SET @tpl := '([\\s\\S]*?)';").matcher(AgentConversationSchema.sceneText());
        assertTrue(matcher.find(), "迁移文本中应有提示词模板块");
        return matcher.group(1);
    }
}
