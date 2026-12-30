package cn.aslight.workhub.service.test;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** REQ-e28a2785 T-01：验证测试权限码与 TESTER 角色迁移结构、幂等授权与回填。 */
class TestCollaborationEntryMigrationTest {
    private static final String MIGRATION = "V20261225_010000__test_collaboration_entry.sql";
    private static final List<String> TEST_CODES = List.of("test:auto-execute", "test:case:edit", "test:case:review", "test:case:view",
            "test:module:manage", "test:point:edit", "test:round:close", "test:round:operate", "test:round:view");

    @Test
    void migrationRegistersPermissionsRoleAndBackfillsIdempotently() throws Exception {
        String sql = TestMigrationTestSupport.migrationSql(MIGRATION);
        assertFalse(sql.toUpperCase().contains("DROP TABLE"), "迁移脚本不得包含删表语句");

        JdbcTemplate jdbc = freshDatabase();
        try (var connection = jdbc.getDataSource().getConnection()) {
            // 既有权限：迁移给 TESTER 的基础权限要在库里存在才会被授出去
            jdbc.update("INSERT INTO sys_permission (permission_code, permission_type) VALUES "
                    + "('intake:view', 'DIR'), ('intake:record:view', 'MENU'), ('intake:stage:operate', 'BUTTON'), "
                    + "('agent:view', 'MENU'), ('agent:task:operate', 'BUTTON'), ('demand:ticket:view', 'MENU')");
            jdbc.execute("INSERT INTO sys_role (id, role_code) VALUES (1, 'SUPER_ADMIN'), (2, 'SYSTEM_ADMIN'), (17, 'DEV'), (18, 'DEMAND_HANDLER')");
            // DEV 已有需求清单；DEMAND_HANDLER 与需求管理无关
            jdbc.execute("INSERT INTO sys_role_permission VALUES (17, 'intake:record:view')");

            TestMigrationTestSupport.apply(jdbc, MIGRATION);
            int permissions = count(jdbc, "SELECT COUNT(*) FROM sys_permission WHERE permission_code LIKE 'test:%'");
            int testerGrants = count(jdbc, "SELECT COUNT(*) FROM sys_role_permission rp JOIN sys_role r ON r.id = rp.role_id WHERE r.role_code = 'TESTER'");
            int rolePermissionRows = count(jdbc, "SELECT COUNT(*) FROM sys_role_permission");
            TestMigrationTestSupport.apply(jdbc, MIGRATION);

            // 重跑不产生任何重复行
            assertEquals(9, permissions);
            assertEquals(permissions, count(jdbc, "SELECT COUNT(*) FROM sys_permission WHERE permission_code LIKE 'test:%'"));
            assertEquals(rolePermissionRows, count(jdbc, "SELECT COUNT(*) FROM sys_role_permission"));
            assertEquals(testerGrants, count(jdbc, "SELECT COUNT(*) FROM sys_role_permission rp JOIN sys_role r ON r.id = rp.role_id WHERE r.role_code = 'TESTER'"));
            assertEquals(1, count(jdbc, "SELECT COUNT(*) FROM sys_role WHERE role_code = 'TESTER'"));

            // 菜单挂在需求管理目录下，操作权限挂在菜单下
            assertEquals("用例库", jdbc.queryForObject("SELECT permission_name FROM sys_permission WHERE permission_code = 'test:case:view'", String.class));
            assertEquals("MENU/intake:view//demands/cases", jdbc.queryForObject(
                    "SELECT CONCAT(permission_type, '/', parent_code, '/', route_path) FROM sys_permission WHERE permission_code = 'test:case:view'", String.class));
            assertEquals(8, count(jdbc, "SELECT COUNT(*) FROM sys_permission WHERE permission_code LIKE 'test:%' AND permission_type = 'BUTTON' AND parent_code = 'test:case:view'"));

            // 测试人员角色：阶段推进与派任务都在，全部测试权限也在
            List<String> tester = jdbc.queryForList(
                    "SELECT rp.permission_code FROM sys_role_permission rp JOIN sys_role r ON r.id = rp.role_id WHERE r.role_code = 'TESTER' ORDER BY rp.permission_code", String.class);
            assertEquals(6 + TEST_CODES.size(), tester.size());
            assertTrue(tester.containsAll(List.of("intake:stage:operate", "agent:task:operate")));
            assertTrue(tester.containsAll(TEST_CODES));
            assertEquals("BUILT_IN/测试人员", jdbc.queryForObject("SELECT CONCAT(role_type, '/', role_name) FROM sys_role WHERE role_code = 'TESTER'", String.class));

            // 两个管理员角色各拿到全部测试权限
            for (long roleId : List.of(1L, 2L)) {
                assertEquals(TEST_CODES, jdbc.queryForList(
                        "SELECT permission_code FROM sys_role_permission WHERE role_id = ? AND permission_code LIKE 'test:%' ORDER BY permission_code", String.class, roleId));
            }

            // 回填：能看需求清单的 DEV 拿到需求管理目录和测试页签的只读权限，没有任何操作权限；与需求管理无关的角色不被触及
            List<String> dev = jdbc.queryForList("SELECT permission_code FROM sys_role_permission WHERE role_id = 17 ORDER BY permission_code", String.class);
            assertEquals(List.of("intake:record:view", "intake:view", "test:case:view", "test:round:view"), dev);
            assertEquals(0, count(jdbc, "SELECT COUNT(*) FROM sys_role_permission WHERE role_id = 18"));
        }
    }

    @Test
    void rerunKeepsExistingPermissionNameAndOrder() throws Exception {
        // 换环境时库里已有同名权限码：迁移不覆盖它的名称和排序
        JdbcTemplate jdbc = freshDatabase();
        try (var connection = jdbc.getDataSource().getConnection()) {
            jdbc.update("INSERT INTO sys_permission VALUES ('test:case:view', '回归用例', 'MENU', 'intake:view', '/demands/cases', 99, 1, NULL)");
            TestMigrationTestSupport.apply(jdbc, MIGRATION);

            assertEquals("回归用例", jdbc.queryForObject("SELECT permission_name FROM sys_permission WHERE permission_code = 'test:case:view'", String.class));
            assertEquals(Integer.valueOf(99), jdbc.queryForObject("SELECT sort_order FROM sys_permission WHERE permission_code = 'test:case:view'", Integer.class));
            assertEquals(9, count(jdbc, "SELECT COUNT(*) FROM sys_permission WHERE permission_code LIKE 'test:%'"));
        }
    }

    private static JdbcTemplate freshDatabase() {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.execute("CREATE TABLE sys_permission (permission_code VARCHAR(128) PRIMARY KEY, permission_name VARCHAR(128), permission_type VARCHAR(32), parent_code VARCHAR(128), route_path VARCHAR(255), sort_order INT, enabled TINYINT, remark VARCHAR(255))");
        jdbc.execute("CREATE TABLE sys_role (id BIGINT AUTO_INCREMENT PRIMARY KEY, role_code VARCHAR(64), role_name VARCHAR(64), role_type VARCHAR(32), enabled TINYINT, built_in TINYINT, remark VARCHAR(255))");
        jdbc.execute("CREATE TABLE sys_role_permission (role_id BIGINT, permission_code VARCHAR(128))");
        return jdbc;
    }

    private static int count(JdbcTemplate jdbc, String sql) {
        return jdbc.queryForObject(sql, Integer.class);
    }
}
