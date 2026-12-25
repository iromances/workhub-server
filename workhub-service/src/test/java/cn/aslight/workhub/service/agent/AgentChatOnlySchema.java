package cn.aslight.workhub.service.agent;

import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * REQ-c051a911：在 H2（MODE=MySQL）上应用“数字员工对话化收口”迁移。H2 与 MySQL 的差异只在语法层面，测试内做等价改写：
 * 单条 ALTER 的多个子句拆成多条；JSON_UNQUOTE(JSON_EXTRACT(x, '$.k')) 换成 Java 别名 {@link #jsonValueText}；
 * SET @tpl := 改 =；UPDATE 的 SET 目标去掉表别名前缀；SHA2 以别名提供（沿用 {@link AgentConversationSchema#sha2}）。
 * 语句语义不变。类与 {@link #jsonValueText} 为 public：H2 函数别名经反射调用，包私有类不可达。
 */
public final class AgentChatOnlySchema {
    static final String MIGRATION_FILE = "V20261210_233000__agent_chat_only.sql";
    /** 订正迁移：JSON null 经 JSON_UNQUOTE 成为字符串 'null' 的搬迁结果改回空值。服务测试的表结构取两份迁移之后的形态。 */
    static final String FIX_MIGRATION_FILE = "V20261211_093000__agent_chat_only_json_null.sql";
    /** 会话级模型与推理档位覆盖迁移（REQ-a94537c5）。 */
    static final String CONVERSATION_MODEL_MIGRATION_FILE = "V20261212_110000__agent_conversation_model.sql";
    /** 巡检自动建单：报告问题行新增「问题引入人」列（REQ-2c66af44 v2.2）。 */
    static final String INSPECTION_AUTO_TICKET_MIGRATION_FILE = "V20261214_110000__inspection_auto_tickets.sql";
    private static final Pattern JSON_EXTRACT = Pattern.compile("JSON_UNQUOTE\\(JSON_EXTRACT\\((.+?),\\s*'\\$\\.(\\w+)'\\)\\)");
    /** 只改写赋值目标（a.col =），子查询里的 a.id 不受影响。 */
    private static final Pattern QUALIFIED_SET = Pattern.compile("\\ba\\.(\\w+)\\s*=");
    private static final ObjectMapper JSON = new ObjectMapper();

    private AgentChatOnlySchema() {
    }

    /**
     * MySQL JSON_UNQUOTE(JSON_EXTRACT(json, '$.key')) 的等价实现，取值规则与 MySQL 一致：
     * 入参为空或路径不存在返回 null；JSON null 得到四个字符的字符串 "null"（不是空值）；字符串返回原文；其他类型返回其 JSON 文本。
     */
    public static String jsonValueText(String json, String path) {
        if (json == null || path == null || !path.startsWith("$.")) return null;
        try {
            var node = JSON.readTree(json).path(path.substring(2));
            if (node.isMissingNode()) return null;
            return node.isString() ? node.asText() : node.toString();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    /**
     * 服务测试的存量形态前置：服务测试按真实迁移链建表（到会话迁移为止），这里只补任务模式遗留表的空表桩、函数别名与种子表桩，再应用本迁移。
     * 本迁移要改工单表、清结构化报告明细；这两张表在线上都早于本迁移存在，服务测试没跑到对应迁移时先按真实迁移补建。
     */
    static void upgradeToChatOnly(Connection connection, org.springframework.jdbc.core.JdbcTemplate jdbc) throws Exception {
        applyMigrationIfMissing(connection, jdbc, "pm_agent_issue", "V20261114_200000__add_agent_issue.sql");
        applyMigrationIfMissing(connection, jdbc, "pm_agent_report", "V20261122_150000__agent_structured_reports.sql");
        for (String table : LEGACY_ONLY_TABLES) createIfMissing(jdbc, table, "(id INT)");
        createIfMissing(jdbc, "pm_agent_monitor_run", "(agent_run_id VARCHAR(36),config_id BIGINT,monitor_run_id BIGINT)");
        createIfMissing(jdbc, "pm_intake_ai_development", "(id BIGINT PRIMARY KEY,intake_id BIGINT,agent_task_id VARCHAR(64),execution_status VARCHAR(32),execution_message VARCHAR(512))");
        createIfMissing(jdbc, "sys_permission", "(permission_code VARCHAR(100) PRIMARY KEY,permission_name VARCHAR(100),permission_type VARCHAR(30),parent_code VARCHAR(100),route_path VARCHAR(200),sort_order INT,enabled INT,remark VARCHAR(500))");
        createIfMissing(jdbc, "sys_role", "(id BIGINT PRIMARY KEY,role_code VARCHAR(100))");
        createIfMissing(jdbc, "sys_role_permission", "(role_id BIGINT,permission_code VARCHAR(100))");
        createIfMissing(jdbc, "sys_job_config", "(id BIGINT AUTO_INCREMENT PRIMARY KEY,job_code VARCHAR(64) UNIQUE)");
        createIfMissing(jdbc, "ai_use_case_config", "(id BIGINT AUTO_INCREMENT PRIMARY KEY, use_case_code VARCHAR(100), prompt_template TEXT, "
                + "prompt_version INT, prompt_checksum VARCHAR(64), is_delete TINYINT(1) DEFAULT 0, delete_time TIMESTAMP, delete_by VARCHAR(64), "
                + "modify_time TIMESTAMP, modify_by VARCHAR(64))");
        jdbc.execute("CREATE ALIAS IF NOT EXISTS SHA2 FOR 'cn.aslight.workhub.service.agent.AgentConversationSchema.sha2'");
        jdbc.execute("CREATE ALIAS IF NOT EXISTS JSON_VALUE_TEXT FOR 'cn.aslight.workhub.service.agent.AgentChatOnlySchema.jsonValueText'");
        apply(connection);
        applyFile(connection, CONVERSATION_MODEL_MIGRATION_FILE);
        applyFile(connection, INSPECTION_AUTO_TICKET_MIGRATION_FILE);
        jdbc.execute("ALTER TABLE pm_agent_report_finding ADD COLUMN risk_json LONGTEXT NULL");
        AgentConversationSchema.applyMemory(connection);
        // REQ-d3447596：员工类型与轮次的密钥来源。真实迁移 V20261226_100000 用 information_schema 守卫加 PREPARE 做到可重复执行，
        // H2 不支持这一写法，这里直接补列。
        addColumnIfMissing(jdbc, "pm_agent_definition", "agent_type", "VARCHAR(16) NOT NULL DEFAULT 'PLATFORM'");
        addColumnIfMissing(jdbc, "pm_agent_run", "ai_credential_json", "TEXT");
    }

    private static void applyMigrationIfMissing(Connection connection, org.springframework.jdbc.core.JdbcTemplate jdbc,
                                                String table, String migrationFile) throws Exception {
        if (missing(jdbc, table)) {
            org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(connection,
                    new org.springframework.core.io.FileSystemResource(migrationPath(migrationFile)));
        }
    }

    private static boolean missing(org.springframework.jdbc.core.JdbcTemplate jdbc, String table) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables WHERE table_name = ?", Integer.class, table.toUpperCase());
        return count == null || count == 0;
    }

    private static void createIfMissing(org.springframework.jdbc.core.JdbcTemplate jdbc, String table, String columns) {
        if (missing(jdbc, table)) jdbc.execute("CREATE TABLE " + table + columns);
    }

    /** 列已存在时不再添加；服务测试的表结构取迁移之后的形态。 */
    private static void addColumnIfMissing(org.springframework.jdbc.core.JdbcTemplate jdbc, String table, String column, String definition) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns WHERE table_name = ? AND column_name = ?",
                Integer.class, table.toUpperCase(), column.toUpperCase());
        if (count == null || count == 0) jdbc.execute("ALTER TABLE " + table + " ADD COLUMN " + column + " " + definition);
    }

    private static final List<String> LEGACY_ONLY_TABLES = List.of(
            "pm_agent_task", "pm_agent_artifact", "pm_agent_code_workspace", "pm_agent_code_operation", "pm_agent_observation",
            "pm_agent_change_set", "pm_agent_delivery", "pm_agent_release_approval", "pm_agent_deployment", "pm_agent_release_resource",
            "pm_agent_release_plan", "pm_agent_release_plan_step", "pm_agent_release_review", "pm_agent_release_step_dependency",
            "pm_agent_inspection_stream", "pm_agent_inspection_item", "pm_agent_inspection_analysis", "pm_agent_inspection_call",
            "pm_agent_verification", "pm_agent_verification_sample", "pm_agent_verification_call",
            "pm_agent_build_test", "pm_agent_build_test_call",
            "pm_autonomy_case", "pm_autonomy_signal", "pm_autonomy_proposal", "pm_autonomy_case_run",
            "pm_autonomy_bug_link", "pm_autonomy_bug_link_request", "pm_autonomy_case_resolution");

    /** 依次执行主迁移与订正迁移，每条语句先做 H2 等价改写；与 Flyway 一致按分号拆分，跳过注释。 */
    static void apply(Connection connection) throws Exception {
        applyFile(connection, MIGRATION_FILE);
        applyFile(connection, FIX_MIGRATION_FILE);
    }

    /** 只执行一份迁移文件：迁移测试用它核对订正迁移前后的差异。 */
    static void applyFile(Connection connection, String file) throws Exception {
        List<String> statements = statements(migrationText(file));
        try (Statement statement = connection.createStatement()) {
            for (String text : statements) {
                if (Boolean.getBoolean("workhub.test.dumpMigration")) System.out.println(text);
                try {
                    statement.execute(text);
                } catch (java.sql.SQLException ex) {
                    System.out.println("== 语句失败: " + text + "\n   " + ex.getMessage());
                    try (var rows = statement.executeQuery("SELECT INDEX_NAME, TABLE_NAME, INDEX_TYPE_NAME FROM information_schema.indexes WHERE TABLE_SCHEMA='PUBLIC' AND TABLE_NAME LIKE 'PM_AGENT%'")) {
                        while (rows.next()) System.out.println("   index " + rows.getString(1) + " on " + rows.getString(2) + " (" + rows.getString(3) + ")");
                    } catch (java.sql.SQLException ignored) { }
                    throw ex;
                }
            }
        }
    }

    static List<String> statements() throws Exception {
        return statements(migrationText());
    }

    static String migrationText() {
        return migrationText(MIGRATION_FILE);
    }

    static String migrationText(String file) {
        try {
            return Files.readString(migrationPath(file)).replace("\r\n", "\n");
        } catch (Exception ex) {
            throw new IllegalStateException("无法读取迁移文件: " + migrationPath(file).toAbsolutePath(), ex);
        }
    }

    /** 兼容从仓库根或 workhub-service 目录启动的测试。 */
    private static Path migrationPath(String file) {
        Path path = Path.of("..", "workhub-bootstrap", "src", "main", "resources", "db", "schema", "mysql", file);
        if (!Files.isRegularFile(path)) {
            path = Path.of("workhub-bootstrap", "src", "main", "resources", "db", "schema", "mysql", file);
        }
        return path;
    }

    /** 迁移全文里的模板文本（与 SET @tpl 一致），供校验 checksum 与模板登记测试使用。 */
    static String templateText() {
        var matcher = Pattern.compile("SET @tpl := '([\\s\\S]*?)';").matcher(migrationText());
        if (!matcher.find()) throw new IllegalStateException("迁移文本中应有提示词模板块");
        return matcher.group(1);
    }

    static List<String> statements(String sql) {
        List<String> result = new ArrayList<>();
        for (String statement : split(sql)) {
            String text = JSON_EXTRACT.matcher(statement).replaceAll("JSON_VALUE_TEXT($1, '\\$.$2')")
                    .replace("SET @tpl := ", "SET @tpl = ");
            text = QUALIFIED_SET.matcher(text).replaceAll("$1 =");
            // MySQL 字符串字面量里的 \n 是换行，H2 按原样保留两个字符；换成真实换行
            text = text.replace("'\\n\\n", "'\n\n");
            if (!text.startsWith("ALTER TABLE ") || !text.contains("\n")) {
                result.add(text);
                continue;
            }
            // 多子句 ALTER：迁移里一行一个子句，拆成等价的多条
            String[] lines = text.split("\n");
            for (int i = 1; i < lines.length; i++) {
                String clause = lines[i].strip();
                if (clause.isEmpty()) continue;
                result.add(lines[0].strip() + " " + (clause.endsWith(",") ? clause.substring(0, clause.length() - 1) : clause));
            }
        }
        return result;
    }

    /** 按分号拆分语句：跳过单引号字符串里的分号，丢弃 -- 注释。 */
    private static List<String> split(String sql) {
        List<String> statements = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (!quoted && c == '-' && i + 1 < sql.length() && sql.charAt(i + 1) == '-') {
                while (i < sql.length() && sql.charAt(i) != '\n') i++;
                continue;
            }
            if (c == '\'') {
                if (quoted && i + 1 < sql.length() && sql.charAt(i + 1) == '\'') {
                    current.append("''");
                    i++;
                    continue;
                }
                quoted = !quoted;
            }
            if (c == ';' && !quoted) {
                if (!current.toString().isBlank()) statements.add(current.toString().strip());
                current.setLength(0);
            } else {
                current.append(c);
            }
        }
        if (!current.toString().isBlank()) statements.add(current.toString().strip());
        return statements;
    }
}
