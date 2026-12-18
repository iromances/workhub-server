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
 * REQ-47e72fa4 v1.3：企微审批同步表加正文与附件的同步状态列。
 * 不允许为空、默认 0（待补读），存量行因此都会被同步任务立即补读；只加这一列，不改既有数据与其他表。
 */
class WecomApprovalContentStatusMigrationTest {
    private static final String MIGRATION = "/db/schema/mysql/V20261218_193000__wecom_approval_content_status.sql";

    @Test void addsOneNonNullStatusColumnDefaultingToPending() throws Exception {
        String sql;
        try (var input = getClass().getResourceAsStream(MIGRATION)) {
            sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        var parser = new MySQLParser(new FluentConfiguration().placeholderReplacement(false), new ParsingContext());
        List<String> statements = new ArrayList<>();
        try (var it = parser.parse(new StringResource(sql))) { while (it.hasNext()) statements.add(it.next().getSql()); }
        assertEquals(1, statements.size());
        // 飞行的解析结果保留注释行：说明文字里提到了附件表，校验可执行语句时要先去掉注释。
        String statement = statements.get(0).replaceAll("--[^\\n]*", "").replaceAll("\\s+", " ").trim();
        assertTrue(statement.contains("ALTER TABLE `pm_intake_wecom_approval` ADD COLUMN `content_status` INT NOT NULL DEFAULT 0"),
                statement);
        for (String forbidden : List.of("DROP ", "MODIFY ", "CHANGE ", "RENAME ", "DELETE FROM", "INSERT INTO", "UPDATE ",
                "TRUNCATE")) {
            assertFalse(statement.toUpperCase().contains(forbidden), forbidden);
        }
        for (String untouched : List.of("pm_intake_record", "sys_user", "pm_attachment",
                "pm_intake_wecom_approval_approver", "pm_intake_wecom_approval_sync_state")) {
            assertFalse(statement.contains(untouched), untouched);
        }
    }
}
