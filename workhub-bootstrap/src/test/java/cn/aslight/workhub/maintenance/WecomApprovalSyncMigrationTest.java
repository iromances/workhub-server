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

/** REQ-1a5980f6：企微审批同步只新建三张表，不改既有表和数据。 */
class WecomApprovalSyncMigrationTest {
    private static final List<String> TABLES = List.of("pm_intake_wecom_approval",
            "pm_intake_wecom_approval_approver", "pm_intake_wecom_approval_sync_state");

    @Test void createsThreeNewTablesWithoutTouchingExistingData() throws Exception {
        String sql;
        try (var input = getClass().getResourceAsStream("/db/schema/mysql/V20261217_235900__wecom_approval_sync.sql")) {
            sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        var parser = new MySQLParser(new FluentConfiguration().placeholderReplacement(false), new ParsingContext());
        List<String> statements = new ArrayList<>();
        try (var it = parser.parse(new StringResource(sql))) { while (it.hasNext()) statements.add(it.next().getSql()); }
        assertEquals(3, statements.size());
        for (int index = 0; index < TABLES.size(); index++) {
            // 解析器会把前置行注释并入语句，仅断言语句体。
            assertTrue(statements.get(index).contains("CREATE TABLE IF NOT EXISTS `" + TABLES.get(index) + "`"),
                    TABLES.get(index));
            assertFalse(statements.get(index).contains("ALTER TABLE"), "只能新建表");
        }
        // 列默认值里的 ON UPDATE CURRENT_TIMESTAMP 是合法 DDL，数据变更语句以关键字组合排除。
        for (String forbidden : List.of("DROP ", "DELETE FROM", "INSERT INTO", "TRUNCATE")) {
            assertFalse(sql.toUpperCase().contains(forbidden), forbidden);
        }
        // 注释行里提到的既有表名不算；语句体里不应出现任何既有表。
        for (String statement : statements) {
            for (String existing : List.of("pm_intake_record", "sys_user", "sys_job_config", "sys_config_item")) {
                assertFalse(statement.contains(existing), existing);
            }
        }
    }

    @Test void uniqueKeysAndIndexesMatchDesign() throws Exception {
        String sql;
        try (var input = getClass().getResourceAsStream("/db/schema/mysql/V20261217_235900__wecom_approval_sync.sql")) {
            sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        assertTrue(sql.contains("UNIQUE KEY `uk_intake_wecom_approval_code` (`corp_id`, `approval_code`)"));
        assertTrue(sql.contains("KEY `idx_intake_wecom_approval_list` (`corp_id`, `template_type`, `status`, `apply_time`, `id`)"));
        assertTrue(sql.contains("KEY `idx_intake_wecom_approval_refresh` (`corp_id`, `status`, `apply_time`, `detail_synced_at`)"));
        assertTrue(sql.contains("UNIQUE KEY `uk_intake_wecom_approver` (`approval_id`, `userid`)"));
        assertTrue(sql.contains("KEY `idx_intake_wecom_approver_user` (`userid`, `approval_id`)"));
        assertTrue(sql.contains("UNIQUE KEY `uk_intake_wecom_sync_state_corp` (`corp_id`)"));
        assertEquals(3, sql.split("ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;", -1).length - 1);
    }
}
