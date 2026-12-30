package cn.aslight.workhub.maintenance;

import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.core.internal.parser.ParsingContext;
import org.flywaydb.core.internal.resource.StringResource;
import org.flywaydb.database.mysql.MySQLParser;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IntakeAnalysisOptInMigrationTest {
    @Test
    void onlyAppendsAnOptInColumnWithAutomaticAnalysisOffForExistingRows() throws Exception {
        String sql;
        try (var input = getClass().getResourceAsStream(
                "/db/schema/mysql/V20261230_090000__intake_development_analysis_opt_in.sql")) {
            assertNotNull(input);
            sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        var parser = new MySQLParser(new FluentConfiguration().placeholderReplacement(false), new ParsingContext());
        try (var statements = parser.parse(new StringResource(sql))) {
            assertTrue(statements.hasNext());
            String alter = statements.next().getSql();
            assertTrue(alter.contains("ALTER TABLE pm_intake_record"));
            assertTrue(alter.contains("ADD COLUMN ai_development_analysis_enabled TINYINT(1) NOT NULL DEFAULT 0"));
            assertFalse(alter.contains("DROP"));
            assertFalse(statements.hasNext());
        }
    }
}
