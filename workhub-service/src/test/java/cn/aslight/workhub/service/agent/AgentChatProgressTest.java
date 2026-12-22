package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.ops.BusinessLogClusterResponse;
import cn.aslight.workhub.model.ops.BusinessLogSearchResponse;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class AgentChatProgressTest {
    @Test
    void onlyApprovedResultFieldsAreRendered() {
        var rows = List.of(Map.of("customer", "private"));
        var result = AgentToolSummary.result("run_readonly_query", Map.of("sql", "private", "result",
                Map.of("rows", rows, "truncatedByRows", false, "truncatedByBytes", true)));
        assertEquals("返回 1 行", result.text());
        assertTrue(result.truncated());
        assertFalse(result.toString().contains("private"));
        assertEquals("返回 0 行", AgentToolSummary.result("run_readonly_query",
                Map.of("result", Map.of("rows", List.of()))).text());
        assertEquals("返回 1 张表的结构", AgentToolSummary.result("describe_business_schema",
                Map.of("tables", List.of(Map.of("columns", rows)))).text());
        assertEquals("返回 1 张表的概况", AgentToolSummary.result("describe_business_schema", Map.of("tables", rows)).text());
        assertEquals("找到 0 处匹配", AgentToolSummary.result("search_repository_text", Map.of("matches", List.of())).text());
        var partial = AgentToolSummary.result("get_troubleshooting_context",
                Map.of("repositories", Map.of("available", true, "items", List.of(Map.of("error", "private")))));
        assertEquals("部分仓库未核实", partial.text());
        assertTrue(partial.truncated());
        assertEquals("DENIED", AgentToolSummary.result("unknown", Map.of("status", "DENIED")).status());
        assertEquals("FAILED", AgentToolSummary.result("unknown", Map.of("success", false)).status());
        assertEquals("已返回", AgentToolSummary.result("unknown", Map.of("rows", rows)).text());
    }

    @Test
    void distinguishesSampledClustersAndReturnedRowsFromTotalHits() {
        var rows = new BusinessLogSearchResponse("line", "test", List.of("private"), List.of(), List.of(),
                null, null, 10, 3, true, true, List.of());
        assertEquals("返回 3 条记录", AgentToolSummary.result("search_business_logs", rows).text());
        var sample = new BusinessLogClusterResponse("line", "test", List.of(), List.of(),
                null, null, true, "clustered", 1000L, "SAMPLE", 20, 0.02, List.of(), List.of(), 2, false, "private");
        var result = AgentToolSummary.result("search_business_logs", sample);
        assertEquals("样本内 2 类", result.text());
        assertTrue(result.truncated());
        assertFalse(result.toString().contains("private"));
    }
}
