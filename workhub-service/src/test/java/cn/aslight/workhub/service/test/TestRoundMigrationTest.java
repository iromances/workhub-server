package cn.aslight.workhub.service.test;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * REQ-e28a2785 T-15：测试轮次的建表迁移能在 H2 上执行，默认值、唯一键、工单新列和自动执行总开关符合 Design 3.1。
 * 加列和加索引不幂等，靠 Flyway 历史只执行一次；建表和配置项部分重跑不重复。
 */
class TestRoundMigrationTest {
    private static final String MIGRATION = "V20261225_010300__test_rounds.sql";
    private static final String FIRST_ALTER = "ALTER TABLE `pm_iteration_ticket` ADD COLUMN `intake_id` BIGINT NULL;";

    @Test
    void migrationCreatesRoundTablesAddsTicketColumnsAndTheGlobalSwitch() throws Exception {
        String sql = TestMigrationTestSupport.migrationSql(MIGRATION);
        assertFalse(sql.toUpperCase().contains("DROP TABLE"), "迁移脚本不得包含删表语句");

        JdbcTemplate jdbc = freshDatabase();
        // 工单表和系统配置表在共享库里早就有，这里只建迁移要用到的骨架
        jdbc.execute("CREATE TABLE pm_iteration_ticket (id BIGINT AUTO_INCREMENT PRIMARY KEY, ticket_no VARCHAR(32))");
        jdbc.execute("CREATE TABLE sys_config_item (id BIGINT AUTO_INCREMENT PRIMARY KEY, config_group VARCHAR(64),"
                + " config_key VARCHAR(64), config_name VARCHAR(128), value_type VARCHAR(16), plain_value VARCHAR(2000),"
                + " enabled INT, remark VARCHAR(500))");

        TestMigrationTestSupport.apply(jdbc, MIGRATION);
        // 建表和配置项部分重跑：不产生重复的表，也不产生第二条配置
        TestMigrationTestSupport.applySql(jdbc, TestMigrationTestSupport.beforeLine(sql, FIRST_ALTER));
        TestMigrationTestSupport.applySql(jdbc, sql.substring(sql.indexOf("INSERT INTO `sys_config_item`")));

        List<String> tables = jdbc.queryForList("SELECT table_name FROM information_schema.tables"
                + " WHERE table_schema = 'public' AND table_name LIKE 'pm_test_round%' ORDER BY table_name", String.class);
        assertEquals(List.of("pm_test_round", "pm_test_round_case", "pm_test_round_seq"), tables);

        List<String> ticketColumns = jdbc.queryForList("SELECT column_name FROM information_schema.columns"
                + " WHERE table_schema = 'public' AND table_name = 'pm_iteration_ticket' ORDER BY ordinal_position", String.class);
        assertTrue(ticketColumns.containsAll(List.of("intake_id", "test_round_id", "test_case_id", "zentao_bug_id")),
                "工单表要多出需求、轮次、用例、禅道缺陷号四列：" + ticketColumns);

        jdbc.update("INSERT INTO pm_test_round (round_no, intake_id, seq_no, title, created_by)"
                + " VALUES ('TR2026120001', 303, 1, '第一轮', 'tester')");
        var round = jdbc.queryForMap("SELECT round_type, environment_code, status, auto_execute_enabled, execute_status, version"
                + " FROM pm_test_round WHERE round_no = 'TR2026120001'");
        assertEquals("FUNCTION", round.get("ROUND_TYPE"), "默认是功能轮");
        assertNull(round.get("ENVIRONMENT_CODE"));
        assertEquals("OPEN", round.get("STATUS"));
        assertEquals(0, ((Number) round.get("AUTO_EXECUTE_ENABLED")).intValue(), "自动执行开关默认关");
        assertNull(round.get("EXECUTE_STATUS"), "没启动过时执行状态为空");
        assertEquals(0L, ((Number) round.get("VERSION")).longValue());
        assertThrows(Exception.class, () -> jdbc.update("INSERT INTO pm_test_round (round_no, intake_id, seq_no, title, created_by)"
                + " VALUES ('TR2026120002', 303, 1, '重复的轮次', 'tester')"), "一个需求同一轮次号只能有一轮");
        assertThrows(Exception.class, () -> jdbc.update("INSERT INTO pm_test_round (round_no, intake_id, seq_no, title, created_by)"
                + " VALUES ('TR2026120001', 304, 1, '重复的编号', 'tester')"), "轮次编号唯一");

        jdbc.update("INSERT INTO pm_test_round_case (round_id, case_id, intake_id, created_by) VALUES (1, 11, 303, 'tester')");
        var line = jdbc.queryForMap("SELECT result, result_source, ticket_id, version FROM pm_test_round_case WHERE round_id = 1");
        assertEquals("PENDING", line.get("RESULT"), "加进轮次的用例默认待执行");
        assertNull(line.get("RESULT_SOURCE"));
        assertThrows(Exception.class, () -> jdbc.update("INSERT INTO pm_test_round_case (round_id, case_id, intake_id, created_by)"
                + " VALUES (1, 11, 303, 'tester')"), "一条用例在一轮里只出现一次");

        // 员工没回写的收口原因最长 1000 字，不会被列宽截断报错
        jdbc.update("UPDATE pm_test_round_case SET result = 'ERROR', result_source = 'AGENT', ai_reason = ? WHERE round_id = 1",
                "员".repeat(1000));

        var config = jdbc.queryForMap("SELECT plain_value, enabled FROM sys_config_item"
                + " WHERE config_group = 'test.autoExecute' AND config_key = 'enabled'");
        assertEquals("true", config.get("PLAIN_VALUE"), "自动执行总开关默认开");
        assertEquals(1, ((Number) config.get("ENABLED")).intValue());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM sys_config_item WHERE config_group = 'test.autoExecute'", Integer.class));
    }

    private static JdbcTemplate freshDatabase() {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1");
        return new JdbcTemplate(ds);
    }
}
