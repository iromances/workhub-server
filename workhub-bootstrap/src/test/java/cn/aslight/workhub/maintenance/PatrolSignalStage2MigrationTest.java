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
 * REQ-8537152e 阶段 2：信号源登记、翻转流水、指纹字典、归并特例、事件、批次与明细、信号配置、水位、巡检任务十张新表，
 * 信号表新增两个可空列与一个索引，以及信号源与慢 SQL 归并特例的两条种子。只新增可空列，不删表、不删列、不改既有列。
 * 在 H2 上的实际执行由服务层的测试基座覆盖，这里只验证 Flyway 的 MySQL 解析器能解析、结构与约定一致。
 */
class PatrolSignalStage2MigrationTest {
    private static final String MIGRATION = "/db/schema/mysql/V20261219_110000__patrol_signal_stage2.sql";

    private static String normalized() throws Exception {
        String sql;
        try (var input = PatrolSignalStage2MigrationTest.class.getResourceAsStream(MIGRATION)) {
            sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        var parser = new MySQLParser(new FluentConfiguration().placeholderReplacement(false), new ParsingContext());
        List<String> statements = new ArrayList<>();
        try (var it = parser.parse(new StringResource(sql))) { while (it.hasNext()) statements.add(it.next().getSql()); }
        assertEquals(15, statements.size(), statements.toString());
        return statements.stream().map(statement -> statement.replaceAll("--[^\\n]*", "").replace("`", ""))
                .reduce("", (left, right) -> left + " ; " + right).replaceAll("\\s+", " ");
    }

    @Test
    void createsTenTablesSeedsTwoRowsAndParsesAsMysql() throws Exception {
        String normalized = normalized();
        for (String table : List.of("ops_signal_source", "ops_monitor_status_transition", "ops_signal_fingerprint", "ops_signal_merge_rule",
                "ops_signal_incident", "ops_signal_batch", "ops_signal_batch_item", "ops_patrol_signal_config", "ops_signal_cursor", "ops_patrol_task")) {
            assertTrue(normalized.contains("CREATE TABLE " + table + " ("), table);
        }
        assertEquals(10, normalized.split("ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci", -1).length - 1, normalized);
        assertEquals(2, normalized.split("INSERT INTO ", -1).length - 1, "只有两条种子");
        assertTrue(normalized.contains("INSERT INTO ops_signal_source("), normalized);
        assertTrue(normalized.contains("INSERT INTO ops_signal_merge_rule("), normalized);
        // 四项本期不接的来源登记后停用
        for (String disabled : List.of("('MQ',", "('SENTRY',", "('SERVER',", "('SERVICE',")) {
            assertTrue(normalized.contains(disabled) && normalized.substring(normalized.indexOf(disabled)).contains(", 0, '"), disabled);
        }
        for (String forbidden : List.of("DROP ", "MODIFY ", "CHANGE ", "RENAME ", "DELETE FROM", "TRUNCATE", "UPDATE ")) {
            assertFalse(normalized.toUpperCase().contains(forbidden), forbidden);
        }
    }

    @Test
    void theSignalTableOnlyGainsNullableColumnsAndAnIndex() throws Exception {
        String normalized = normalized();
        int first = normalized.indexOf("ALTER TABLE ops_system_alert_event ADD COLUMN fingerprint VARCHAR(64) NULL ;");
        int second = normalized.indexOf("ALTER TABLE ops_system_alert_event ADD COLUMN incident_id BIGINT NULL ;");
        int index = normalized.indexOf("CREATE INDEX idx_ops_system_alert_event_fingerprint ON ops_system_alert_event (business_line_code, environment_code, fingerprint, created_at)");
        assertTrue(first >= 0 && first < second && second < index, normalized);
        assertEquals(2, normalized.split("ALTER TABLE", -1).length - 1, "既有表只加两列");
    }

    @Test
    void uniquenessAndLookupIndexesMatchTheDesign() throws Exception {
        String normalized = normalized();
        assertTrue(normalized.contains("UNIQUE KEY uk_ops_signal_fingerprint (business_line_code, environment_code, service_name, fingerprint)"), normalized);
        assertTrue(normalized.contains("UNIQUE KEY uk_ops_signal_incident_active (business_line_code, environment_code, fingerprint, active_key)"), normalized);
        assertTrue(normalized.contains("UNIQUE KEY uk_ops_signal_batch_item (batch_id, incident_id)"), normalized);
        assertTrue(normalized.contains("UNIQUE KEY uk_ops_patrol_signal_config (business_line_code, environment_code)"), normalized);
        assertTrue(normalized.contains("UNIQUE KEY uk_ops_patrol_task_no (task_no)"), normalized);
        assertTrue(normalized.contains("KEY idx_ops_signal_incident_pending (pending_dispatch, business_line_code, environment_code, next_dispatch_at)"), normalized);
        assertTrue(normalized.contains("KEY idx_ops_monitor_transition_processed (processed_at, id)"), normalized);
        // 事件表的五个分流时间与状态列、字典表的核实次数
        for (String column : List.of("pending_dispatch TINYINT NOT NULL DEFAULT 0", "dispatch_count INT NOT NULL DEFAULT 0",
                "verification_result VARCHAR(16) NULL", "verified_count INT NOT NULL DEFAULT 0", "fallback_notified_at DATETIME NULL")) {
            assertTrue(normalized.contains(column), column);
        }
    }

    @Test
    void theSlowSqlRuleSeedBuildsItsBackslashesWithCharSoBothDatabasesStoreTheSameJson() throws Exception {
        String normalized = normalized();
        int seed = normalized.indexOf("INSERT INTO ops_signal_merge_rule(");
        String insert = normalized.substring(seed, normalized.indexOf(" ; ", seed));
        assertTrue(insert.contains("CHAR(92)"), insert);
        // 反斜杠全部由 CHAR(92) 拼出：MySQL 会把字面量里的反斜杠当转义，H2 不会，写死会在一边变成非法 JSON
        assertEquals(-1, insert.indexOf('\\'), insert);
        assertTrue(insert.contains("]', '$\", \"\"]]'), 1, 'MANUAL',"), insert);
        assertTrue(insert.endsWith("'system', NOW(), NOW())"), insert);
    }
}
