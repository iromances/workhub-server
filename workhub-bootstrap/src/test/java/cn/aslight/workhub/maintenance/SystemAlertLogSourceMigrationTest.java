package cn.aslight.workhub.maintenance;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * REQ-ac608c0d：系统预警范围可选 ELK 或华为云 LTS。给范围加来源列（存量全部是 ELK）、建日志流表、
 * 把信号来源的种子显示名改成中性的。不删不改任何事件和范围数据。
 * 在 H2 上的实际执行由服务层的测试覆盖（SystemAlertCollectionStoreTest、SystemAlertVerificationQueryServiceTest），
 * 这里只验证 Flyway 的 MySQL 解析器能解析、结构与约定一致。
 */
class SystemAlertLogSourceMigrationTest {
    private static final String MIGRATION = "/db/schema/mysql/V20261225_000500__system_alert_log_source.sql";

    @Test
    void addsSourceTypeAndStreamTableAndOnlyRenamesTheSeededSignalSource() throws Exception {
        List<String> statements = MigrationScripts.statements(MIGRATION);
        assertEquals(4, statements.size(), statements.toString());

        // 来源列追加在表尾、带默认值：存量范围一行不用改就都是 ELK。
        String column = MigrationScripts.tight(statements.get(0));
        assertTrue(column.startsWith("ALTERTABLEops_system_alert_scopeADDCOLUMNsource_typeVARCHAR(16)NOTNULLDEFAULT'ELK'"), column);
        assertFalse(MigrationScripts.normalized(statements.get(0)).contains("AFTER"), column);

        String check = MigrationScripts.normalized(statements.get(1)).strip();
        assertTrue(check.contains("ALTER TABLE OPS_SYSTEM_ALERT_SCOPE ADD CONSTRAINT CHK_OPS_SYSTEM_ALERT_SCOPE_SOURCE CHECK (SOURCE_TYPE IN ('ELK', 'LTS'))"), check);

        String table = MigrationScripts.normalized(statements.get(2)).strip();
        assertTrue(table.startsWith("CREATE TABLE IF NOT EXISTS `OPS_SYSTEM_ALERT_SCOPE_STREAM` ("), table);
        assertTrue(table.contains("`SCOPE_ID` BIGINT NOT NULL"), table);
        assertTrue(table.contains("`LOG_GROUP_ID` VARCHAR(64) NOT NULL"), table);
        assertTrue(table.contains("`LOG_STREAM_ID` VARCHAR(64) NOT NULL"), table);
        assertTrue(table.contains("UNIQUE KEY `UK_OPS_ALERT_SCOPE_STREAM` (`SCOPE_ID`, `LOG_GROUP_ID`, `LOG_STREAM_ID`)"), table);
        assertTrue(table.contains("KEY `IDX_OPS_ALERT_SCOPE_STREAM_ORDER` (`SCOPE_ID`, `SORT_ORDER`, `ID`)"), table);

        // 只改仍是种子值的显示名：用户自己改过名字的行不覆盖；来源编码是固定身份，不动。
        String rename = MigrationScripts.normalized(statements.get(3)).strip();
        assertTrue(rename.startsWith("UPDATE OPS_SIGNAL_SOURCE SET SOURCE_NAME = '错误日志（系统预警采集）'"), rename);
        assertTrue(rename.contains("WHERE SOURCE_CODE = 'ELK' AND SOURCE_NAME = 'ELK 错误日志'"), rename);
        // 只改 SET 里列出的那几列，来源编码只出现在 WHERE 条件里。
        assertFalse(rename.substring(rename.indexOf("SET"), rename.indexOf("WHERE")).contains("SOURCE_CODE"), rename);

        String all = MigrationScripts.normalized(String.join(";", statements));
        for (String forbidden : List.of("DROP ", "DELETE FROM", "TRUNCATE", "MODIFY ", "CHANGE ", "RENAME ", "ALTER TABLE OPS_SYSTEM_ALERT_EVENT")) {
            assertFalse(all.contains(forbidden), "不改结构和数据：" + forbidden);
        }
    }
}
