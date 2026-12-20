package cn.aslight.workhub.maintenance;

import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.core.internal.parser.ParsingContext;
import org.flywaydb.core.internal.resource.StringResource;
import org.flywaydb.database.mysql.MySQLParser;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** 按 Flyway 的 MySQL 解析器把 classpath 上的一条迁移拆成语句，供校验迁移脚本的测试用。 */
final class MigrationScripts {

    private MigrationScripts() {
    }

    static List<String> statements(String migration) throws Exception {
        String sql;
        try (var input = MigrationScripts.class.getResourceAsStream(migration)) {
            sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        var parser = new MySQLParser(new FluentConfiguration().placeholderReplacement(false), new ParsingContext());
        List<String> statements = new ArrayList<>();
        try (var it = parser.parse(new StringResource(sql))) { while (it.hasNext()) statements.add(it.next().getSql()); }
        return statements;
    }

    /** 把一条语句整理成单空格分隔的大写文本，注释也去掉；按词查关键字用。 */
    static String normalized(String sql) {
        return withoutComments(sql).replaceAll("\\s+", " ").toUpperCase(java.util.Locale.ROOT);
    }

    static String withoutComments(String sql) {
        return sql.replaceAll("--[^\\n]*", "");
    }

    /** 去掉注释与全部空白：断言不受脚本里换行位置的影响。 */
    static String tight(String sql) {
        return withoutComments(sql).replaceAll("\\s+", "");
    }
}
