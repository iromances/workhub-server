package cn.aslight.workhub.maintenance;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/**
 * REQ-8537152e v1.16 T-32：巡检中心菜单迁移——新增菜单权限点、授予超管、给有工单中心查看权限的角色补齐。
 * 全部是带条件的定值写入，不改表结构。在 H2 上的实际执行、授权补齐与重复执行由服务层的测试覆盖
 * （PatrolCenterMenuMigrationTest），这里只验证 Flyway 的 MySQL 解析器能解析、语句与约定一致。
 */
class PatrolCenterMenuMigrationParseTest {
    private static final String MIGRATION = "/db/schema/mysql/V20261221_120000__patrol_center_menu.sql";

    @Test
    void flywayMySqlParserAcceptsThreeConditionalInsertsIntoPermissionTablesOnly() throws Exception {
        List<String> statements = MigrationScripts.statements(MIGRATION);
        assertEquals(3, statements.size(), "一条权限点插入、超管授权、授权补齐：" + statements);

        String menu = normalized(statements.get(0));
        assertTrue(menu.startsWith("INSERT INTO `sys_permission` (`permission_code`, `permission_name`, `permission_type`, "
                + "`parent_code`, `route_path`, `sort_order`, `enabled`, `remark`)"), menu);
        assertTrue(menu.contains("SELECT 'agent:patrol-center:view' AS `permission_code`, '巡检中心' AS `permission_name`, "
                + "'MENU' AS `permission_type`, 'agent-team:view' AS `parent_code`, '/agents/patrol-center' AS `route_path`, "
                + "17 AS `sort_order`"), menu);
        assertTrue(menu.contains("WHERE NOT EXISTS ( SELECT 1 FROM `sys_permission` existing"), menu);

        String superAdmin = normalized(statements.get(1));
        assertTrue(superAdmin.startsWith("INSERT INTO `sys_role_permission` (`role_id`, `permission_code`)"), superAdmin);
        assertTrue(superAdmin.contains("WHERE r.`role_code` = 'SUPER_ADMIN'"), superAdmin);

        String backfill = normalized(statements.get(2));
        assertTrue(backfill.startsWith("INSERT INTO `sys_role_permission` (`role_id`, `permission_code`)"), backfill);
        assertTrue(backfill.contains("SELECT 'demand:ticket:view' AS `source_permission_code`, "
                + "'agent:patrol-center:view' AS `permission_code`"), backfill);

        for (String statement : statements) {
            String normalized = normalized(statement);
            assertTrue(normalized.contains("NOT EXISTS"), "写入必须带条件：" + statement);
            for (String forbidden : List.of("ALTER TABLE", "CREATE TABLE", "DROP ", "TRUNCATE", "DELETE ", "UPDATE ")) {
                assertFalse(normalized.toUpperCase(Locale.ROOT).contains(forbidden), "不改结构、不删不改：" + forbidden);
            }
            // 语句只涉及权限点、角色、角色授权三张表
            for (String unrelated : List.of("sys_user", "sys_login_log", "sys_operation_log", "sys_config", "pm_", "ops_")) {
                assertFalse(statement.contains(unrelated), unrelated);
            }
        }
    }

    @Test
    void moveToOpsChangesOnlyMenuPlacementAndDirectoryGrants() throws Exception {
        var sql = MigrationScripts.statements("/db/schema/mysql/V20261227_190000__move_patrol_menus_to_ops.sql")
                .stream().map(PatrolCenterMenuMigrationParseTest::normalized).toList();
        assertEquals(2, sql.size());
        assertTrue(sql.getFirst().startsWith("UPDATE sys_permission SET parent_code = 'ops:view'"));
        assertTrue(sql.getFirst().contains("WHERE permission_type = 'MENU' AND parent_code = 'agent-team:view'"));
        assertTrue(sql.getLast().startsWith("INSERT INTO sys_role_permission"));
        assertTrue(sql.getLast().contains("AND NOT EXISTS"));
    }

    /** 去掉注释，把换行与缩进压成单个空格：解析器会把前置的行注释并入语句。 */
    private static String normalized(String statement) {
        return statement.replaceAll("--[^\\n]*", "").replaceAll("\\s+", " ").strip();
    }
}
