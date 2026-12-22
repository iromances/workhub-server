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
