package cn.aslight.workhub.service.test;

import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * REQ-e28a2785：在 H2（MODE=MySQL）上执行本需求的迁移脚本。
 * 迁移本身不改；H2 与 MySQL 的差异只在语法层面，这里做等价改写：表尾的排序规则与表注释去掉，
 * 一条 ALTER 里的多个 ADD COLUMN 拆成多条。语句语义不变。
 */
public final class TestMigrationTestSupport {
    private static final Pattern COMMENT_LINE = Pattern.compile("(?m)^\\s*--.*$");
    private static final Pattern TABLE_TAIL = Pattern.compile("\\s+ENGINE=InnoDB\\s+DEFAULT CHARSET=utf8mb4(\\s+COLLATE=\\w+)?(\\s+COMMENT='[^']*')?");

    private TestMigrationTestSupport() {
    }

    public static String migrationSql(String file) throws Exception {
        Path path = Path.of("..", "workhub-bootstrap", "src", "main", "resources", "db", "schema", "mysql", file);
        if (!Files.isRegularFile(path)) {
            path = Path.of("workhub-bootstrap", "src", "main", "resources", "db", "schema", "mysql", file);
        }
        return Files.readString(path).replace("\r\n", "\n");
    }

    /** 去掉注释行后按分号拆分。迁移里的说明文字用全角分号，不会误拆。 */
    public static List<String> statements(String sql) {
        List<String> statements = new ArrayList<>();
        for (String statement : COMMENT_LINE.matcher(sql).replaceAll("").split(";")) {
            if (!statement.isBlank()) statements.add(h2Compatible(statement.strip()));
        }
        return statements;
    }

    public static void apply(JdbcTemplate jdbc, String file) throws Exception {
        applySql(jdbc, migrationSql(file));
    }

    /** 执行一段已经读出来的脚本。 */
    public static void applySql(JdbcTemplate jdbc, String sql) {
        for (String statement : statements(sql)) jdbc.execute(statement);
    }

    /**
     * 脚本里某一整行之前的部分。迁移的文件头说明里也会提到这一行，所以要按整行找，不能用 indexOf 找子串。
     * 文本以 {@code \n} 换行（{@link #migrationSql} 已经统一过）。
     */
    public static String beforeLine(String sql, String line) {
        int end = sql.indexOf("\n" + line + "\n");
        if (end < 0) throw new IllegalArgumentException("脚本里没有这一行：" + line);
        return sql.substring(0, end + 1);
    }

    private static String h2Compatible(String statement) {
        String text = TABLE_TAIL.matcher(statement).replaceAll("");
        if (statement.startsWith("ALTER TABLE ") && statement.contains("\n")) {
            // 多子句 ALTER：迁移里一行一个子句，拆成等价的多条
            StringBuilder split = new StringBuilder();
            String[] lines = statement.split("\n");
            String head = lines[0].strip();
            for (int i = 1; i < lines.length; i++) {
                String clause = lines[i].strip();
                if (clause.isEmpty()) continue;
                if (!split.isEmpty()) split.append('\n');
                split.append(head).append(' ').append(clause.endsWith(",") ? clause.substring(0, clause.length() - 1) : clause);
            }
            return split.toString();
        }
        return text;
    }
}
