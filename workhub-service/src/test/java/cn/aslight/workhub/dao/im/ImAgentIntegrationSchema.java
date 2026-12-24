package cn.aslight.workhub.dao.im;

import cn.aslight.workhub.service.system.PermissionTestSchema;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;

/**
 * REQ-f28567e3 的 H2（MODE=MySQL）测试底座：迁移前的表、一期迁移的拆分与执行。
 * 权限表与快照沿用 {@link PermissionTestSchema}；配置项表和数字员工表取真实迁移的建表语句；
 * pm_agent_run 只建对账查询用到的三列。拆分规则与其他迁移的验收用例一致（脚本里的字符串不含分号）。
 * service.im 包里需要库的测试也从这里建表，与 dao.im 的用例共用同一份结构。
 */
public final class ImAgentIntegrationSchema {

    static final String MIGRATION =
            "../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261224_093500__im_agent_integration.sql";
    /** 目录「Agent团队」由这条迁移建立，一期迁移的菜单挂在它下面。 */
    static final String AGENT_TEAM_MENU =
            "../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261219_200000__agent_team_menu.sql";
    static final List<String> NEW_TABLES = List.of(
            "pm_agent_im_binding", "pm_agent_im_task", "pm_agent_im_group_setting", "pm_im_identity");

    private ImAgentIntegrationSchema() {
    }

    /** 迁移前的结构与数据：权限表（含 visible、built_in 两列）与运行库快照、「Agent团队」目录、配置项表、数字员工表、账号表、轮次表。 */
    public static void create(JdbcTemplate jdbc) {
        PermissionTestSchema.createPreMigrationSchema(jdbc);
        PermissionTestSchema.applyStructure(jdbc);
        jdbc.execute("ALTER TABLE sys_user ADD COLUMN display_name VARCHAR(128) NOT NULL DEFAULT ''");
        jdbc.execute("ALTER TABLE sys_user ADD COLUMN email VARCHAR(128) NULL");
        // 与 V1__init.sql 的 sys_config_item 一致
        jdbc.execute("""
                CREATE TABLE `sys_config_item` (
                  `id` BIGINT NOT NULL AUTO_INCREMENT,
                  `config_group` VARCHAR(128) NOT NULL,
                  `config_key` VARCHAR(128) NOT NULL,
                  `config_name` VARCHAR(128) NOT NULL,
                  `value_type` VARCHAR(32) NOT NULL,
                  `plain_value` TEXT NULL,
                  `encrypted_value` TEXT NULL,
                  `masked_value` VARCHAR(255) NULL,
                  `enabled` TINYINT(1) NOT NULL DEFAULT 1,
                  `remark` VARCHAR(255) NULL,
                  `created_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                  `updated_at` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP,
                  PRIMARY KEY (`id`),
                  UNIQUE KEY `uk_sys_config_group_key` (`config_group`, `config_key`)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
        // 与 V20261104_014200__add_agent_workbench.sql 的 pm_agent_definition 一致
        jdbc.execute("""
                CREATE TABLE pm_agent_definition (
                    id VARCHAR(36) NOT NULL PRIMARY KEY,
                    name VARCHAR(128) NOT NULL,
                    configuration_json LONGTEXT NOT NULL,
                    enabled TINYINT(1) NOT NULL DEFAULT 0,
                    owner_name VARCHAR(100) NOT NULL,
                    version BIGINT NOT NULL DEFAULT 0,
                    created_at DATETIME(6) NOT NULL,
                    updated_at DATETIME(6) NOT NULL,
                    KEY idx_agent_owner (owner_name, created_at)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
        jdbc.execute("CREATE TABLE pm_agent_run (id VARCHAR(36) NOT NULL PRIMARY KEY, agent_id VARCHAR(36) NOT NULL, status VARCHAR(32) NOT NULL)");
        PermissionTestSchema.loadSnapshot(jdbc);
        PermissionTestSchema.statements(AGENT_TEAM_MENU).forEach(jdbc::execute);
    }

    /** 一期迁移的全部语句：一条加列、四条建表、八条配置项、一条权限码、一条授权。 */
    public static List<String> statements() {
        return PermissionTestSchema.statements(MIGRATION);
    }
}
