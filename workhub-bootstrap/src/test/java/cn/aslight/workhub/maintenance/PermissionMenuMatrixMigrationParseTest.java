package cn.aslight.workhub.maintenance;

import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.core.internal.parser.ParsingContext;
import org.flywaydb.core.internal.resource.StringResource;
import org.flywaydb.database.mysql.MySQLParser;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** REQ-7d8d38e3：权限菜单矩阵迁移只给 sys_permission 加两列并写入权限数据，不改其他表。 */
class PermissionMenuMatrixMigrationParseTest {
    private static final String MIGRATION = "V20261218_190000__permission_menu_matrix.sql";

    @Test
    void flywayMySqlParserAcceptsMigrationAndOnlyPermissionTablesChange() throws Exception {
        String sql;
        try (var input = getClass().getResourceAsStream("/db/schema/mysql/" + MIGRATION)) {
            sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        List<String> statements = statements();
        assertEquals(16, statements.size());
        assertTrue(statements.get(0).startsWith("ALTER TABLE `sys_permission` ADD COLUMN `visible`"));
        assertTrue(statements.get(1).startsWith("ALTER TABLE `sys_permission` ADD COLUMN `built_in`"));
        // 结构变更只有前两条；数据变更是定值 UPDATE 与带 NOT EXISTS 的 INSERT，可重复执行
        for (String statement : statements.subList(2, statements.size())) {
            assertTrue(statement.startsWith("UPDATE `sys_permission` SET") || statement.startsWith("INSERT INTO "), statement);
            if (statement.startsWith("INSERT INTO ")) {
                assertTrue(statement.contains("NOT EXISTS"), "插入必须带条件：" + statement);
            }
        }        for (String forbidden : List.of("CREATE TABLE", "DROP ", "TRUNCATE", "DELETE FROM")) {
            assertFalse(sql.toUpperCase().contains(forbidden), forbidden);
        }
        // 语句体只涉及权限点、角色授权、角色三张表
        for (String statement : statements) {
            for (String unrelated : List.of("sys_user", "sys_login_log", "sys_operation_log", "sys_config", "pm_")) {
                assertFalse(statement.contains(unrelated), unrelated);
            }
        }
    }

    private List<String> statements() throws Exception {
        String sql;
        try (var input = getClass().getResourceAsStream("/db/schema/mysql/" + MIGRATION)) {
            sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        var parser = new MySQLParser(new FluentConfiguration().placeholderReplacement(false), new ParsingContext());
        List<String> statements = new ArrayList<>();
        try (var iterator = parser.parse(new StringResource(sql))) {
            while (iterator.hasNext()) {
                // 解析器会把前置行注释并入语句；再把换行与缩进压成单个空格，便于按语句体断言。
                statements.add(iterator.next().getSql()
                        .replaceFirst("\\A(?:\\s*--[^\\n]*(?:\\n|$))*\\s*", "").strip().replaceAll("\\s+", " "));
            }
        }
        return statements;
    }
}
