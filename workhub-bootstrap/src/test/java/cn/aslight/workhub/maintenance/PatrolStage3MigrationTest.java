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
 * REQ-8537152e 阶段 3：应检清单表、巡检任务的例外回报列与两个索引。只新增表、可空列与索引，不删表、不删列、不改既有列。
 * 在 H2 上的实际执行由服务层的测试基座覆盖（PatrolSignalTestBase#stage3Statements），这里只验证 Flyway 的 MySQL 解析器能解析、结构与约定一致。
 */
class PatrolStage3MigrationTest {
    private static final String MIGRATION = "/db/schema/mysql/V20261219_130000__patrol_stage3.sql";

    private static List<String> statements() throws Exception {
        String sql;
        try (var input = PatrolStage3MigrationTest.class.getResourceAsStream(MIGRATION)) {
            sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        var parser = new MySQLParser(new FluentConfiguration().placeholderReplacement(false), new ParsingContext());
        List<String> statements = new ArrayList<>();
        try (var it = parser.parse(new StringResource(sql))) { while (it.hasNext()) statements.add(it.next().getSql()); }
        return statements;
    }

    @Test
    void createsTheChecklistTableAndOnlyAddsToTheTaskTable() throws Exception {
        List<String> statements = statements();
        assertEquals(4, statements.size(), statements.toString());
        String normalized = statements.stream().map(statement -> statement.replaceAll("--[^\\n]*", "").replace("`", ""))
                .reduce("", (left, right) -> left + " ; " + right).replaceAll("\\s+", " ");
        assertTrue(normalized.contains("CREATE TABLE ops_patrol_required_check ("), normalized);
        assertEquals(1, normalized.split("ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_0900_ai_ci", -1).length - 1);
        assertTrue(normalized.contains("ALTER TABLE ops_patrol_task ADD COLUMN exception_reported_at DATETIME NULL ;"), normalized);
        assertTrue(normalized.contains("CREATE INDEX idx_ops_patrol_task_run ON ops_patrol_task (run_id) ;"), normalized);
        assertTrue(normalized.contains("CREATE INDEX idx_ops_patrol_task_open ON ops_patrol_task (status, due_at)"), normalized);
        assertEquals(1, normalized.split("ALTER TABLE", -1).length - 1, "既有表只加一个可空列");
        for (String forbidden : List.of("DROP ", "MODIFY ", "CHANGE ", "RENAME ", "DELETE FROM", "TRUNCATE", "UPDATE ", "NOT NULL")) {
            // 新表里自带的 NOT NULL 约束不算：只看对既有表的改动
            String alteration = normalized.substring(normalized.indexOf("ALTER TABLE"));
            assertFalse(alteration.toUpperCase().contains(forbidden), forbidden);
        }
    }

    @Test
    void theChecklistIsUniquePerLineEnvironmentAndCodeAndProposalsStartDisabled() throws Exception {
        String create = statements().stream().filter(statement -> statement.contains("CREATE TABLE")).findFirst().orElseThrow()
                .replaceAll("\\s+", " ");
        assertTrue(create.contains("UNIQUE KEY uk_ops_patrol_required_check (business_line_code, environment_code, check_code)"), create);
        for (String column : List.of("enabled TINYINT NOT NULL DEFAULT 1", "origin VARCHAR(16) NOT NULL DEFAULT 'MANUAL'",
                "default_severity VARCHAR(16) NOT NULL DEFAULT 'P1'", "source_ticket_id BIGINT NULL", "proposed_by VARCHAR(100) NULL",
                "params_json VARCHAR(1000) NULL", "evidence_requirement VARCHAR(500) NULL")) {
            assertTrue(create.contains(column), column);
        }
    }
}
