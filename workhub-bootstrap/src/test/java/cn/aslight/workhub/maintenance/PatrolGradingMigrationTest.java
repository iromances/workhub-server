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

/** 用生产方言核对迁移，实际表与查询另在隔离数据库验证。 */
class PatrolGradingMigrationTest {
    @Test
    void baselineOnlyAddsNullableColumnsAndScopedIndexes() throws Exception {
        var sql = statements("V20261223_020000__patrol_grading_baseline.sql");
        assertEquals(3, sql.size());
        assertTrue(sql.getFirst().contains("ALTER TABLE pm_iteration_ticket"));
        assertEquals(4, sql.getFirst().split("ADD COLUMN", -1).length - 1);
        assertFalse(sql.getFirst().contains("NOT NULL"));
        assertTrue(sql.get(1).contains("(business_line_code, environment_code, signature, id)"));
        assertTrue(sql.get(2).contains("(business_line_code, environment_code, monitor_type, object_key, id)"));
    }

    @Test
    void reportMigrationKeepsExistingRowsAndPolicySemantics() throws Exception {
        var sql = statements("V20261223_030000__patrol_report_and_targets.sql");
        assertEquals(2, sql.size());
        assertTrue(sql.getFirst().contains("risk_json LONGTEXT NULL"));
        assertTrue(sql.getLast().contains("target_type VARCHAR(16) NULL"));
        assertTrue(sql.getLast().contains("calendar_version VARCHAR(32) NULL"));
        assertTrue(sql.getLast().contains("policy_version BIGINT NOT NULL DEFAULT 1"));
        assertTrue(sql.stream().allMatch(s -> s.contains("ALTER TABLE") && !s.contains("DROP ")));
    }

    @Test
    void assessmentHistoryStartsAtCutoverAndAllSideEffectsHaveUniqueKeys() throws Exception {
        var sql = statements("V20261223_040000__patrol_assessments.sql");
        assertEquals(9, sql.size());
        assertTrue(sql.getFirst().contains("assessment_id BIGINT NULL"));
        assertTrue(sql.get(2).contains("status_snapshot VARCHAR(32) NULL"));
        assertTrue(sql.get(3).contains("'PATROL_BASELINE'"));
        assertTrue(sql.get(3).contains("UTC_TIMESTAMP()"));
        assertTrue(sql.get(3).contains("WHERE status <> 'CLOSED'"));
        assertTrue(sql.get(4).contains("COLLATE utf8mb4_bin"));
        assertTrue(sql.get(4).contains("uk_patrol_active (business_line_code, environment_code, signature, active_key)"));
        assertTrue(sql.get(4).contains("idx_patrol_due (active_key, next_due_at, id)"));
        assertTrue(sql.get(5).contains("uk_patrol_event_source (source_key)"));
        assertTrue(sql.get(5).contains("uk_patrol_event_version (assessment_id, version)"));
        assertTrue(sql.get(6).contains("uk_patrol_delivery (event_id, channel, target)"));
        assertTrue(sql.get(7).contains("uk_recheck_attempt (assessment_id, trigger_point, fix_version, attempt_no)"));
        assertTrue(sql.get(8).contains("idx_patrol_intake_scan (status, next_attempt_at, run_id)"));
    }

    @Test
    void severityStandardMigrationOnlyCreatesAndSeedsItsOwnVersionTable() throws Exception {
        var sql = statements("V20261228_070000__patrol_severity_standard.sql");
        assertEquals(2, sql.size());
        assertTrue(sql.getFirst().contains("CREATE TABLE ops_patrol_severity_standard"));
        assertTrue(sql.getFirst().contains("revision INT NOT NULL PRIMARY KEY"));
        assertTrue(sql.getLast().contains("INSERT INTO ops_patrol_severity_standard"));
        assertTrue(sql.getLast().contains("VALUES (1, '"));
        assertTrue(sql.getLast().contains("P0-01") && sql.getLast().contains("P3-06"));
        assertFalse(sql.getLast().contains("\\"), "避免 MySQL 字符串转义改变初始 JSON");
    }

    @Test
    void automaticRulesAppendOnlyOneVersionToTheLatestStandard() throws Exception {
        var sql = statements("V20270101_222500__patrol_severity_automatic.sql");
        assertEquals(1, sql.size());
        String statement = sql.getFirst();
        assertTrue(statement.contains("INSERT INTO ops_patrol_severity_standard"));
        assertTrue(statement.contains("SELECT revision + 1, JSON_MERGE_PATCH(content_json,"));
        assertTrue(statement.contains("ORDER BY revision DESC LIMIT 1"));
        assertTrue(statement.contains("\"windowMinutes\":1440") && statement.contains("\"computedOnly\""));
        assertFalse(statement.contains("\\"));
    }

    private List<String> statements(String migration) throws Exception {
        String sql;
        try (var input = getClass().getResourceAsStream("/db/schema/mysql/" + migration)) {
            assertNotNull(input);
            sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        var parser = new MySQLParser(new FluentConfiguration().placeholderReplacement(false), new ParsingContext());
        var statements = new ArrayList<String>();
        try (var it = parser.parse(new StringResource(sql))) {
            while (it.hasNext()) statements.add(it.next().getSql());
        }
        return statements;
    }
}
