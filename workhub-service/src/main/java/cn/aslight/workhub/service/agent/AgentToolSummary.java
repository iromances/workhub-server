package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.ops.BusinessLogClusterResponse;
import cn.aslight.workhub.model.ops.BusinessLogSearchResponse;
import cn.aslight.workhub.service.mcp.McpCapabilityCatalog;
import tools.jackson.databind.JsonNode;

import java.util.Collection;
import java.util.Map;
import java.util.Set;

/** 用固定模板投影业务回执，不序列化查询行、日志样本、命令或异常文本。 */
record AgentToolSummary(String status, String text, String error, boolean truncated) {
    static String label(String name, String fallback) {
        return switch (name) {
            case "get_troubleshooting_context" -> "核对排查范围";
            case "search_business_logs" -> "检索业务日志";
            case "describe_business_schema" -> "核对数据结构";
            case "run_readonly_query" -> "查询业务数据";
            case "search_repository_text" -> "检索代码";
            default -> fallback;
        };
    }

    /** 员工查询网关返回已脱敏的 JSON 文本。只提取返回行数和截断状态。 */
    static AgentToolSummary maskedQuery(JsonNode body) {
        var result = body.path("result");
        var rows = result.path("rows");
        if (!body.path("dataMasked").asBoolean(false) || !result.path("dataMasked").asBoolean(false) || !rows.isArray()) {
            return new AgentToolSummary("UNKNOWN", "查询结果未确认", "UNAVAILABLE", false);
        }
        return ok("返回 " + rows.size() + " 行",
                result.path("truncatedByRows").asBoolean(false) || result.path("truncatedByBytes").asBoolean(false));
    }

    static AgentToolSummary result(String name, Object outcome) {
        if (outcome instanceof BusinessLogSearchResponse logs && "search_business_logs".equals(name)) {
            return ok("返回 " + logs.count() + " 条记录", logs.truncated());
        }
        if (outcome instanceof BusinessLogClusterResponse logs && "search_business_logs".equals(name)) {
            String prefix = "EXACT".equals(logs.countKind()) ? "全量" : "样本内";
            return ok(prefix + " " + logs.clusterCount() + " 类", logs.truncated() || !"EXACT".equals(logs.countKind()));
        }
        if (outcome instanceof Map<?, ?> map) {
            // 只读查询的外层包含 SQL 和目标信息，行数与截断标记在 result 里。
            Map<?, ?> result = "run_readonly_query".equals(name) && map.get("result") instanceof Map<?, ?> rows ? rows : map;
            boolean truncated = flag(map, "truncated") || flag(result, "truncatedByRows") || flag(result, "truncatedByBytes");
            if ("DENIED".equals(map.get("status"))) return new AgentToolSummary("DENIED", "无权执行", "DENIED", false);
            if (Boolean.FALSE.equals(map.get("success")) || Boolean.FALSE.equals(map.get("succeeded"))
                    || flag(map, "isError") || map.get("error") != null
                    || map.get("status") instanceof String state
                    && Set.of("FAILED", "MISMATCH", "BRANCH_NOT_FOUND", "UNAVAILABLE", "ERROR").contains(state)) {
                return new AgentToolSummary("FAILED", "业务处理未通过", "BUSINESS_FAILED", truncated);
            }
            if (McpCapabilityCatalog.TROUBLESHOOTING_CONTEXT_TOOL.equals(name)
                    && map.get("repositories") instanceof Map<?, ?> repos) {
                boolean partial = !flag(repos, "available") || repos.get("items") instanceof Collection<?> items
                        && items.stream().anyMatch(item -> item instanceof Map<?, ?> data && data.get("error") != null);
                if (partial) return ok("部分仓库未核实", true);
                return map.get("logScopeNote") != null ? ok("日志范围受限", true) : ok("已取得排查范围", false);
            }
            if ("run_readonly_query".equals(name) && result.get("rows") instanceof Collection<?> rows) {
                return ok("返回 " + rows.size() + " 行", truncated);
            }
            if ("search_repository_text".equals(name) && map.get("matches") instanceof Collection<?> matches) {
                return ok("找到 " + matches.size() + " 处匹配", truncated);
            }
            if ("describe_business_schema".equals(name) && map.get("tables") instanceof Collection<?> tables) {
                boolean detailed = !tables.isEmpty() && tables.stream().allMatch(t -> t instanceof Map<?, ?> row && row.containsKey("columns"));
                return ok("返回 " + tables.size() + (detailed ? " 张表的结构" : " 张表的概况"), truncated);
            }
            return ok("已返回", truncated);
        }
        return ok("已返回", false);
    }

    private static boolean flag(Map<?, ?> value, String key) {
        return Boolean.TRUE.equals(value.get(key));
    }

    private static AgentToolSummary ok(String text, boolean truncated) {
        return new AgentToolSummary("SUCCEEDED", text, null, truncated);
    }
}
