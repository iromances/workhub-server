package cn.aslight.workhub.service.agent;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REQ-33693caf T-02：岗位恢复迁移在 H2（MODE=MySQL）下的验收——恢复被 REQ-e9ff9caf 软删的岗位字典、
 * agent.chat.context 升至 v6，两段都可重复执行。H2 缺少 SET @tpl := 与 SHA2 两个 MySQL 方言，测试内做等价替换
 * （:= 改 =、SHA2 以别名提供），语句语义不变；真实 MySQL 上的执行由发布时的 Flyway 完成。
 */
class AgentGenericEmployeeMigrationTest {
    private static final String MIGRATIONS = "../workhub-bootstrap/src/main/resources/db/schema/mysql/";
    private static final String MIGRATION = MIGRATIONS + "V20261222_100000__agent_generic_employee.sql";
    private static final String V5 = MIGRATIONS + "V20261219_120000__patrol_signal_prompt.sql";
    private static final Pattern TEMPLATE = Pattern.compile("SET @tpl := '([\\s\\S]*?)';");

    private Connection keepAlive;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=5000");
        keepAlive = source.getConnection();
        jdbc = new JdbcTemplate(source);
        jdbc.execute("CREATE TABLE dict(id BIGINT AUTO_INCREMENT PRIMARY KEY, dict_type VARCHAR(64), dict_desc VARCHAR(128), enum_code VARCHAR(128), "
                + "enum_desc VARCHAR(256), sort_order INT DEFAULT 0, create_time TIMESTAMP, create_by VARCHAR(64), modify_time TIMESTAMP, "
                + "modify_by VARCHAR(64), delete_time TIMESTAMP, delete_by VARCHAR(64), is_delete TINYINT DEFAULT 0, version INT DEFAULT 0)");
        jdbc.execute("CREATE TABLE ai_use_case_config(id BIGINT AUTO_INCREMENT PRIMARY KEY, use_case_code VARCHAR(100), prompt_template TEXT, "
                + "prompt_variables_desc TEXT, prompt_version INT, prompt_checksum VARCHAR(64), is_delete TINYINT(1) DEFAULT 0, "
                + "modify_time TIMESTAMP, modify_by VARCHAR(64))");
        // 存量形态：REQ-e9ff9caf 的迁移整体软删了 agentPosition；使用者自己删过一条、自己加过一条在用的；别的字典类型也有被同一账号删过的条目
        for (Object[] entry : new Object[][]{{"OPS", "运维", 60}, {"TEST", "测试", 50}, {"PM", "项目管理", 110}}) {
            deleted("agentPosition", "数字员工岗位", (String) entry[0], (String) entry[1], (Integer) entry[2], "flyway-agent-description");
        }
        deleted("agentPosition", "数字员工岗位", "CUSTOM", "使用者自己删的岗位", 900, "admin");
        jdbc.update("INSERT INTO dict(dict_type, dict_desc, enum_code, enum_desc, sort_order, is_delete) VALUES "
                + "('agentPosition', '数字员工岗位', 'EXTRA', '使用者自己加的在用岗位', 910, 0)");
        deleted("otherType", "别的字典类型", "X", "其他", 1, "flyway-agent-description");
        // 运行库现状：agent.chat.context 为 v5（未经管理员修改）
        String v5 = template(v5Sql());
        jdbc.update("INSERT INTO ai_use_case_config(use_case_code, prompt_template, prompt_variables_desc, prompt_version, prompt_checksum, is_delete, "
                + "modify_time, modify_by) VALUES ('agent.chat.context', ?, ?, 5, ?, 0, NOW(), 'flyway-patrol-signal')",
                v5, "[{\"name\":\"agentName\"}]", AgentConversationSchema.sha2(v5, 256));
    }

    @AfterEach
    void close() throws Exception {
        keepAlive.close();
    }

    private void deleted(String type, String typeDesc, String code, String desc, int sort, String by) {
        jdbc.update("INSERT INTO dict(dict_type, dict_desc, enum_code, enum_desc, sort_order, is_delete, delete_time, delete_by) VALUES "
                + "(?, ?, ?, ?, ?, 1, NOW(), ?)", type, typeDesc, code, desc, sort, by);
    }

    private int count(String type, int isDelete) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM dict WHERE dict_type = ? AND is_delete = ?", Integer.class, type, isDelete);
    }

    private static String migrationSql() {
        return read(MIGRATION).replace("\r\n", "\n");
    }

    private static String v5Sql() {
        return read(V5).replace("\r\n", "\n");
    }

    private static String read(String relative) {
        for (Path path : List.of(Path.of(relative), Path.of(relative.substring(3)))) {
            if (!Files.isRegularFile(path)) continue;
            try {
                return Files.readString(path, StandardCharsets.UTF_8);
            } catch (Exception ex) {
                throw new IllegalStateException("无法读取迁移文件: " + path.toAbsolutePath(), ex);
            }
        }
        throw new IllegalStateException("迁移文件不存在: " + relative);
    }

    private static String template(String sql) {
        var matcher = TEMPLATE.matcher(sql);
        assertTrue(matcher.find(), "迁移文本中应有提示词模板块");
        return matcher.group(1);
    }

    private void migrate() throws Exception {
        jdbc.execute("CREATE ALIAS IF NOT EXISTS SHA2 FOR 'cn.aslight.workhub.service.agent.AgentConversationSchema.sha2'");
        String sql = migrationSql().replace("SET @tpl := ", "SET @tpl = ");
        for (String forbidden : List.of("CREATE TABLE", "ALTER TABLE", "DROP ", "DELETE FROM", "TRUNCATE")) {
            assertFalse(sql.toUpperCase().contains(forbidden), "迁移不得改表结构或删除数据: " + forbidden);
        }
        ScriptUtils.executeSqlScript(keepAlive, new ByteArrayResource(sql.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void migrationRestoresOnlyThePositionsSoftDeletedByTheEarlierMigrationAndIsRepeatable() throws Exception {
        assertEquals(1, count("agentPosition", 0), "迁移前 agentPosition 只有使用者自己加的一条在用");
        int rows = jdbc.queryForObject("SELECT COUNT(*) FROM dict", Integer.class);

        migrate();

        assertEquals(4, count("agentPosition", 0), "恢复了 3 条被 REQ-e9ff9caf 软删的，加上原本在用的 1 条");
        for (String code : List.of("OPS", "TEST", "PM")) {
            var row = jdbc.queryForMap("SELECT is_delete, delete_by, delete_time FROM dict WHERE dict_type = 'agentPosition' AND enum_code = ?", code);
            assertEquals(0, ((Number) row.get("is_delete")).intValue(), code + " 应恢复");
            assertNull(row.get("delete_by"), code + " 的删除标记应清空");
            assertNull(row.get("delete_time"), code + " 的删除时间应清空");
        }
        var custom = jdbc.queryForMap("SELECT is_delete, delete_by FROM dict WHERE dict_type = 'agentPosition' AND enum_code = 'CUSTOM'");
        assertEquals(1, ((Number) custom.get("is_delete")).intValue(), "使用者自己删的岗位保持删除");
        assertEquals("admin", custom.get("delete_by"));
        assertEquals(1, jdbc.queryForObject("SELECT is_delete FROM dict WHERE dict_type = 'otherType' AND enum_code = 'X'", Integer.class),
                "别的字典类型不受影响");
        assertEquals(rows, jdbc.queryForObject("SELECT COUNT(*) FROM dict", Integer.class), "迁移不增删行");

        migrate();

        assertEquals(4, count("agentPosition", 0), "重复执行不改变结果");
        assertEquals(rows, jdbc.queryForObject("SELECT COUNT(*) FROM dict", Integer.class));
    }

    @Test
    void migrationUpgradesTheChatContextTemplateToV6OnlyAddingThePositionPlaceholderAndIsRepeatable() throws Exception {
        String v5 = template(v5Sql());
        String v6 = template(migrationSql());

        migrate();

        var row = jdbc.queryForMap("SELECT prompt_template, prompt_variables_desc, prompt_version, prompt_checksum, modify_by "
                + "FROM ai_use_case_config WHERE use_case_code = 'agent.chat.context'");
        String stored = (String) row.get("prompt_template");
        assertEquals(v6, stored, "落库的是迁移里的 v6 模板");
        assertEquals(6, ((Number) row.get("prompt_version")).intValue());
        assertEquals("flyway-agent-generic", row.get("modify_by"));
        assertEquals(AgentConversationSchema.sha2(v6, 256), row.get("prompt_checksum"), "checksum 应与模板 SHA-256 一致");
        assertTrue(((String) row.get("prompt_variables_desc")).contains("\"positionSection\""));
        // v6 相对 v5 只多一个岗位占位：去掉占位后与 v5 逐字相同，模板本身不写岗位文字
        assertEquals(v5, v6.replace("${positionSection}", ""));
        assertTrue(v6.startsWith("你是 WorkHub 上的数字员工「${agentName}」，按下述描述确定身份并开展工作。\n${positionSection}员工描述（说明"), v6.substring(0, 120));
        assertFalse(v6.contains("positionName"));
        assertFalse(v6.contains("岗位"));
        // v6 渲染时岗位段为空串，结果与 v5 逐字相同（AC-10 的模板侧保证）
        var definition = cn.aslight.workhub.service.ai.AiUseCaseDefinitions.require(cn.aslight.workhub.service.ai.AiUseCaseDefinitions.AGENT_CHAT_CONTEXT);
        var renderer = new cn.aslight.workhub.service.ai.AiPromptTemplateRenderer(new tools.jackson.databind.ObjectMapper());
        java.util.Map<String, Object> variables = java.util.Map.of("agentName", "甲", "agentInstructions", "描述",
                "scopeSummary", "范围", "platformGuide", "指南", "positionSection", "");
        assertEquals(renderer.render(v5, variables, definition), renderer.render(v6, variables, definition));

        migrate();

        assertEquals(6, jdbc.queryForObject("SELECT prompt_version FROM ai_use_case_config WHERE use_case_code = 'agent.chat.context'", Integer.class),
                "checksum 已一致，重复执行不再升版");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM ai_use_case_config", Integer.class));
    }
}
