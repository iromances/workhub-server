package cn.aslight.workhub.service.ops;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * REQ-8537152e：在 H2（MODE=MySQL）上建立工单表并应用阶段 1 迁移。
 * 迁移本身不改；H2 与 MySQL 的差异只在语法层面，这里做等价改写：单条 ALTER 的多个 ADD COLUMN 拆成多条、
 * UPDATE 的 SET 目标去掉表别名前缀。语句语义不变。
 */
public final class PatrolClosedLoopSchema {
    /** 工单主表与轨迹表的建表迁移（REQ-2c66af44），这里只执行其中的建表语句。 */
    static final String TICKET_MIGRATION = "V20261214_100000__iteration_tickets.sql";
    /** 巡检团队问题发现与通报闭环阶段 1 迁移。 */
    static final String STAGE1_MIGRATION = "V20261219_100000__patrol_closed_loop_stage1.sql";
    private static final Pattern COMMENT_LINE = Pattern.compile("(?m)^\\s*--.*$");
    private static final Pattern ALIAS_IN_SET = Pattern.compile("SET\\s+t\\.`(\\w+)`");

    private PatrolClosedLoopSchema() {
    }

    /** H2 缺少 JSON_MERGE_PATCH。该迁移只给原标准新增一项完整的 automatic 对象。 */
    public static String mergeStandard(String before, String patch) {
        var json = new ObjectMapper();
        var content = (ObjectNode) json.readTree(before);
        var addition = json.readTree(patch);
        if (addition.size() != 1 || !addition.path("automatic").isObject() || content.hasNonNull("automatic")) {
            throw new IllegalArgumentException("该适配仅用于首次追加自动判级条件");
        }
        content.set("automatic", addition.path("automatic"));
        return json.writeValueAsString(content);
    }

    public static void apply(Connection connection) throws Exception {
        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE ALIAS IF NOT EXISTS JSON_MERGE_PATCH FOR \"" +
                    PatrolClosedLoopSchema.class.getName() + ".mergeStandard\"");
            for (String text : ticketTableStatements()) statement.execute(text);
            for (String text : stage1Statements()) statement.execute(text);
            for (String text : migrationStatements("V20261223_020000__patrol_grading_baseline.sql")) {
                // 阶段一没有状态翻转表。该索引在信号测试的阶段二建表后验证。
                if (!text.contains("ops_monitor_status_transition")) statement.execute(text);
            }
            for (String text : migrationStatements("V20261223_030000__patrol_report_and_targets.sql")) {
                if (text.contains("ops_patrol_notify_policy")) statement.execute(text);
            }
            for (String text : migrationStatements("V20261223_040000__patrol_assessments.sql")) {
                statement.execute(text.replace(" CHARACTER SET utf8mb4 COLLATE utf8mb4_bin", "")
                        .replace("UTC_TIMESTAMP()", "CURRENT_TIMESTAMP"));
            }
            for (String text : migrationStatements("V20270101_190000__patrol_p0_reminders.sql")) {
                statement.execute(text);
            }
        }
    }

    static List<String> ticketTableStatements() throws Exception {
        // 只取两条建表语句；其后是权限登记（依赖 sys_permission 等表）与 MySQL 专有的 SET @tpl / SHA2 提示词登记，与本需求无关
        return split(migrationText(TICKET_MIGRATION)).stream()
                .filter(text -> text.startsWith("CREATE TABLE"))
                .toList();
    }

    static List<String> stage1Statements() throws Exception {
        return migrationStatements(STAGE1_MIGRATION);
    }

    public static List<String> migrationStatements(String name) throws Exception {
        List<String> statements = new ArrayList<>();
        for (String text : split(migrationText(name))) {
            if (text.startsWith("ALTER TABLE ") && text.contains("\n")) {
                // 多子句 ALTER：迁移里一行一个子句，拆成等价的多条
                String[] lines = text.split("\n");
                for (int i = 1; i < lines.length; i++) {
                    String clause = lines[i].strip();
                    if (clause.isEmpty()) continue;
                    statements.add(lines[0].strip() + " " + (clause.endsWith(",") ? clause.substring(0, clause.length() - 1) : clause));
                }
            } else if (text.startsWith("UPDATE ")) {
                statements.add(ALIAS_IN_SET.matcher(text).replaceAll("SET `$1`"));
            } else {
                statements.add(text);
            }
        }
        return statements;
    }

    /** 去掉注释行后按分号拆分。迁移里的说明文字用的是全角分号。 */
    private static List<String> split(String sql) {
        List<String> statements = new ArrayList<>();
        for (String statement : COMMENT_LINE.matcher(sql).replaceAll("").split(";")) {
            if (!statement.isBlank()) statements.add(statement.strip());
        }
        return statements;
    }

    /** 阶段 1 迁移原文，供校验脚本只做新增。 */
    public static String stage1Sql() throws Exception {
        return migrationText(STAGE1_MIGRATION);
    }

    private static String migrationText(String file) throws Exception {
        return Files.readString(migrationPath(file)).replace("\r\n", "\n");
    }

    /** 兼容从仓库根或 workhub-service 目录启动的测试。 */
    private static Path migrationPath(String file) {
        Path path = Path.of("..", "workhub-bootstrap", "src", "main", "resources", "db", "schema", "mysql", file);
        if (!Files.isRegularFile(path)) {
            path = Path.of("workhub-bootstrap", "src", "main", "resources", "db", "schema", "mysql", file);
        }
        return path;
    }
}
