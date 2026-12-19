package cn.aslight.workhub.service.ops;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 阶段 1 迁移（REQ-8537152e）：三张新表、工单闭环列与索引，以及存量已关闭工单的关闭时间回填。 */
class PatrolClosedLoopMigrationTest {
    @Test
    void migrationCreatesTablesAddsTicketColumnsAndBackfillsClosedAt() throws Exception {
        var dataSource = new org.h2.jdbcx.JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        try (var connection = dataSource.getConnection()) {
            var jdbc = new JdbcTemplate(dataSource);
            // 只建工单表并造存量数据：一张已关闭（轨迹里有两次转入 CLOSED，取最近一次）、一张关闭后又重开、一张未关闭
            for (String statement : PatrolClosedLoopSchema.ticketTableStatements()) {
                try (var statementHandle = connection.createStatement()) { statementHandle.execute(statement); }
            }
            jdbc.update("INSERT INTO pm_iteration_ticket(ticket_no, title, severity, status, business_line_code, environment_code, source_type, created_by, version, created_at, updated_at) "
                    + "VALUES ('TK-A', '已关闭', 'P1', 'CLOSED', 'BL000012', 'PROD', 'MANUAL', 'admin', 2, '2026-12-01 00:00:00', '2026-12-03 00:00:00')");
            jdbc.update("INSERT INTO pm_iteration_ticket(ticket_no, title, severity, status, business_line_code, environment_code, source_type, created_by, version, created_at, updated_at) "
                    + "VALUES ('TK-B', '重开中', 'P2', 'DEVELOPING', 'BL000012', 'PROD', 'MANUAL', 'admin', 4, '2026-12-01 00:00:00', '2026-12-04 00:00:00')");
            jdbc.update("INSERT INTO pm_iteration_ticket(ticket_no, title, severity, status, business_line_code, environment_code, source_type, created_by, version, created_at, updated_at) "
                    + "VALUES ('TK-C', '处理中', 'P0', 'TESTING', 'BL000012', 'PROD', 'MANUAL', 'admin', 1, '2026-12-02 00:00:00', '2026-12-02 00:00:00')");
            String logInsert = "INSERT INTO pm_iteration_ticket_log(ticket_id, action_type, from_status, to_status, operator_user_name, created_at) VALUES (?, ?, ?, ?, ?, ?)";
            jdbc.update(logInsert, 1, "CLOSE", "TESTING", "CLOSED", "admin", "2026-12-02 08:00:00");
            jdbc.update(logInsert, 1, "REOPEN", "CLOSED", "PENDING_DEV", "admin", "2026-12-02 09:00:00");
            jdbc.update(logInsert, 1, "CLOSE", "PENDING_DEV", "CLOSED", "admin", "2026-12-03 07:00:00");
            jdbc.update(logInsert, 2, "CLOSE", "TESTING", "CLOSED", "admin", "2026-12-03 07:30:00");
            jdbc.update(logInsert, 2, "REOPEN", "CLOSED", "PENDING_DEV", "admin", "2026-12-04 07:30:00");
            jdbc.update(logInsert, 3, "CREATE", null, "PENDING_DEV", "admin", "2026-12-02 00:00:00");

            PatrolClosedLoopSchema.apply(connection);

            for (String table : List.of("ops_oncall_roster", "ops_patrol_notify_policy", "ops_patrol_alert_state")) {
                assertEquals(Integer.valueOf(1), jdbc.queryForObject(
                        "SELECT COUNT(*) FROM information_schema.tables WHERE table_name = ?", Integer.class, table), "缺表 " + table);
            }
            // 已关闭：取最近一次转入 CLOSED 的时间；重开中与处理中：关闭时间为空
            assertEquals("2026-12-03 07:00:00", jdbc.queryForObject("SELECT closed_at FROM pm_iteration_ticket WHERE ticket_no = 'TK-A'", java.sql.Timestamp.class).toString().substring(0, 19));
            assertEquals(null, jdbc.queryForObject("SELECT closed_at FROM pm_iteration_ticket WHERE ticket_no = 'TK-B'", java.sql.Timestamp.class));
            assertEquals(null, jdbc.queryForObject("SELECT closed_at FROM pm_iteration_ticket WHERE ticket_no = 'TK-C'", java.sql.Timestamp.class));
            assertEquals(Integer.valueOf(0), jdbc.queryForObject("SELECT escalation_level FROM pm_iteration_ticket WHERE ticket_no = 'TK-C'", Integer.class));
            assertEquals(Integer.valueOf(1), jdbc.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.indexes WHERE UPPER(index_name) = 'IDX_ITERATION_TICKET_SLA'", Integer.class), "缺工单时限索引");
            assertEquals(Integer.valueOf(1), jdbc.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.table_constraints WHERE UPPER(constraint_name) = 'UK_ONCALL_ROSTER_SCOPE_ROLE_USER' AND constraint_type = 'UNIQUE'",
                    Integer.class), "缺值班表唯一键");

            // 值班表唯一键：同一业务线、环境、角色、用户只能有一条；空串表示全部环境
            jdbc.update("INSERT INTO ops_oncall_roster(business_line_code, environment_code, role, user_name, created_by) VALUES ('BL000012', '', 'PRIMARY', 'alice', 'admin')");
            jdbc.update("INSERT INTO ops_oncall_roster(business_line_code, environment_code, role, user_name, created_by) VALUES ('BL000012', 'PROD', 'PRIMARY', 'alice', 'admin')");
            assertTrue(jdbc.queryForObject("SELECT enabled FROM ops_oncall_roster WHERE environment_code = ''", Boolean.class));
            assertEquals(Integer.valueOf(1), jdbc.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.table_constraints WHERE UPPER(constraint_name) = 'UK_PATROL_NOTIFY_POLICY_SCOPE' AND constraint_type = 'UNIQUE'",
                    Integer.class), "缺通报策略唯一键");
            assertEquals(Integer.valueOf(1), jdbc.queryForObject(
                    "SELECT COUNT(*) FROM information_schema.table_constraints WHERE UPPER(constraint_name) = 'UK_PATROL_ALERT_STATE_SIGNATURE' AND constraint_type = 'UNIQUE'",
                    Integer.class), "缺通报状态唯一键");
        }
    }

    @Test
    void migrationOnlyAddsNullableOrDefaultedColumnsAndDropsNothing() throws Exception {
        String sql = PatrolClosedLoopSchema.stage1Sql();
        String upper = sql.toUpperCase();
        assertFalse(upper.contains("DROP TABLE") || upper.contains("DROP COLUMN") || upper.contains("DROP INDEX"), "迁移脚本不得删表、删列、删索引");
        assertFalse(upper.contains("MODIFY COLUMN") || upper.contains("CHANGE COLUMN"), "迁移脚本不得修改既有列");
        for (String column : List.of("acknowledged_at", "acknowledged_by", "respond_due_at", "resolve_due_at", "last_escalated_at", "closed_at")) {
            assertTrue(sql.contains("ADD COLUMN `" + column + "` DATETIME NULL") || sql.contains("ADD COLUMN `" + column + "` VARCHAR(64) NULL"),
                    column + " 应为可空列");
        }
        assertTrue(sql.contains("ADD COLUMN `escalation_level` INT NOT NULL DEFAULT 0"), "升级层级应带默认值");
    }
}
