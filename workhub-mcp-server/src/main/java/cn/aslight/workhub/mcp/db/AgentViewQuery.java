package cn.aslight.workhub.mcp.db;

import cn.aslight.workhub.mcp.security.AgentSensitiveFields;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 仅编译受限视图的小范围 SELECT 语法。标识符取自清单，操作符为固定集合，条件值绑定。
 * 未识别的输入一律拒绝，不把原 SQL 拼回生成语句。
 */
record AgentViewQuery(String sql, List<Object> parameters, String viewName) {
    private static final Pattern TOKEN = Pattern.compile(
            "\\s++|`[a-zA-Z_][a-zA-Z_0-9]{0,63}`|[a-zA-Z_][a-zA-Z_0-9]{0,63}|"
            + "'[^'\\\\\\p{Cntrl}]{0,256}'|-?[0-9]{1,38}(?:\\.[0-9]{1,18})?|<=|>=|<>|!=|[<>=.,()*;]");
    private static final List<String> OPERATORS = List.of("=", "!=", "<>", "<", "<=", ">", ">=");

    static AgentViewQuery compile(String raw, AgentViewPolicy policy, int maxRows) {
        if (raw == null || raw.length() > 16_384 || maxRows <= 0) throw invalid();
        Tokens in = new Tokens(raw);
        in.expect("SELECT");
        List<String> columns = new ArrayList<>();
        boolean count = in.take("COUNT");
        if (count) {
            in.expect("(");
            in.expect("*");
            in.expect(")");
            if (in.take("AS")) in.expect("total");
        } else {
            do {
                columns.add(in.identifier());
            } while (in.take(","));
        }
        in.expect("FROM");
        String table = in.identifier();
        if (in.take(".")) {
            if (!table.equals(policy.schema())) throw invalid();
            table = in.identifier();
        }
        AgentViewPolicy.View view = policy.view(table);
        if (!view.columns().containsAll(columns) || new HashSet<>(columns).size() != columns.size()) throw invalid();
        var statement = new StringBuilder("SELECT ");
        statement.append(count ? "COUNT(*) AS total" : columns.stream().map(AgentViewQuery::projection).collect(Collectors.joining(", ")));
        statement.append(" FROM ").append(quote(policy.schema())).append('.').append(quote(view.name()));
        List<Object> values = new ArrayList<>();
        if (in.take("WHERE")) {
            do {
                String column = in.identifier();
                String operator = in.next();
                if (!view.filters().contains(column) || !OPERATORS.contains(operator) || values.size() >= 16) throw invalid();
                statement.append(values.isEmpty() ? " WHERE " : " AND ").append(quote(column))
                        .append(' ').append(operator).append(" ?");
                String literal = in.next();
                if (literal.startsWith("'")) values.add(literal.substring(1, literal.length() - 1));
                else if (literal.matches("-?[0-9]+(?:\\.[0-9]+)?")) values.add(new BigDecimal(literal));
                else throw invalid();
            } while (in.take("AND"));
        }
        if (in.take("ORDER")) {
            in.expect("BY");
            String column = in.identifier();
            if (count || !view.orderBy().contains(column)) throw invalid();
            statement.append(" ORDER BY ").append(quote(column));
            if (in.take("ASC")) statement.append(" ASC");
            else if (in.take("DESC")) statement.append(" DESC");
        }
        if (in.take("LIMIT")) {
            String limit = in.next();
            if (!limit.matches("[0-9]{1,9}")) throw invalid();
            maxRows = Math.min(Integer.parseInt(limit), maxRows);
        }
        in.take(";");
        if (in.current != null) throw invalid();
        statement.append(" LIMIT ").append(maxRows);
        return new AgentViewQuery(statement.toString(), List.copyOf(values), view.name());
    }

    /** 即使视图中的展示字段误填了明文，送到 JDBC 的也是 NULL。只在清单校验后生成投影。 */
    private static String projection(String column) {
        String identifier = quote(column);
        String format = AgentSensitiveFields.projectionPattern(column);
        if (format == null) return identifier;
        return "CASE WHEN " + identifier + " REGEXP '" + format + "' THEN " + identifier + " END AS " + identifier;
    }

    private static String quote(String identifier) {
        return "`" + identifier + "`";
    }

    private static IllegalArgumentException invalid() {
        return new IllegalArgumentException("仅支持授权视图的显式列或 COUNT(*)、批准的筛选和排序及 LIMIT");
    }

    private static final class Tokens {
        private final Matcher matcher;
        private String current;

        Tokens(String sql) {
            matcher = TOKEN.matcher(sql);
            advance();
        }

        private void advance() {
            current = null;
            while (matcher.regionStart() < matcher.regionEnd()) {
                if (!matcher.lookingAt()) throw invalid();
                String token = matcher.group();
                matcher.region(matcher.end(), matcher.regionEnd());
                if (!token.isBlank()) {
                    current = token;
                    return;
                }
            }
        }

        String next() {
            if (current == null) throw invalid();
            String token = current;
            advance();
            return token;
        }

        boolean take(String keyword) {
            if (!keyword.equalsIgnoreCase(current)) return false;
            advance();
            return true;
        }

        void expect(String keyword) {
            if (!take(keyword)) throw invalid();
        }

        String identifier() {
            String token = next();
            if (token.startsWith("`")) token = token.substring(1, token.length() - 1);
            if (!AgentViewPolicy.identifier(token)) throw invalid();
            return token;
        }
    }
}
