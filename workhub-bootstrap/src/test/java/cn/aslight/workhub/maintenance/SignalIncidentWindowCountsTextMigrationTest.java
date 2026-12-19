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
 * REQ-8537152e 缺陷修正：事件表 ops_signal_incident 的 window_counts 由 VARCHAR(1000) 加宽为 TEXT，放得下一个保留周期的分钟桶。
 * 只改这一列的类型，已有的值不变，可重复执行。在 H2 上的实际执行由服务层的测试覆盖
 * （PatrolSignalTestBase#windowCountsStatements、SignalIncidentWindowCountsMigrationTest），这里只验证 Flyway 的 MySQL 解析器能解析、语句与约定一致。
 */
class SignalIncidentWindowCountsTextMigrationTest {
    private static final String MIGRATION = "/db/schema/mysql/V20261220_010000__signal_incident_window_counts_text.sql";

    private static List<String> statements() throws Exception {
        String sql;
        try (var input = SignalIncidentWindowCountsTextMigrationTest.class.getResourceAsStream(MIGRATION)) {
            sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        var parser = new MySQLParser(new FluentConfiguration().placeholderReplacement(false), new ParsingContext());
        List<String> statements = new ArrayList<>();
        try (var it = parser.parse(new StringResource(sql))) { while (it.hasNext()) statements.add(it.next().getSql()); }
        return statements;
    }

    @Test
    void onlyWidensWindowCountsToTextAndTouchesNoData() throws Exception {
        List<String> statements = statements();
        assertEquals(1, statements.size(), statements.toString());
        String normalized = statements.getFirst().replaceAll("--[^\\n]*", "").replaceAll("\\s+", " ").strip().toUpperCase();
        assertTrue(normalized.matches("ALTER TABLE `?OPS_SIGNAL_INCIDENT`? MODIFY COLUMN `?WINDOW_COUNTS`? TEXT NULL ?;?"), normalized);
        for (String forbidden : List.of(" NOT NULL", "DEFAULT ", "UPDATE ", "DELETE FROM", "DROP ", "CHANGE ", "RENAME ", "TRUNCATE")) {
            assertFalse(normalized.contains(forbidden), "只加宽这一列，不动数据：" + forbidden);
        }
    }
}
