package cn.aslight.workhub.mcp.db;

import cn.aslight.workhub.mcp.security.AgentSensitiveFields;

import java.util.HashSet;
import java.util.List;
import java.util.regex.Pattern;

/** 与账号授权配套的显式清单。新增视图列不会随 SELECT * 或字典缓存自动对员工开放。 */
public record AgentViewPolicy(String schema, String version, List<View> views) {
    private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,63}");

    public AgentViewPolicy {
        views = List.copyOf(views);
        if (!identifier(schema) || version == null || !version.matches("[a-zA-Z0-9_.-]{1,48}")
                || views.isEmpty() || views.size() > 500
                || views.stream().map(View::name).distinct().count() != views.size()) {
            throw new IllegalArgumentException("员工视图清单无效");
        }
    }

    public View view(String name) {
        return views.stream().filter(v -> v.name().equals(name)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("视图未开放"));
    }

    static boolean identifier(String name) {
        return name != null && IDENTIFIER.matcher(name).matches();
    }

    public record View(String name, List<String> columns, List<String> filters, List<String> orderBy) {
        public View {
            columns = List.copyOf(columns);
            filters = filters == null ? List.of() : List.copyOf(filters);
            orderBy = orderBy == null ? List.of() : List.copyOf(orderBy);
            if (!identifier(name) || columns.isEmpty() || columns.size() > 128
                    || new HashSet<>(columns).size() != columns.size()
                    || columns.stream().anyMatch(column -> !identifier(column) || !AgentSensitiveFields.permittedProjection(column))
                    || !columns.containsAll(filters) || !columns.containsAll(orderBy)
                    || filters.stream().anyMatch(column -> AgentSensitiveFields.projectionPattern(column) != null)
                    || orderBy.stream().anyMatch(column -> AgentSensitiveFields.projectionPattern(column) != null)) {
                throw new IllegalArgumentException("员工视图列定义无效");
            }
        }
    }
}
