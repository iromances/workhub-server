package cn.aslight.workhub.dao.im;

import cn.aslight.workhub.service.system.PermissionTestSchema;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * REQ-f28567e3 的 H2（MODE=MySQL）测试底座：迁移前的表、一期迁移、改名迁移、关联迁移的拆分与执行。
 * 权限表与快照沿用 {@link PermissionTestSchema}；配置项表和数字员工表取真实迁移的建表语句；
 * pm_agent_run 只建对账查询用到的三列。拆分规则与其他迁移的验收用例一致（脚本里的字符串不含分号）。
 * service.im 包里需要库的测试也从这里建表，与 dao.im 的用例共用同一份结构。
 *
 * <p>需要库的用例调 {@link #migrate}：依次执行一期迁移、改名迁移和关联迁移，库里的表名、列名与真实库一致。
 * 改名迁移用的是 MySQL 8 的写法（RENAME TABLE、CHANGE COLUMN、RENAME INDEX），H2 不认这三种，
 * {@link #namingStatements} 把它们换成 H2 认的等价写法再执行，改名与数据的逻辑不变；
 * 关联迁移里一条 ALTER TABLE 带几个子句的写法 H2 也不认，{@link #linkStatements} 同样换成等价写法。
 * MySQL 上的真实语法由 ImAgentIntegrationMigrationTest 用 Flyway 的 MySQL 解析器校验。
 */
public final class ImAgentIntegrationSchema {

    /** 一期迁移（已执行过，文件不改）。 */
    static final String MIGRATION =
            "../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261224_093500__im_agent_integration.sql";
    /** 改名迁移（T-20）：带 im 的表、列、索引、配置、权限码、会话来源、任务码改成中性的名字。 */
    static final String NAMING_MIGRATION =
            "../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261224_235900__agent_integration_naming.sql";
    /** 关联迁移（T-23a）：关联表、待送达表、平台任务表加列、新配置项，去掉本地运行方式的数据。 */
    static final String LINK_MIGRATION =
            "../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261225_030000__agent_integration_link.sql";
    /** 目录「Agent团队」由这条迁移建立，一期迁移的菜单挂在它下面。 */
    static final String AGENT_TEAM_MENU =
            "../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261219_200000__agent_team_menu.sql";
    /** 一期迁移建出来的四张表（改名之前的名字）。 */
    static final List<String> NEW_TABLES = List.of(
            "pm_agent_im_binding", "pm_agent_im_task", "pm_agent_im_group_setting", "pm_im_identity");
    /** 改名迁移之后这四张表的名字，与 {@link #NEW_TABLES} 一一对应。 */
    static final List<String> RENAMED_TABLES = List.of(
            "pm_agent_integration_binding", "pm_agent_integration_task", "pm_agent_integration_group_setting",
            "pm_agent_integration_identity");
    /** 关联迁移建出来的两张表。 */
    static final List<String> LINK_TABLES = List.of(
            "pm_agent_integration_link", "pm_agent_integration_peer_outbox");

    private static final Pattern RENAME_PAIR = Pattern.compile("(\\w+)\\s+TO\\s+(\\w+)");
    private static final Pattern CHANGE_COLUMN = Pattern.compile("CHANGE\\s+COLUMN\\s+(\\w+)\\s+(\\w+)");
    private static final Pattern RENAME_INDEX = Pattern.compile("RENAME\\s+INDEX\\s+(\\w+)\\s+TO\\s+(\\w+)");

    private ImAgentIntegrationSchema() {
    }

    /**
     * 迁移前的结构与数据：权限表（含 visible、built_in 两列）与运行库快照、「Agent团队」目录、配置项表、数字员工表、账号表、轮次表，
     * 以及改名迁移会动到的会话表和任务调度配置（都由更早的迁移建立）。
     */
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
        // 改名迁移只改会话来源，这里只建它用到的那一列（真实表见 V20261104_014200 与 V20261210_233000）
        jdbc.execute("CREATE TABLE pm_agent_conversation (id VARCHAR(36) NOT NULL PRIMARY KEY, agent_id VARCHAR(36) NOT NULL, "
                + "source VARCHAR(16) NOT NULL DEFAULT 'USER', source_ref VARCHAR(200) NULL)");
        // 与 V20261114_100000__add_job_admin.sql 的 sys_job_config 一致（不带时间戳列）
        jdbc.execute("""
                CREATE TABLE `sys_job_config` (
                  `id` BIGINT NOT NULL AUTO_INCREMENT,
                  `job_code` VARCHAR(64) NOT NULL,
                  `job_name` VARCHAR(128) NOT NULL,
                  `schedule_type` VARCHAR(16) NOT NULL,
                  `schedule_value` VARCHAR(64) NOT NULL,
                  `default_schedule_value` VARCHAR(64) NOT NULL,
                  `enabled` TINYINT(1) NOT NULL DEFAULT 1,
                  `allow_manual_trigger` TINYINT(1) NOT NULL DEFAULT 1,
                  `param_desc` VARCHAR(512) NULL,
                  `remark` VARCHAR(255) NULL,
                  PRIMARY KEY (`id`),
                  UNIQUE KEY `uk_sys_job_config_code` (`job_code`)
                ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                """);
        PermissionTestSchema.loadSnapshot(jdbc);
        PermissionTestSchema.statements(AGENT_TEAM_MENU).forEach(jdbc::execute);
    }

    /** 一期迁移的全部语句：一条加列、四条建表、八条配置项、一条权限码、一条授权。 */
    public static List<String> statements() {
        return PermissionTestSchema.statements(MIGRATION);
    }

    /** 一期迁移、改名迁移、关联迁移依次执行完：库里的结构和数据与真实库一致。先用 {@link #create} 建好基础表再调用。 */
    public static void migrate(JdbcTemplate jdbc) {
        statements().forEach(jdbc::execute);
        namingStatements().forEach(jdbc::execute);
        linkStatements().forEach(jdbc::execute);
    }

    /** 改名迁移的全部语句（照脚本原样，MySQL 写法）。 */
    public static List<String> namingMigrationStatements() {
        return PermissionTestSchema.statements(NAMING_MIGRATION);
    }

    /** 关联迁移的全部语句（照脚本原样，MySQL 写法）。 */
    public static List<String> linkMigrationStatements() {
        return PermissionTestSchema.statements(LINK_MIGRATION);
    }

    /**
     * 改名迁移在 H2 上的等价语句：
     * <ul>
     *   <li>RENAME TABLE a TO b, c TO d → 一张表一条 ALTER TABLE a RENAME TO b；</li>
     *   <li>ALTER TABLE t CHANGE COLUMN 旧 新 类型 … COMMENT … → ALTER TABLE t RENAME COLUMN 旧 TO 新。
     *       类型、可空、默认值本来就不变，列注释 H2 不保留；新旧同名的（只改注释）跳过；</li>
     *   <li>ALTER TABLE t RENAME INDEX 旧 TO 新 → uk_ 开头的是建表语句里的 UNIQUE KEY，在 H2 里是约束，用 RENAME CONSTRAINT；
     *       其余是普通索引，用 ALTER INDEX … RENAME TO；</li>
     *   <li>UPDATE 原样执行。</li>
     * </ul>
     * 脚本里出现别的写法时直接报错，免得底座悄悄漏执行一条。
     */
    public static List<String> namingStatements() {
        List<String> h2 = new ArrayList<>();
        for (String statement : namingMigrationStatements()) {
            String upper = statement.stripLeading().toUpperCase(Locale.ROOT);
            if (upper.startsWith("RENAME TABLE")) {
                Matcher pairs = RENAME_PAIR.matcher(statement);
                while (pairs.find()) {
                    h2.add("ALTER TABLE " + pairs.group(1) + " RENAME TO " + pairs.group(2));
                }
            } else if (upper.startsWith("ALTER TABLE") && upper.contains("CHANGE COLUMN")) {
                Matcher columns = CHANGE_COLUMN.matcher(statement);
                while (columns.find()) {
                    if (!columns.group(1).equals(columns.group(2))) {
                        h2.add("ALTER TABLE " + tableOf(statement) + " RENAME COLUMN " + columns.group(1) + " TO " + columns.group(2));
                    }
                }
            } else if (upper.startsWith("ALTER TABLE") && upper.contains("RENAME INDEX")) {
                Matcher indexes = RENAME_INDEX.matcher(statement);
                while (indexes.find()) {
                    h2.add(indexes.group(1).startsWith("uk_")
                            ? "ALTER TABLE " + tableOf(statement) + " RENAME CONSTRAINT " + indexes.group(1) + " TO " + indexes.group(2)
                            : "ALTER INDEX " + indexes.group(1) + " RENAME TO " + indexes.group(2));
                }
            } else if (upper.startsWith("UPDATE ")) {
                h2.add(statement);
            } else {
                throw new IllegalStateException("改名迁移里出现了底座不认识的语句：" + statement);
            }
        }
        return List.copyOf(h2);
    }

    /**
     * 关联迁移在 H2 上的等价语句：
     * <ul>
     *   <li>CREATE TABLE IF NOT EXISTS、INSERT、UPDATE 原样执行（H2 的 MySQL 模式认得 ENGINE、CHARSET、COLLATE 和列注释）；</li>
     *   <li>ALTER TABLE … ADD COLUMN …, ADD COLUMN …, ADD KEY … → MySQL 允许一条语句里写几个子句，H2 一次只认一个：
     *       按不在括号和引号里的逗号拆开，每一段补上 ALTER TABLE 表名；</li>
     *   <li>ALTER TABLE … MODIFY COLUMN …（只为改列注释，类型和约束原样重述）→ 原样执行：H2 不保留列注释，
     *       按同样的类型和约束再改一次等于什么都没变。</li>
     * </ul>
     * 脚本里出现别的写法时直接报错，免得底座悄悄漏执行一条。
     */
    public static List<String> linkStatements() {
        List<String> h2 = new ArrayList<>();
        for (String statement : linkMigrationStatements()) {
            String body = statement.stripLeading();
            String upper = body.toUpperCase(Locale.ROOT);
            if (upper.startsWith("CREATE TABLE ") || upper.startsWith("INSERT ") || upper.startsWith("UPDATE ")) {
                h2.add(statement);
            } else if (upper.startsWith("ALTER TABLE ") && upper.contains(" ADD COLUMN ")) {
                int firstClause = upper.indexOf("ADD COLUMN");
                String head = body.substring(0, firstClause).strip() + " ";
                for (String clause : splitClauses(body.substring(firstClause))) {
                    if (!clause.stripLeading().toUpperCase(Locale.ROOT).startsWith("ADD ")) {
                        throw new IllegalStateException("关联迁移的 ALTER TABLE 里出现了底座不认识的子句：" + statement);
                    }
                    h2.add(head + clause.strip());
                }
            } else if (upper.startsWith("ALTER TABLE ") && upper.contains(" MODIFY COLUMN ")) {
                h2.add(statement);
            } else {
                throw new IllegalStateException("关联迁移里出现了底座不认识的语句：" + statement);
            }
        }
        return List.copyOf(h2);
    }

    /** 按不在括号和单引号里的逗号把一段 SQL 拆开。 */
    private static List<String> splitClauses(String text) {
        List<String> clauses = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        int depth = 0;
        boolean quoted = false;
        for (int index = 0; index < text.length(); index++) {
            char symbol = text.charAt(index);
            if (symbol == '\'') quoted = !quoted;
            if (!quoted) {
                if (symbol == '(') depth++;
                if (symbol == ')') depth--;
                if (symbol == ',' && depth == 0) {
                    clauses.add(current.toString());
                    current.setLength(0);
                    continue;
                }
            }
            current.append(symbol);
        }
        clauses.add(current.toString());
        return clauses;
    }

    /**
     * 只执行改名迁移里与某一张表有关的语句（按旧名或新名找；普通索引的改名语句不带表名，按索引名里的表名片段来认）。
     * 自建底座、只建了这一张表的用例用：整份迁移还会动配置项、权限、任务配置等别的表，那些底座里没有。
     */
    public static void applyNamingMigrationFor(JdbcTemplate jdbc, String table) {
        int index = NEW_TABLES.indexOf(table);
        if (index < 0) throw new IllegalArgumentException("不是改名迁移涉及的表：" + table);
        String renamed = RENAMED_TABLES.get(index);
        String stem = table.substring("pm_".length());
        namingStatements().stream()
                .filter(statement -> statement.contains(table) || statement.contains(renamed)
                        || (statement.startsWith("ALTER INDEX ") && statement.contains(stem)))
                .forEach(jdbc::execute);
    }

    private static String tableOf(String alterTable) {
        return alterTable.stripLeading().substring("ALTER TABLE".length()).strip().split("\\s+")[0];
    }
}
