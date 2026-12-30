package cn.aslight.workhub.maintenance;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 使用 Flyway 的 MySQL 解析器校验部署脚本。H2 的实际执行与业务兼容性由信号测试基座覆盖。 */
class SignalIncidentLifecycleMigrationTest {
    private static final String MIGRATION = "/db/schema/mysql/V20261227_100000__signal_incident_lifecycle.sql";

    @Test
    void onlyHistoricalStoppedRowsAreUpdatedAndNothingIsDeleted() throws Exception {
        var statements = MigrationScripts.statements(MIGRATION).stream().map(MigrationScripts::normalized)
                .map(String::strip).toList();
        var updates = statements.stream().filter(sql -> sql.startsWith("UPDATE ")).toList();
        assertEquals(1, updates.size());
        assertTrue(updates.getFirst().endsWith("WHERE STATUS = 'STOPPED'"));
        assertTrue(statements.stream().anyMatch(sql -> sql.startsWith("CREATE TABLE OPS_SIGNAL_PENDING_EXECUTION")));
        assertTrue(statements.stream().anyMatch(sql -> sql.startsWith("CREATE TABLE OPS_SIGNAL_FAILED_MONITOR")));
        assertTrue(statements.stream().noneMatch(sql -> sql.contains("DROP ") || sql.contains("DELETE FROM ") || sql.contains("TRUNCATE ")));
    }
}
