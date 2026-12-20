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
 * REQ-8537152e v1.9：把慢 SQL 登记为默认停用的内置信号源 ELK_SLOW_SQL，慢 SQL 因此只留在系统预警、不参与巡检。
 * 只有一条带条件的定值写入，不改表结构。在 H2 上的实际执行与重复执行由服务层的测试覆盖
 * （PatrolSignalTestBase#slowSqlSourceStatements），这里只验证 Flyway 的 MySQL 解析器能解析、结构与约定一致。
 */
class PatrolSignalSlowSqlSourceMigrationTest {
    private static final String MIGRATION = "/db/schema/mysql/V20261220_210000__patrol_signal_slow_sql_source.sql";

    private static List<String> statements() throws Exception {
        String sql;
        try (var input = PatrolSignalSlowSqlSourceMigrationTest.class.getResourceAsStream(MIGRATION)) {
            sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        var parser = new MySQLParser(new FluentConfiguration().placeholderReplacement(false), new ParsingContext());
        List<String> statements = new ArrayList<>();
        try (var it = parser.parse(new StringResource(sql))) { while (it.hasNext()) statements.add(it.next().getSql()); }
        return statements;
    }

    @Test
    void seedsOneDisabledBuiltInSourceOnlyWhenItIsMissing() throws Exception {
        List<String> statements = statements();
        assertEquals(1, statements.size(), statements.toString());
        String normalized = statements.getFirst().replaceAll("--[^\\n]*", "").replaceAll("\\s+", " ").strip();
        assertTrue(normalized.startsWith("INSERT INTO ops_signal_source (source_code, source_name, signal_type, collect_mode, "
                + "default_interval_seconds, enabled, description, created_at, updated_at)"), normalized);
        assertTrue(normalized.contains("SELECT 'ELK_SLOW_SQL' AS source_code, '慢 SQL' AS source_name, 'LOG' AS signal_type, "
                + "'SCHEDULED' AS collect_mode, 60 AS default_interval_seconds, 0 AS enabled,"), normalized);
        assertTrue(normalized.endsWith("WHERE NOT EXISTS ( SELECT 1 FROM ops_signal_source existing WHERE existing.source_code = s.source_code )"),
                normalized);
        for (String forbidden : List.of("DROP ", "MODIFY ", "CHANGE ", "RENAME ", "DELETE FROM", "TRUNCATE", "UPDATE ", "CREATE ", "ALTER ")) {
            assertFalse(normalized.toUpperCase().contains(forbidden), "只登记一行：" + forbidden);
        }
    }
}
