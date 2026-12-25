package cn.aslight.workhub.service.test;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/** REQ-e28a2785 T-03：用例库、模块树、测试点、评审的建表迁移能在 H2 上执行，默认值与唯一键符合 Design 3.1。 */
class TestCaseLibraryMigrationTest {
    private static final String MIGRATION = "V20261225_010100__test_case_library.sql";

    @Test
    void migrationCreatesTablesIdempotentlyWithExpectedDefaults() throws Exception {
        String sql = TestMigrationTestSupport.migrationSql(MIGRATION);
        assertFalse(sql.toUpperCase().contains("DROP TABLE"), "迁移脚本不得包含删表语句");
        assertFalse(sql.toUpperCase().contains("ALTER TABLE "), "这个迁移只建表，不改已有表");

        JdbcTemplate jdbc = freshDatabase();
        try (var connection = jdbc.getDataSource().getConnection()) {
            TestMigrationTestSupport.apply(jdbc, MIGRATION);
            TestMigrationTestSupport.apply(jdbc, MIGRATION);

            List<String> tables = jdbc.queryForList(
                    "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public' AND table_name LIKE 'pm_test_%' ORDER BY table_name", String.class);
            assertEquals(List.of("pm_test_case", "pm_test_case_history", "pm_test_case_link", "pm_test_case_seq",
                    "pm_test_module", "pm_test_point", "pm_test_review", "pm_test_review_comment", "pm_test_review_item",
                    "pm_test_review_seq"), tables, "重跑不产生重复的表");

            jdbc.update("INSERT INTO pm_test_case (case_no, business_line_code, title, steps_json, owner_user_name, created_by)"
                    + " VALUES ('TC2026120001', 'BL000001', '登录', '[]', 'tester', 'tester')");
            var row = jdbc.queryForMap("SELECT system_name, module_id, priority, case_type, status, source, version FROM pm_test_case WHERE case_no = 'TC2026120001'");
            assertEquals("", row.get("SYSTEM_NAME"), "系统名默认空串：业务线级");
            assertEquals(0L, ((Number) row.get("MODULE_ID")).longValue());
            assertEquals("P1", row.get("PRIORITY"));
            assertEquals("FUNCTION", row.get("CASE_TYPE"));
            assertEquals("DRAFT", row.get("STATUS"));
            assertEquals("MANUAL", row.get("SOURCE"));
            assertEquals(0L, ((Number) row.get("VERSION")).longValue());

            // 用例编号唯一；一条用例对同一个需求只能挂一次
            assertThrows(Exception.class, () -> jdbc.update("INSERT INTO pm_test_case (case_no, business_line_code, title, steps_json, owner_user_name, created_by)"
                    + " VALUES ('TC2026120001', 'BL000001', '重复编号', '[]', 'tester', 'tester')"));
            jdbc.update("INSERT INTO pm_test_case_link (case_id, intake_id, link_type, created_by) VALUES (1, 303, 'NEW', 'tester')");
            assertThrows(Exception.class, () -> jdbc.update("INSERT INTO pm_test_case_link (case_id, intake_id, link_type, created_by) VALUES (1, 303, 'REUSE', 'tester')"));

            jdbc.update("INSERT INTO pm_test_module (business_line_code, system_name, parent_id, module_name, path, created_by)"
                    + " VALUES ('BL000001', 'saps', 0, '对账单', '/', 'tester')");
            var module = jdbc.queryForMap("SELECT depth, status, sort_order FROM pm_test_module WHERE module_name = '对账单'");
            assertEquals(1, ((Number) module.get("DEPTH")).intValue());
            assertEquals("ENABLED", module.get("STATUS"));

            // 评审里同一个人对同一条用例只能有一条结论
            jdbc.update("INSERT INTO pm_test_review (review_no, title, reviewers_json, created_by) VALUES ('TR2026120001', '第一场', '[\"a\",\"b\"]', 'tester')");
            jdbc.update("INSERT INTO pm_test_review_item (review_id, case_id, reviewer_user_name, conclusion) VALUES (1, 1, 'a', 'PASS')");
            assertThrows(Exception.class, () -> jdbc.update("INSERT INTO pm_test_review_item (review_id, case_id, reviewer_user_name, conclusion) VALUES (1, 1, 'a', 'REJECT')"));
        }
    }

    private static JdbcTemplate freshDatabase() {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        return new JdbcTemplate(ds);
    }
}
