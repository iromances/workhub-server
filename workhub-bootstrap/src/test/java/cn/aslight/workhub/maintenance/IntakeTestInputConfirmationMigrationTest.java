package cn.aslight.workhub.maintenance;

import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.core.internal.parser.ParsingContext;
import org.flywaydb.core.internal.resource.StringResource;
import org.flywaydb.database.mysql.MySQLParser;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class IntakeTestInputConfirmationMigrationTest {
    @Test void multiReleaseMigrationAddsOnlyIsolatedTablesAndNoHistoricalApprovals() throws Exception {
        String path = "/db/schema/mysql/V20261231_194000__intake_multi_release.sql";
        try (var stream = getClass().getResourceAsStream(path)) {
            assertNotNull(stream);
            String sql = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            var parser = new MySQLParser(new FluentConfiguration().placeholderReplacement(false), new ParsingContext());
            var names = new java.util.HashSet<String>();
            try (var statements = parser.parse(new StringResource(sql))) {
                while (statements.hasNext()) {
                    var matcher = java.util.regex.Pattern.compile("CREATE TABLE pm_intake_test_([a-z_]+)").matcher(statements.next().getSql());
                    assertTrue(matcher.find());
                    assertTrue(names.add(matcher.group(1)));
                }
            }
            assertEquals(java.util.Set.of("release_cycle","release_resource","release_item","zentao_receipt","zentao_resolution"),names);
        }
    }

    @Test void createsOnlyAnEmptyConfirmationTableWithoutArmingExistingBuilds() throws Exception {
        String sql;
        try (var stream = getClass().getResourceAsStream("/db/schema/mysql/V20261230_092100__intake_test_input_confirmation.sql")) {
            assertNotNull(stream);
            sql = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        }
        var parser = new MySQLParser(new FluentConfiguration().placeholderReplacement(false), new ParsingContext());
        try (var statements = parser.parse(new StringResource(sql))) {
            assertTrue(statements.hasNext());
            String ddl = statements.next().getSql().replaceAll("\\s+", " ");
            assertTrue(ddl.contains("CREATE TABLE pm_intake_test_input_confirmation"));
            assertTrue(ddl.contains("deployment_id VARCHAR(36) NOT NULL PRIMARY KEY"));
            assertFalse(statements.hasNext(), "不修改旧表或补建确认资格");
        }
    }
}
