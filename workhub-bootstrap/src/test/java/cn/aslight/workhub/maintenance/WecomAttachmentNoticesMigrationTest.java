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

class WecomAttachmentNoticesMigrationTest {
    private static final String MIGRATION = "/db/schema/mysql/V20261223_135500__wecom_attachment_notices.sql";

    @Test
    void onlyAddsOneNullableColumnToTheIntake() throws Exception {
        String sql;
        try (var input = getClass().getResourceAsStream(MIGRATION)) {
            assertNotNull(input);
            sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        var parser = new MySQLParser(new FluentConfiguration().placeholderReplacement(false), new ParsingContext());
        try (var statements = parser.parse(new StringResource(sql))) {
            assertTrue(statements.hasNext());
            String ddl = statements.next().getSql().replaceAll("\\s+", " ").trim();
            assertTrue(ddl.matches(".*ALTER TABLE `pm_intake_record` ADD COLUMN `wecom_attachment_notices_json` "
                    + "MEDIUMTEXT NULL( COMMENT '[^']*')?;?"), ddl);
            assertFalse(statements.hasNext(), "存量需求无需回填，附件表也无需变更");
        }
    }
}
