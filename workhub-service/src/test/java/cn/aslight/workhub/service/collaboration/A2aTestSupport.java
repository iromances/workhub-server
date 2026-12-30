package cn.aslight.workhub.service.collaboration;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * REQ-79894896 员工委派测试的支撑：H2 的函数别名，以及把 MySQL 迁移与 agent 测试包里的建表步骤搬到 H2（MODE=MySQL）上。
 * 只改写语法层面：多子句的 ALTER TABLE 拆成等价的多条、去掉 ENGINE 选项与 INVISIBLE（H2 不识别），语句语义不变。
 * 类与 {@link #utcTimestamp} 为 public：H2 函数别名经反射调用，包私有不可达。
 */
public final class A2aTestSupport {
    private static final Path MIGRATIONS = Path.of("..", "workhub-bootstrap", "src", "main", "resources", "db", "schema", "mysql");

    private A2aTestSupport() {}

    /** MySQL 的 UTC_TIMESTAMP(6)：PeerTraffic 用数据库时钟算滚动窗口，H2 没有这个函数。精度参数忽略。 */
    public static Timestamp utcTimestamp(int precision) { return Timestamp.from(Instant.now()); }

    /** 依次执行迁移目录下的几份脚本。 */
    static void migrate(Connection connection, String... files) throws Exception {
        List<String> scripts = new ArrayList<>();
        for (String file : files) scripts.add(Files.readString(migration(file)).replace("\r\n", "\n"));
        execute(connection, scripts);
    }

    /**
     * 协作平台的增量迁移与本需求的 A2A 迁移：清单与 CollaborationMysqlTest 相同（V20261216_ 开头的 15 份加协作守卫一份），
     * 外加建立 pm_a2a_* 表与连接表新列的那一份。
     */
    static void collaborationSchema(Connection connection) throws Exception {
        List<String> files = new ArrayList<>();
        try (var listed = Files.list(migrationsDirectory())) {
            listed.map(path -> path.getFileName().toString()).filter(name -> name.startsWith("V20261216_")).sorted().forEach(files::add);
        }
        if (files.size() != 15) throw new IllegalStateException("协作迁移清单已变化，预期 15 份 V20261216_ 迁移，实际 " + files.size());
        files.add("V20261218_144000__agent_collab_assist_guard.sql");
        files.add("V20261224_120000__agent_a2a_access.sql");
        migrate(connection, files.toArray(String[]::new));
    }

    /** 执行一段已经读出的 SQL 文本。 */
    static void execute(Connection connection, List<String> scripts) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            for (String script : scripts) {
                for (String text : split(script)) {
                    String single = text.replaceAll("(?i)\\s+INVISIBLE\\b", "");
                    // 迁移里一行一个子句：拆成等价的多条 ALTER，ENGINE 选项不是子句。
                    if (!single.toUpperCase(Locale.ROOT).startsWith("ALTER TABLE ") || !single.contains("\n")) {
                        statement.execute(single);
                        continue;
                    }
                    String[] lines = single.strip().split("\n");
                    for (int i = 1; i < lines.length; i++) {
                        String clause = lines[i].strip();
                        if (clause.isEmpty() || clause.toUpperCase(Locale.ROOT).startsWith("ENGINE=")) continue;
                        statement.execute(lines[0].strip() + " " + clause.replaceAll("[,;]$", ""));
                    }
                }
            }
        }
    }

    /** 按分号拆分语句：跳过 -- 与块注释，单引号里的分号不算结束。 */
    static List<String> split(String sql) {
        List<String> statements = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (!quoted && c == '-' && i + 1 < sql.length() && sql.charAt(i + 1) == '-') {
                while (i < sql.length() && sql.charAt(i) != '\n') i++;
                continue;
            }
            if (!quoted && c == '/' && i + 1 < sql.length() && sql.charAt(i + 1) == '*') {
                int end = sql.indexOf("*/", i + 2);
                i = end < 0 ? sql.length() : end + 1;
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
            } else current.append(c);
        }
        if (!current.toString().isBlank()) statements.add(current.toString().strip());
        return statements;
    }

    /** agent 测试包里的建表步骤是包私有的，这里借来用，口径与 AgentOrgTestBase 相同。 */
    static void agentSchema(Connection connection, org.springframework.jdbc.core.JdbcTemplate jdbc) throws Exception {
        invoke("cn.aslight.workhub.service.agent.AgentConversationSchema", "apply",
                new Class<?>[]{Connection.class}, connection);
        invoke("cn.aslight.workhub.service.agent.AgentChatOnlySchema", "upgradeToChatOnly",
                new Class<?>[]{Connection.class, org.springframework.jdbc.core.JdbcTemplate.class}, connection, jdbc);
    }

    static Path migration(String file) { return migrationsDirectory().resolve(file); }

    /** 迁移目录：Maven 在模块目录下运行测试；从仓库根目录运行时少一层。 */
    private static Path migrationsDirectory() {
        Path nested = Path.of("workhub-bootstrap", "src", "main", "resources", "db", "schema", "mysql");
        return Files.isDirectory(MIGRATIONS) ? MIGRATIONS : nested;
    }

    private static void invoke(String type, String method, Class<?>[] parameters, Object... arguments) throws Exception {
        var accessor = Class.forName(type).getDeclaredMethod(method, parameters);
        accessor.setAccessible(true);
        accessor.invoke(null, arguments);
    }
}
