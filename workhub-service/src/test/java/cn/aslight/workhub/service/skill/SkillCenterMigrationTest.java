package cn.aslight.workhub.service.skill;

import cn.aslight.workhub.service.test.TestMigrationTestSupport;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * REQ-e28a2785 T-11：技能中心的建表迁移在 H2 上可执行、可重跑，权限码与授权符合 Design 3.2。
 * 标记 TESTHUB_SKILL_SEED_BEGIN 之后是四个技能的长文本（用户变量写法 H2 不支持），这里只执行标记之前的部分；
 * 初始技能的内容另有脚本和 TestHub 原文逐字比对。
 * V20261227_200000 把这三个权限点备注里的「公司技能」改叫「公开技能」，也在这里验证。
 */
class SkillCenterMigrationTest {
    private static final String MIGRATION = "V20261225_010200__skill_center.sql";
    private static final String SEED_MARKER = "-- TESTHUB_SKILL_SEED_BEGIN";

    @Test
    void migrationCreatesTablesAndGrantsIdempotently() throws Exception {
        String sql = TestMigrationTestSupport.migrationSql(MIGRATION);
        assertFalse(sql.toUpperCase().contains("DROP TABLE"), "迁移脚本不得包含删表语句");
        assertTrue(sql.contains(SEED_MARKER), "长文本初始数据必须在标记之后，H2 测试只执行标记之前的部分");

        JdbcTemplate jdbc = freshDatabase();
        try (var connection = jdbc.getDataSource().getConnection()) {
            jdbc.execute("INSERT INTO sys_role (id, role_code) VALUES (1, 'SUPER_ADMIN'), (2, 'SYSTEM_ADMIN'), (17, 'TESTER'), (18, 'DEV')");
            String head = TestMigrationTestSupport.beforeLine(sql, SEED_MARKER);
            TestMigrationTestSupport.applySql(jdbc, head);
            TestMigrationTestSupport.applySql(jdbc, head);

            List<String> tables = jdbc.queryForList(
                    "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public' AND table_name LIKE 'pm_skill%' ORDER BY table_name", String.class);
            assertEquals(List.of("pm_skill", "pm_skill_ref", "pm_skill_version"), tables, "重跑不产生重复的表");

            assertEquals(List.of("skill:edit", "skill:manage", "skill:view"), jdbc.queryForList(
                    "SELECT permission_code FROM sys_permission WHERE permission_code LIKE 'skill:%' ORDER BY permission_code", String.class));
            // 顶层菜单没有上级：类型 / 上级（空） / 路由
            assertEquals("MENU///skills", jdbc.queryForObject(
                    "SELECT CONCAT(permission_type, '/', parent_code, '/', route_path) FROM sys_permission WHERE permission_code = 'skill:view'", String.class));
            assertEquals(2, count(jdbc, "SELECT COUNT(*) FROM sys_permission WHERE parent_code = 'skill:view' AND permission_type = 'BUTTON'"));

            // 两个管理员角色拿到全部三个码；测试人员只看不带管理
            for (long roleId : List.of(1L, 2L)) {
                assertEquals(List.of("skill:edit", "skill:manage", "skill:view"), jdbc.queryForList(
                        "SELECT permission_code FROM sys_role_permission WHERE role_id = ? ORDER BY permission_code", String.class, roleId));
            }
            assertEquals(List.of("skill:edit", "skill:view"), jdbc.queryForList(
                    "SELECT permission_code FROM sys_role_permission WHERE role_id = 17 ORDER BY permission_code", String.class));
            assertEquals(0, count(jdbc, "SELECT COUNT(*) FROM sys_role_permission WHERE role_id = 18"));
            assertEquals(8, count(jdbc, "SELECT COUNT(*) FROM sys_role_permission"), "重跑不产生重复授权");
        }
    }

