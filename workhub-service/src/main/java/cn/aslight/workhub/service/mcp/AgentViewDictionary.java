package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.mcp.db.AgentQueryException;
import cn.aslight.workhub.mcp.db.AgentViewPolicy;
import cn.aslight.workhub.mcp.db.DatabaseDiagnosticService.SchemaRequest;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static cn.aslight.workhub.mcp.db.AgentQueryException.Reason.QUERY_NOT_ALLOWED;

/** 受限目录只读已批准的投影。不经普通目标字典及其缓存，不读取基表注释、外键或估算行数。 */
final class AgentViewDictionary {
    private AgentViewDictionary() {}

    static Map<String, Object> describe(AgentViewPolicy policy, SchemaRequest request) {
        var tables = request.tables();
        if (request.schema() != null && !request.schema().equals(policy.schema())
                || tables != null && (tables.size() > 20 || request.keyword() != null
                || request.offset() != null || request.limit() != null)) {
            throw new AgentQueryException(QUERY_NOT_ALLOWED);
        }
        List<AgentViewPolicy.View> matches;
        if (tables != null) {
            matches = new ArrayList<>();
            String prefix = policy.schema() + ".";
            for (String name : tables) {
                try {
                    var view = policy.view(name.startsWith(prefix) ? name.substring(prefix.length()) : name);
                    if (matches.contains(view)) throw new AgentQueryException(QUERY_NOT_ALLOWED);
                    matches.add(view);
                } catch (IllegalArgumentException ex) {
                    throw new AgentQueryException(QUERY_NOT_ALLOWED);
                }
            }
        } else {
            String term = request.keyword() == null ? "" : request.keyword().toLowerCase(Locale.ROOT);
            matches = policy.views().stream().filter(view -> view.name().toLowerCase(Locale.ROOT).contains(term)).toList();
        }
        int offset = request.offset() == null ? 0 : request.offset();
        int limit = request.limit() == null ? 200 : request.limit();
        var items = matches.stream().skip(offset).limit(limit)
                .map(view -> item(policy.schema(), view, tables != null)).toList();
        return Map.of("targetKey", request.target().key(), "profileKey", "readonly", "schema", policy.schema(),
                "fetchedAt", Instant.now().toString(), "cached", false, "truncated", (long) offset + items.size() < matches.size(),
                "total", matches.size(), "tables", items, "policyVersion", policy.version(), "source", "DATABASE_VIEW");
    }

    private static Map<String, Object> item(String schema, AgentViewPolicy.View view, boolean detail) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("schema", schema);
        item.put("name", view.name());
        item.put("type", "VIEW");
        item.put("comment", "受限投影，仅支持显式列或 COUNT(*)");
        item.put("rowEstimate", null);
        item.put("columnCount", view.columns().size());
        if (detail) {
            item.put("columns", view.columns().stream().map(column -> Map.of(
                    "name", column, "filterable", view.filters().contains(column), "sortable", view.orderBy().contains(column))).toList());
            item.put("foreignKeys", List.of());
        }
        return item;
    }
}
