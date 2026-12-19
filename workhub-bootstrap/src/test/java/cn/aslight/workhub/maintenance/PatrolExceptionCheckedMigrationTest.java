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
 * REQ-8537152e 联调修正：巡检任务的「例外已检查」列，与「例外已回报」分开记。
 * 只给 ops_patrol_task 加一个可空列，并把已有行的已检查时间按原值回填。在 H2 上的实际执行由服务层的测试基座覆盖
 * （PatrolSignalTestBase#exceptionCheckedStatements），这里只验证 Flyway 的 MySQL 解析器能解析、结构与约定一致。
 */
class PatrolExceptionCheckedMigrationTest {
    private static final String MIGRATION = "/db/schema/mysql/V20261219_150000__patrol_exception_checked.sql";

    private static List<String> statements() throws Exception {
        String sql;
        try (var input = PatrolExceptionCheckedMigrationTest.class.getResourceAsStream(MIGRATION)) {
            sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        var parser = new MySQLParser(new FluentConfiguration().placeholderReplacement(false), new ParsingContext());
        List<String> statements = new ArrayList<>();
        try (var it = parser.parse(new StringResource(sql))) { while (it.hasNext()) statements.add(it.next().getSql()); }
        return statements;
    }

    @Test
    void addsOneNullableColumnAndBackfillsCheckedFromReported() throws Exception {
        List<String> statements = statements();
        assertEquals(2, statements.size(), statements.toString());
        String normalized = statements.stream().map(statement -> statement.replaceAll("--[^\\n]*", "").replaceAll("\\s+", " ").strip())
                .reduce("", (left, right) -> left + " ; " + right);
        assertTrue(normalized.contains("ALTER TABLE ops_patrol_task ADD COLUMN exception_checked_at DATETIME NULL ;"), normalized);
        assertTrue(normalized.contains(
                "UPDATE ops_patrol_task SET exception_checked_at = exception_reported_at WHERE exception_reported_at IS NOT NULL"), normalized);
        assertEquals(1, normalized.split("UPDATE ", -1).length - 1, "只回填一行语句，而且只写新列");
        assertFalse(normalized.contains("SET exception_reported_at"), "不改「已回报」的值");
        String alteration = statements.getFirst().replaceAll("--[^\\n]*", "").toUpperCase();
        for (String forbidden : List.of("DROP ", "MODIFY ", "CHANGE ", "RENAME ", "DELETE FROM", "TRUNCATE")) {
            assertFalse(normalized.toUpperCase().contains(forbidden), "只加一个可空列：" + forbidden);
        }
        assertFalse(alteration.contains("NOT NULL"), "新列可空：加列之前就已有的任务没有这个值");
    }
}
