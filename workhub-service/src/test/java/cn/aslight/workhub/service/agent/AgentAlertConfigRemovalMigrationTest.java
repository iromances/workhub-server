package cn.aslight.workhub.service.agent;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * REQ-33693caf T-03：数字员工去掉预警配置的迁移在 H2（MODE=MySQL）下的验收——清掉员工定义与运行快照里的三个旧键、
 * 删除预警地址列，两条 UPDATE 可重复执行。H2 没有 JSON_VALID、JSON_CONTAINS_PATH、JSON_REMOVE，以别名提供等价实现
 * （{@link AlertConfigRemovalSchema}）；真实 MySQL 上 JSON 函数输出的键顺序由 MySQL 决定，可能与原文不同，测试里不断言。
 */
class AgentAlertConfigRemovalMigrationTest {
    private static final String MIGRATION = "../workhub-bootstrap/src/main/resources/db/schema/mysql/"
            + "V20261222_110000__agent_employee_without_alert_config.sql";
    /** 运行库里巡检助手的配置形态（键顺序同运行库）。 */
    private static final String PATROL = "{\"name\":\"a\",\"model\":null,\"scopes\":[{\"businessLineCode\":\"BL000001\",\"environmentCode\":\"PROD\"}],"
            + "\"alertLevel\":\"P0\",\"description\":\"d\",\"alertChannels\":[\"INBOX\"],\"providerConfigId\":3,\"maxConcurrentRuns\":1}";
    private static final String PATROL_CLEANED = "{\"name\":\"a\",\"model\":null,\"scopes\":[{\"businessLineCode\":\"BL000001\",\"environmentCode\":\"PROD\"}],"
            + "\"description\":\"d\",\"providerConfigId\":3}";
    /** 「研发工程师」的形态：只有并行轮次这一个旧键。 */
    private static final String ENGINEER = "{\"name\":\"b\",\"model\":null,\"scopes\":[],\"description\":\"d\",\"providerConfigId\":3,\"maxConcurrentRuns\":1}";
    private static final String ENGINEER_CLEANED = "{\"name\":\"b\",\"model\":null,\"scopes\":[],\"description\":\"d\",\"providerConfigId\":3}";
    /** 新版页面保存后的形态：没有任何旧键。 */
    private static final String CURRENT = "{\"name\":\"c\",\"description\":\"d\",\"providerConfigId\":3,\"model\":null,\"scopes\":[],\"position\":null}";

    private Connection keepAlive;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=5000");
        keepAlive = source.getConnection();
        jdbc = new JdbcTemplate(source);
        // 两张表都按 V20261104_014200 与 V20261210_233000 之后的形态：配置是 LONGTEXT，员工表带 V20261210_233000 加的预警地址列
        jdbc.execute("CREATE TABLE pm_agent_definition(id VARCHAR(36) PRIMARY KEY, name VARCHAR(128), configuration_json LONGTEXT NOT NULL, "
                + "enabled TINYINT(1) DEFAULT 0, alert_webhook VARCHAR(600) NULL)");
        jdbc.execute("CREATE TABLE pm_agent_run(id VARCHAR(36) PRIMARY KEY, agent_id VARCHAR(36), configuration_json LONGTEXT NOT NULL)");
        jdbc.update("INSERT INTO pm_agent_definition(id, name, configuration_json, alert_webhook) VALUES "
                + "('a', 'a', ?, NULL), ('b', 'b', ?, NULL), ('c', 'c', ?, NULL), ('bad', 'bad', 'not json alertLevel', NULL)",
                PATROL, ENGINEER, CURRENT);
        jdbc.update("INSERT INTO pm_agent_run(id, agent_id, configuration_json) VALUES "
                + "('run-a', 'a', ?), ('run-b', 'b', ?), ('run-c', 'c', ?), ('run-bad', 'bad', '{broken')",
                PATROL, ENGINEER, CURRENT);
        jdbc.execute("CREATE ALIAS IF NOT EXISTS JSON_VALID FOR 'cn.aslight.workhub.service.agent.AlertConfigRemovalSchema.jsonValid'");
        jdbc.execute("CREATE ALIAS IF NOT EXISTS JSON_CONTAINS_PATH FOR 'cn.aslight.workhub.service.agent.AlertConfigRemovalSchema.jsonContainsPath'");
        jdbc.execute("CREATE ALIAS IF NOT EXISTS JSON_REMOVE FOR 'cn.aslight.workhub.service.agent.AlertConfigRemovalSchema.jsonRemove'");
    }

    @AfterEach
    void close() throws Exception {
        keepAlive.close();
    }

    @Test
    void legacyKeysAreRemovedFromBothTablesAndTheWebhookColumnIsDropped() throws Exception {
        List<String> statements = statements();
        assertEquals(3, statements.size(), "两条清旧键的 UPDATE 加一条删列");
        statements.forEach(jdbc::execute);

        // 按 id 排序是 a、b、bad、c；不是 JSON 的行原样不动
        assertEquals(List.of(PATROL_CLEANED, ENGINEER_CLEANED, "not json alertLevel", CURRENT),
                jdbc.queryForList("SELECT configuration_json FROM pm_agent_definition ORDER BY id", String.class));
        assertEquals(List.of(PATROL_CLEANED, ENGINEER_CLEANED, "{broken", CURRENT),
                jdbc.queryForList("SELECT configuration_json FROM pm_agent_run ORDER BY id", String.class));
        List<String> columns = jdbc.query("SELECT * FROM pm_agent_definition", rs -> {
            var meta = rs.getMetaData();
            var names = new java.util.ArrayList<String>();
            for (int i = 1; i <= meta.getColumnCount(); i++) names.add(meta.getColumnName(i).toLowerCase());
            return names;
        });
        assertFalse(columns.contains("alert_webhook"), columns.toString());
        assertEquals(List.of("id", "name", "configuration_json", "enabled"), columns);
    }

    @Test
    void clearingTheLegacyKeysCanBeRepeatedWithoutChangingAnything() throws Exception {
        List<String> statements = statements();
        jdbc.execute(statements.get(0));
        jdbc.execute(statements.get(1));
        var afterFirst = List.of(configurationOf("pm_agent_definition"), configurationOf("pm_agent_run"));

        jdbc.execute(statements.get(0));
        jdbc.execute(statements.get(1));

        assertEquals(afterFirst, List.of(configurationOf("pm_agent_definition"), configurationOf("pm_agent_run")));
    }

    private List<String> configurationOf(String table) {
        return jdbc.queryForList("SELECT configuration_json FROM " + table + " ORDER BY id", String.class);
    }

    /**
     * 按分号拆出迁移里的语句（开头的注释块跟着第一条语句，末尾只剩空白）。
     * H2 里 CAST(x AS CHAR) 是定长 1 个字符，MySQL 是变长字符串；测试里换成 VARCHAR，语句其余不变。
     */
    private static List<String> statements() throws Exception {
        String sql = Files.readString(Path.of(MIGRATION), StandardCharsets.UTF_8).replace(" AS CHAR)", " AS VARCHAR)");
        var statements = new java.util.ArrayList<String>();
        for (String part : sql.split(";")) {
            if (!part.isBlank()) statements.add(part.strip());
        }
        return statements;
    }
}
