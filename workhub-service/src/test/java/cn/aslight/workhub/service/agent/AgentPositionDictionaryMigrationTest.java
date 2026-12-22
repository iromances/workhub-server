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
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REQ-d19d2973 T-01：岗位字典下线「后端开发」「前端开发」「移动开发」的迁移在 H2（MODE=MySQL）下的验收——
 * 只软删 agentPosition 的 BACKEND、FRONTEND、MOBILE，FULL_STACK 与其余岗位不动，可重复执行。脚本只有标准 UPDATE，
 * 不需要方言替换；真实 MySQL 上的执行由应用启动时的 Flyway 完成。
 */
class AgentPositionDictionaryMigrationTest {
    private static final String MIGRATION = "../workhub-bootstrap/src/main/resources/db/schema/mysql/"
            + "V20261222_120000__agent_position_remove_dev_split.sql";
    /** V20261116_170000 种子的 22 条，顺序即 sort_order。 */
    private static final List<String> SEED = List.of("FULL_STACK", "BACKEND", "FRONTEND", "MOBILE", "TEST", "OPS", "DBA", "SECURITY",
            "DATA", "ARCHITECT", "PM", "SUPPORT", "PRODUCT", "OPERATION", "FINANCE", "RISK", "LEGAL", "CUSTOMER_SERVICE", "HR",
            "ADMIN", "SALES", "MARKETING");
    private static final List<String> REMOVED = List.of("BACKEND", "FRONTEND", "MOBILE");
    private static final List<String> KEPT = Stream.concat(SEED.stream().filter(code -> !REMOVED.contains(code)), Stream.of("EXTRA")).toList();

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
        // 运行库现状：22 条岗位全部在用；使用者自己加了一条在用的；别的字典类型里有同码的条目
        for (int i = 0; i < SEED.size(); i++) active(SEED.get(i), (i + 1) * 10);
        active("EXTRA", 900);
        jdbc.update("INSERT INTO dict(dict_type, dict_desc, enum_code, enum_desc, sort_order) VALUES ('otherType', '别的字典类型', 'BACKEND', '其他', 1)");
    }

    @AfterEach
    void close() throws Exception {
        keepAlive.close();
    }

    private void active(String code, int sortOrder) {
        jdbc.update("INSERT INTO dict(dict_type, dict_desc, enum_code, enum_desc, sort_order) VALUES ('agentPosition', '数字员工岗位', ?, ?, ?)",
                code, code, sortOrder);
    }

    /** 在用岗位，按字典排序（选项接口返回的顺序）。 */
    private List<String> activePositions() {
        return jdbc.queryForList("SELECT enum_code FROM dict WHERE dict_type = 'agentPosition' AND is_delete = 0 ORDER BY sort_order",
                String.class);
    }

    private List<String> removedByMigration() {
        return jdbc.queryForList("SELECT enum_code FROM dict WHERE dict_type = 'agentPosition' AND delete_by = 'flyway-agent-position' "
                + "ORDER BY enum_code", String.class);
    }

    private List<?> snapshot() {
        return jdbc.queryForList("SELECT dict_type, enum_code, is_delete, delete_by, delete_time FROM dict ORDER BY dict_type, enum_code");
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

    private void migrate() throws Exception {
        String sql = read(MIGRATION).replace("\r\n", "\n");
        for (String forbidden : List.of("CREATE TABLE", "ALTER TABLE", "DROP ", "DELETE FROM", "TRUNCATE")) {
            assertFalse(sql.toUpperCase().contains(forbidden), "迁移不得改表结构或删除数据: " + forbidden);
        }
        ScriptUtils.executeSqlScript(keepAlive, new ByteArrayResource(sql.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void removesOnlyTheThreeDevelopmentPositionsAndKeepsFullStack() throws Exception {
        assertEquals(SEED.size() + 1, activePositions().size(), "迁移前 22 条种子加使用者加的 1 条都在用");
        int rows = jdbc.queryForObject("SELECT COUNT(*) FROM dict", Integer.class);

        migrate();

        assertEquals(KEPT, activePositions(), "在用项只少了三条，其余顺序不变");
        assertEquals(List.of("FULL_STACK"), KEPT.stream().filter(code -> code.equals("FULL_STACK") || REMOVED.contains(code)).toList(),
                "开发类岗位只剩全栈开发");
        assertEquals(REMOVED, removedByMigration(), "三条由本次迁移软删");
        for (String code : REMOVED) {
            var row = jdbc.queryForMap("SELECT is_delete, delete_by, delete_time FROM dict WHERE dict_type = 'agentPosition' AND enum_code = ?", code);
            assertEquals(1, ((Number) row.get("is_delete")).intValue(), code + " 应软删");
            assertEquals("flyway-agent-position", row.get("delete_by"), code + " 的删除标记");
            assertNotNull(row.get("delete_time"), code + " 的删除时间");
        }
        var fullStack = jdbc.queryForMap("SELECT is_delete, delete_by, delete_time FROM dict WHERE dict_type = 'agentPosition' AND enum_code = 'FULL_STACK'");
        assertEquals(0, ((Number) fullStack.get("is_delete")).intValue(), "全栈开发保留");
        assertNull(fullStack.get("delete_by"));
        assertEquals(0, jdbc.queryForObject("SELECT is_delete FROM dict WHERE dict_type = 'otherType' AND enum_code = 'BACKEND'", Integer.class),
                "别的字典类型里的同码不受影响");
        assertEquals(rows, jdbc.queryForObject("SELECT COUNT(*) FROM dict", Integer.class), "软删不增删行");
    }

    @Test
    void repeatingTheMigrationChangesNothing() throws Exception {
        migrate();
        var first = snapshot();
        assertTrue(first.size() > SEED.size());

        migrate();

        assertEquals(first, snapshot(), "重复执行不改变任何一行");
        assertEquals(REMOVED, removedByMigration());
    }

    @Test
    void keepsTheDeletionTheUserMadeThemselves() throws Exception {
        // 迁移前使用者已自己删过「后端开发」：保留原删除标记，迁移只处理仍在用的两条
        jdbc.update("UPDATE dict SET is_delete = 1, delete_time = NOW(), delete_by = 'admin' WHERE dict_type = 'agentPosition' AND enum_code = 'BACKEND'");

        migrate();

        assertEquals("admin", jdbc.queryForObject("SELECT delete_by FROM dict WHERE dict_type = 'agentPosition' AND enum_code = 'BACKEND'", String.class));
        assertEquals(List.of("FRONTEND", "MOBILE"), removedByMigration(), "迁移只软删仍在用的两条");
        assertEquals(KEPT, activePositions());
    }
}
