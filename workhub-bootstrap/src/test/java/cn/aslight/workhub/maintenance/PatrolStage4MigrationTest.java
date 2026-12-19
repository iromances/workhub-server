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
 * REQ-8537152e 阶段 4：工单复查的记录表，工单与触发点联合唯一（同一触发点只起一次复查）。
 * 只新增表，不改既有表。在 H2 上的实际执行由服务层的测试基座覆盖（PatrolSignalTestBase#stage4Statements），
 * 这里只验证 Flyway 的 MySQL 解析器能解析、结构与约定一致。
 */
class PatrolStage4MigrationTest {
    private static final String MIGRATION = "/db/schema/mysql/V20261219_140000__patrol_stage4.sql";

    @Test
    void createsOneTableUniquePerTicketAndTriggerAndTouchesNothingElse() throws Exception {
        String sql;
        try (var input = PatrolStage4MigrationTest.class.getResourceAsStream(MIGRATION)) {
            sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        var parser = new MySQLParser(new FluentConfiguration().placeholderReplacement(false), new ParsingContext());
        List<String> statements = new ArrayList<>();
        try (var it = parser.parse(new StringResource(sql))) { while (it.hasNext()) statements.add(it.next().getSql()); }
        assertEquals(1, statements.size(), statements.toString());
        String normalized = statements.getFirst().replaceAll("--[^\\n]*", "").replaceAll("\\s+", " ").strip();
        assertTrue(normalized.startsWith("CREATE TABLE ops_ticket_recheck ("), normalized);
        assertTrue(normalized.contains("UNIQUE KEY uk_ops_ticket_recheck (ticket_id, trigger_status)"), normalized);
        assertTrue(normalized.endsWith("ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci"), normalized);
        for (String column : List.of("run_id VARCHAR(36) NULL", "status VARCHAR(16) NOT NULL", "summary VARCHAR(1000) NULL",
                "failure_reason VARCHAR(500) NULL", "finished_at DATETIME NULL", "notified_at DATETIME NULL")) {
            assertTrue(normalized.contains(column), column);
        }
        for (String forbidden : List.of("DROP ", "MODIFY ", "CHANGE ", "RENAME ", "DELETE FROM", "TRUNCATE", "UPDATE ", "pm_iteration_ticket")) {
            assertFalse(normalized.toUpperCase().contains(forbidden), "只新增表，不改既有表：" + forbidden);
        }
    }
}