    @Test
    void tablesHaveExpectedDefaultsAndUniqueKeys() throws Exception {
        String sql = TestMigrationTestSupport.migrationSql(MIGRATION);
        JdbcTemplate jdbc = freshDatabase();
        try (var connection = jdbc.getDataSource().getConnection()) {
            TestMigrationTestSupport.applySql(jdbc, TestMigrationTestSupport.beforeLine(sql, SEED_MARKER));

            jdbc.update("INSERT INTO pm_skill (skill_code, name, description, scope, created_by) VALUES ('testing-expert', '测试专家', '', 'COMPANY', 'tester')");
            var skill = jdbc.queryForMap("SELECT owner_key, status, current_version_no, source, version FROM pm_skill WHERE skill_code = 'testing-expert'");
            assertEquals("", skill.get("OWNER_KEY"), "公开技能的归属是空串");
            assertEquals("ENABLED", skill.get("STATUS"));
            assertEquals(1, ((Number) skill.get("CURRENT_VERSION_NO")).intValue());
            assertEquals("MANUAL", skill.get("SOURCE"));
            assertEquals(0L, ((Number) skill.get("VERSION")).longValue());
            // 公开技能同目录名全局唯一；同一个人也不能有两个同目录名的私人技能
            assertThrows(Exception.class, () -> jdbc.update("INSERT INTO pm_skill (skill_code, name, description, scope, created_by) VALUES ('testing-expert', '重复', '', 'COMPANY', 'other')"));
            jdbc.update("INSERT INTO pm_skill (skill_code, name, description, scope, owner_key, created_by) VALUES ('testing-expert', '我的', '', 'PERSONAL', 'tester', 'tester')");
            assertThrows(Exception.class, () -> jdbc.update("INSERT INTO pm_skill (skill_code, name, description, scope, owner_key, created_by) VALUES ('testing-expert', '又一份', '', 'PERSONAL', 'tester', 'tester')"));

            jdbc.update("INSERT INTO pm_skill_version (skill_id, version_no, body_md, body_hash, created_by) VALUES (1, 1, '# 正文', 'abc', 'tester')");
            assertThrows(Exception.class, () -> jdbc.update("INSERT INTO pm_skill_version (skill_id, version_no, body_md, body_hash, created_by) VALUES (1, 1, '# 重复版本', 'def', 'tester')"));

            jdbc.update("INSERT INTO pm_skill_ref (skill_id, ref_type, ref_key, created_by) VALUES (1, 'AI_SCENE', 'intake.test-case.generate', 'tester')");
            assertThrows(Exception.class, () -> jdbc.update("INSERT INTO pm_skill_ref (skill_id, ref_type, ref_key, created_by) VALUES (1, 'AI_SCENE', 'intake.test-case.generate', 'other')"));
            // 一个技能可以同时绑给 AI 场景和数字员工
            jdbc.update("INSERT INTO pm_skill_ref (skill_id, ref_type, ref_key, created_by) VALUES (1, 'AGENT', 'agent-1', 'tester')");
            assertEquals(2, count(jdbc, "SELECT COUNT(*) FROM pm_skill_ref"));
        }
    }

    @Test
    void permissionRemarksSayPublicSkillAndNothingElseChanges() throws Exception {
        String rename = "V20261227_200000__rename_company_skill_to_public.sql";
        JdbcTemplate jdbc = freshDatabase();
        try (var connection = jdbc.getDataSource().getConnection()) {
            TestMigrationTestSupport.applySql(jdbc, TestMigrationTestSupport.beforeLine(TestMigrationTestSupport.migrationSql(MIGRATION), SEED_MARKER));
            jdbc.update("INSERT INTO sys_permission (permission_code, permission_name, permission_type, remark) VALUES ('demand:view', '需求', 'MENU', '别的权限点的备注')");

            TestMigrationTestSupport.apply(jdbc, rename);
            TestMigrationTestSupport.apply(jdbc, rename);

            // 按权限码排序：skill:edit、skill:manage、skill:view
            assertEquals(List.of("新建、修改自己的技能，发布为公开技能，复制",
                    "修改和停用别人的公开技能，回退版本，维护 AI 场景和数字员工的技能引用",
                    "公开技能和我的私人技能；AI 场景和数字员工引用技能"), jdbc.queryForList(
                    "SELECT remark FROM sys_permission WHERE permission_code LIKE 'skill:%' ORDER BY permission_code", String.class), "重跑结果不变");
            assertEquals(List.of("维护自己的技能", "管理全部技能", "技能中心"), jdbc.queryForList(
                    "SELECT permission_name FROM sys_permission WHERE permission_code LIKE 'skill:%' ORDER BY permission_code", String.class), "只改备注，权限名称不变");
            assertEquals("别的权限点的备注", jdbc.queryForObject(
                    "SELECT remark FROM sys_permission WHERE permission_code = 'demand:view'", String.class), "别的权限点不动");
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
