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

/**
 * REQ-8537152e 阶段 1：三张新表（值班与责任表、通报策略、通报状态）、工单表新增七个闭环列、一个索引，
 * 以及存量已关闭工单关闭时间的回填。只新增可空列或带默认值的列，不删表、不删列、不改既有列。
 */
class PatrolClosedLoopStage1MigrationTest {
    private static final String MIGRATION = "/db/schema/mysql/V20261219_100000__patrol_closed_loop_stage1.sql";

    @Test
    void createsThreeTablesAddsNullableTicketColumnsAndBackfillsClosedAt() throws Exception {
        String sql;
        try (var input = getClass().getResourceAsStream(MIGRATION)) {
            sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        var parser = new MySQLParser(new FluentConfiguration().placeholderReplacement(false), new ParsingContext());
        List<String> statements = new ArrayList<>();
        try (var it = parser.parse(new StringResource(sql))) { while (it.hasNext()) statements.add(it.next().getSql()); }
        assertEquals(6, statements.size(), statements.toString());
        // 解析结果保留注释行与反引号，核对可执行语句前先去掉。
        String normalized = statements.stream().map(statement -> statement.replaceAll("--[^\\n]*", "").replace("`", ""))
                .reduce("", (left, right) -> left + right).replaceAll("\\s+", " ");
        for (String table : List.of("ops_oncall_roster", "ops_patrol_notify_policy", "ops_patrol_alert_state")) {
            assertTrue(normalized.contains("CREATE TABLE IF NOT EXISTS " + table + " ("), table);
        }
        assertEquals(3, normalized.split("ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", -1).length - 1, normalized);
        assertTrue(normalized.contains("UNIQUE KEY uk_oncall_roster_scope_role_user (business_line_code, environment_code, role, user_name)"), normalized);
        assertTrue(normalized.contains("UNIQUE KEY uk_patrol_notify_policy_scope (business_line_code, environment_code, severity)"), normalized);
        assertTrue(normalized.contains("UNIQUE KEY uk_patrol_alert_state_signature (business_line_code, environment_code, signature)"), normalized);
        assertTrue(normalized.contains("environment_code VARCHAR(64) NOT NULL DEFAULT ''"), normalized);

        // 工单表的七个闭环列：六个可空、一个带默认值
        int alter = normalized.indexOf("ALTER TABLE pm_iteration_ticket");
        int index = normalized.indexOf("CREATE INDEX idx_iteration_ticket_sla ON pm_iteration_ticket (status, escalation_level, respond_due_at, resolve_due_at)");
        int update = normalized.indexOf("UPDATE pm_iteration_ticket");
        assertTrue(alter >= 0 && alter < index && index < update, normalized);
        String alterClause = normalized.substring(alter, index);
        for (String column : List.of("acknowledged_at DATETIME NULL", "acknowledged_by VARCHAR(64) NULL", "respond_due_at DATETIME NULL",
                "resolve_due_at DATETIME NULL", "escalation_level INT NOT NULL DEFAULT 0", "last_escalated_at DATETIME NULL", "closed_at DATETIME NULL")) {
            assertTrue(alterClause.contains("ADD COLUMN " + column), column);
        }
        assertEquals(7, alterClause.split("ADD COLUMN", -1).length - 1, alterClause);
        // 回填只动已关闭且关闭时间为空的工单，取轨迹里最近一次转入「已关闭」的时间
        String backfill = normalized.substring(update);
        assertTrue(backfill.contains("SET t.closed_at = ( SELECT MAX(l.created_at) FROM pm_iteration_ticket_log l WHERE l.ticket_id = t.id AND l.to_status = 'CLOSED' )"), backfill);
        assertTrue(backfill.contains("WHERE t.status = 'CLOSED' AND t.closed_at IS NULL"), backfill);
        for (String forbidden : List.of("DROP ", "MODIFY ", "CHANGE ", "RENAME ", "DELETE FROM", "TRUNCATE", "INSERT INTO")) {
            assertFalse(normalized.toUpperCase().contains(forbidden), forbidden);
        }
        assertEquals(1, normalized.split("UPDATE ", -1).length - 1, "除回填外不得有其他数据更新");
    }
}
