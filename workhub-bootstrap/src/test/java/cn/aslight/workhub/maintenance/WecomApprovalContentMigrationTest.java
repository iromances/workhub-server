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

/** REQ-47e72fa4 v1.2：企微审批同步表加正文列，只给单据表加一列可空的 MEDIUMTEXT，不改既有数据。 */
class WecomApprovalContentMigrationTest {
    private static final String MIGRATION = "/db/schema/mysql/V20261218_180000__wecom_approval_content.sql";

    @Test void addsOneNullableContentColumnToTheApprovalTableOnly() throws Exception {
        String sql;
        try (var input = getClass().getResourceAsStream(MIGRATION)) {
            sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        var parser = new MySQLParser(new FluentConfiguration().placeholderReplacement(false), new ParsingContext());
        List<String> statements = new ArrayList<>();
        try (var it = parser.parse(new StringResource(sql))) { while (it.hasNext()) statements.add(it.next().getSql()); }
        assertEquals(1, statements.size());
        String statement = statements.get(0).replaceAll("\\s+", " ");
        assertTrue(statement.contains("ALTER TABLE `pm_intake_wecom_approval` ADD COLUMN `content_json` MEDIUMTEXT NULL"),
                statement);
        // 存量行必须保持可空：正文由同步任务补读，不在迁移里回填。
        for (String forbidden : List.of("NOT NULL", "DROP ", "MODIFY ", "CHANGE ", "RENAME ", "DELETE FROM",
                "INSERT INTO", "UPDATE ", "TRUNCATE")) {
            assertFalse(statement.toUpperCase().contains(forbidden), forbidden);
        }
        for (String untouched : List.of("pm_intake_record", "sys_user", "pm_intake_wecom_approval_approver",
                "pm_intake_wecom_approval_sync_state")) {
            assertFalse(statement.contains(untouched), untouched);
        }
    }
}
