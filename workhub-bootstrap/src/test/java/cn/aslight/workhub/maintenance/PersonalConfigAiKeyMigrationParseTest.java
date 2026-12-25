package cn.aslight.workhub.maintenance;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/**
 * REQ-d3447596 T-01：个人配置页签与数字员工 AI 密钥的迁移——个人 AI 密钥表、员工类型列、轮次密钥来源列、
 * 公共 AI 密钥条目、「我的」菜单权限及授权。全部语句可重复执行。这里验证 Flyway 的 MySQL 解析器能解析、
 * 语句与约定一致；在已有库上的实际执行与重复执行在发布前另行验证。
 */
class PersonalConfigAiKeyMigrationParseTest {
    private static final String MIGRATION = "/db/schema/mysql/V20261226_100000__personal_config_ai_key.sql";

    /** 去掉注释并压成单空格的大写文本，去掉首尾空白：解析器会把前置的行注释并入语句。 */
    private static String normalized(String statement) {
        return MigrationScripts.normalized(statement).strip();
    }

    @Test
    void flywayMySqlParserAcceptsFiveIdempotentParts() throws Exception {
        List<String> statements = MigrationScripts.statements(MIGRATION);
        assertEquals(12, statements.size(), "建表 1 条、两次加列各 4 条、三类写入 3 条：" + statements);

        String table = normalized(statements.get(0));
        assertTrue(table.startsWith("CREATE TABLE IF NOT EXISTS `AI_PERSONAL_KEY` ("), table);
        assertTrue(table.contains("UNIQUE KEY `UK_AI_PERSONAL_KEY_USER` (`USER_ID`)"), "一人至多一行：" + table);
        for (String column : List.of("`SECRET_ENCRYPTED` VARCHAR(1024) NULL", "`SECRET_MASK` VARCHAR(16) NULL",
                "`LAST_USED_AT` DATETIME(6) NULL", "`VERSION` INT NOT NULL DEFAULT 0")) {
            assertTrue(table.contains(column), column);
        }

        String agentType = normalized(statements.get(1));
        assertTrue(agentType.contains("TABLE_NAME = 'PM_AGENT_DEFINITION' AND COLUMN_NAME = 'AGENT_TYPE'"), agentType);
        assertTrue(agentType.contains("'SELECT 1', 'ALTER TABLE PM_AGENT_DEFINITION ADD COLUMN AGENT_TYPE VARCHAR(16) NOT NULL DEFAULT ''PLATFORM'' COMMENT"),
                "列已存在时什么都不做；存量员工靠默认值成为平台数字员工：" + agentType);
        assertTrue(normalized(statements.get(2)).startsWith("PREPARE ADD_AGENT_TYPE_STMT FROM @ADD_AGENT_TYPE"));
        assertTrue(normalized(statements.get(3)).startsWith("EXECUTE ADD_AGENT_TYPE_STMT"));
        assertTrue(normalized(statements.get(4)).startsWith("DEALLOCATE PREPARE ADD_AGENT_TYPE_STMT"));

        String credential = normalized(statements.get(5));
        assertTrue(credential.contains("TABLE_NAME = 'PM_AGENT_RUN' AND COLUMN_NAME = 'AI_CREDENTIAL_JSON'"), credential);
        assertTrue(credential.contains("ADD COLUMN AI_CREDENTIAL_JSON TEXT NULL"), credential);
        assertTrue(normalized(statements.get(6)).startsWith("PREPARE ADD_AI_CREDENTIAL_JSON_STMT"));
        assertTrue(normalized(statements.get(7)).startsWith("EXECUTE ADD_AI_CREDENTIAL_JSON_STMT"));
        assertTrue(normalized(statements.get(8)).startsWith("DEALLOCATE PREPARE ADD_AI_CREDENTIAL_JSON_STMT"));

        String config = normalized(statements.get(9));
        assertTrue(config.startsWith("INSERT INTO `SYS_CONFIG_ITEM` ( `CONFIG_GROUP`, `CONFIG_KEY`, `CONFIG_NAME`, "
                + "`VALUE_TYPE`, `PLAIN_VALUE`, `ENABLED`, `REMARK` )"), config);
        assertTrue(config.contains("SELECT 'AI', 'PUBLICAPIKEY', '公共 AI 密钥', 'SECRET', NULL, 1,"), "密文条目，初始为空：" + config);
        assertTrue(config.contains("WHERE NOT EXISTS ( SELECT 1 FROM `SYS_CONFIG_ITEM` WHERE `CONFIG_GROUP` = 'AI' "
                + "AND `CONFIG_KEY` = 'PUBLICAPIKEY' )"), config);

        String menu = normalized(statements.get(10));
        assertTrue(menu.startsWith("INSERT INTO `SYS_PERMISSION` (`PERMISSION_CODE`, `PERMISSION_NAME`, `PERMISSION_TYPE`, "
                + "`PARENT_CODE`, `ROUTE_PATH`, `SORT_ORDER`, `ENABLED`, `REMARK`)"), menu);
        for (String fragment : List.of("'SYSTEM:PERSONAL-CONFIG:VIEW' AS `PERMISSION_CODE`", "'我的' AS `PERMISSION_NAME`",
                "'MENU' AS `PERMISSION_TYPE`", "NULL AS `PARENT_CODE`", "'/PERSONAL' AS `ROUTE_PATH`", "60 AS `SORT_ORDER`",
                "WHERE NOT EXISTS ( SELECT 1 FROM `SYS_PERMISSION` EXISTING")) {
            assertTrue(menu.contains(fragment), fragment);
        }

        String grant = normalized(statements.get(11));
        assertTrue(grant.startsWith("INSERT INTO `SYS_ROLE_PERMISSION` (`ROLE_ID`, `PERMISSION_CODE`)"), grant);
        assertTrue(grant.contains("SELECT R.`ID`, 'SYSTEM:PERSONAL-CONFIG:VIEW' FROM `SYS_ROLE` R WHERE R.`ENABLED` = 1"),
                "授予全部启用角色：" + grant);
        assertTrue(grant.contains("NOT EXISTS ( SELECT 1 FROM `SYS_ROLE_PERMISSION` EXISTING"), grant);

        for (String statement : statements) {
            String normalized = statement.toUpperCase(Locale.ROOT);
            for (String forbidden : List.of("DROP ", "TRUNCATE", "DELETE ", "UPDATE ")) {
                assertFalse(normalized.contains(forbidden), "不删不改已有数据：" + forbidden);
            }
        }
    }
}
