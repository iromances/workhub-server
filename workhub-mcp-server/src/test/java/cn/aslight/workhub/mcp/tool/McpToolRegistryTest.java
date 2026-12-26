package cn.aslight.workhub.mcp.tool;

import cn.aslight.workhub.mcp.config.McpResourceCatalog;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class McpToolRegistryTest {

    @Test
    void exposesBoundedFileToolsWithoutArbitraryCommandParameters() {
        McpToolRegistry registry = McpToolRegistry.firstVersion(
                new McpResourceCatalog(List.of(), List.of(), List.of(), List.of(), Map.of(), Map.of()), new ObjectMapper());
        for (String name : List.of("list_server_directory", "read_server_file")) {
            JsonNode tool = java.util.stream.StreamSupport.stream(registry.listTools().spliterator(), false)
                    .filter(node -> name.equals(node.path("name").asText())).findFirst().orElseThrow();
            assertEquals(3, tool.path("inputSchema").path("required").size());
            assertEquals("path", tool.path("inputSchema").path("required").get(2).asText());
            org.junit.jupiter.api.Assertions.assertFalse(tool.path("inputSchema").path("properties").has("command"));
        }
    }

    @Test
    void knowledgeContextKeepsVaultReadOnlyAndResolvesArchivePathsUnderRepository() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        McpToolRegistry registry = McpToolRegistry.firstVersion(
                new McpResourceCatalog(List.of(), List.of(), List.of(), List.of(),
                        Map.of("projectVaultPath", "/knowledge", "projectDocumentPath", "/workspace/workhub-server/docs"), Map.of()),
                mapper);
        JsonNode context = mapper.valueToTree(registry.call("get_knowledge_context", mapper.readTree("{\"businessLine\":\"BL000001\"}")));
        assertEquals("/knowledge", context.path("projectVaultPath").asText());
        org.junit.jupiter.api.Assertions.assertFalse(context.has("businessLineRawRoot"));
        assertEquals(cn.aslight.workhub.mcp.runtime.WorkhubPaths.repositories().resolve("engineering/agents-playbook/docs/业务线/BL000001").toString(), context.path("businessLineWikiRoot").asText());
    }

    @Test
    void businessLineContextUsesPathsPublishedByTheServer() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        var knowledge = Map.<String, Object>of("repositoriesRoot", "/server/repos", "workhubDocsRoot", "/server/docs",
                "projectDocumentPath", "/server/docs", "workhubDocumentSource", "database");
        var catalog = mapper.convertValue(Map.of("businessLines", List.of(Map.of("code", "BL000000", "name", "工作台",
                "gitlabGroupName", "team/sub")), "environments", List.of(), "serverTargets", List.of(), "databaseTargets", List.of(),
                "knowledge", knowledge, "gitlab", Map.of()), McpResourceCatalog.class);
        var registry = McpToolRegistry.firstVersion(catalog, mapper);
        JsonNode result = mapper.valueToTree(registry.call("get_business_line_context", mapper.readTree("{\"businessLine\":\"BL000000\"}")));
        assertEquals(java.nio.file.Path.of("/server/repos/team/sub").toString(), result.path("gitlab").path("codeWorkspaceRoot").asText());
        assertEquals(java.nio.file.Path.of("/server/docs/BL000000-工作台").toString(),
                result.path("knowledge").path("businessLineWikiRoot").asText());
    }

    @Test
    void firstVersion_shouldExposeControlledLogSearchTool() {
        McpToolRegistry registry = McpToolRegistry.firstVersion(
                new McpResourceCatalog(List.of(), List.of(), List.of(), List.of(), Map.of(), Map.of()),
                new ObjectMapper()
        );

        JsonNode tool = java.util.stream.StreamSupport.stream(registry.listTools().spliterator(), false)
                .filter(node -> "search_service_logs".equals(node.path("name").asText()))
                .findFirst()
                .orElse(null);

        assertNotNull(tool);
        JsonNode required = tool.path("inputSchema").path("required");
        assertEquals(4, required.size());
        assertEquals("targetKey", required.get(0).asText());
        assertEquals("profileKey", required.get(1).asText());
        assertEquals("logPath", required.get(2).asText());
        assertEquals("keyword", required.get(3).asText());
        assertEquals("integer", tool.path("inputSchema").path("properties").path("maxMatches").path("type").asText());
        assertEquals(1, tool.path("inputSchema").path("properties").path("maxMatches").path("minimum").asInt());
    }

    @Test
    void fileTools_shouldBeReadOnlyWithTypedLimits() {
        McpToolRegistry registry = McpToolRegistry.firstVersion(
                new McpResourceCatalog(List.of(), List.of(), List.of(), List.of(), Map.of(), Map.of()),
                new ObjectMapper()
        );

        for (String name : List.of("list_server_directory", "read_server_file", "search_service_logs", "run_readonly_query")) {
            JsonNode tool = java.util.stream.StreamSupport.stream(registry.listTools().spliterator(), false)
                    .filter(node -> name.equals(node.path("name").asText())).findFirst().orElseThrow();
            assertEquals(true, tool.path("annotations").path("readOnlyHint").asBoolean(), name);
            assertEquals(false, tool.path("annotations").path("destructiveHint").asBoolean(), name);
            assertEquals(true, tool.path("annotations").path("idempotentHint").asBoolean(), name);
            assertEquals(true, tool.path("annotations").path("openWorldHint").asBoolean(), name);
        }
        JsonNode list = java.util.stream.StreamSupport.stream(registry.listTools().spliterator(), false)
                .filter(node -> "list_server_directory".equals(node.path("name").asText())).findFirst().orElseThrow();
        assertEquals(3, list.at("/inputSchema/properties/maxDepth/maximum").asInt());
        assertEquals(1000, list.at("/inputSchema/properties/maxEntries/maximum").asInt());
        JsonNode read = java.util.stream.StreamSupport.stream(registry.listTools().spliterator(), false)
                .filter(node -> "read_server_file".equals(node.path("name").asText())).findFirst().orElseThrow();
        assertEquals(2000, read.at("/inputSchema/properties/lines/maximum").asInt());
        assertEquals(262144, read.at("/inputSchema/properties/maxBytes/maximum").asInt());
        assertTrue(registry.contains("read_server_file"));
        assertFalse(registry.contains("no_such_tool"));
    }

    /** 名称（编码）（REQ-a4dda753）：旧协议的目标清单同样带 businessLineLabel(s)，与现用协议一致。 */
    @Test
    void listTargetsNamesEachBusinessLineAsNameAndCode() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        var catalog = mapper.convertValue(Map.of(
                "businessLines", List.of(Map.of("code", "BL000001", "name", "保费分期", "gitlabGroupName", "scf")),
                "environments", List.of(),
                "databaseTargets", List.of(Map.of("key", "db-prod", "businessLineCode", "BL000001",
                        "businessLineCodes", List.of("BL000001", "BL000002"), "environmentCode", "PROD", "name", "生产库",
                        "host", "127.0.0.1", "port", 3306, "username", "reader", "password", "secret",
                        "profiles", List.of(Map.of("key", "readonly")))),
                "serverTargets", List.of(),
                "knowledge", Map.of(), "gitlab", Map.of()), McpResourceCatalog.class);
        McpToolRegistry registry = McpToolRegistry.firstVersion(catalog, mapper);

        JsonNode result = mapper.valueToTree(registry.call("list_mcp_targets", mapper.readTree("{}")));

        assertEquals("BL000001", result.at("/databaseTargets/0/businessLineCode").asText(), "编码照旧");
        assertEquals("保费分期（BL000001）", result.at("/databaseTargets/0/businessLineLabel").asText());
        assertEquals("保费分期（BL000001）", result.at("/databaseTargets/0/businessLineLabels/0").asText());
        assertEquals("BL000002", result.at("/databaseTargets/0/businessLineLabels/1").asText(), "目录里没有名称的只写编码");
    }

    /**
     * 2026-12-25 的故障：report_test_case_results 的入参把 minItems 写成了数组 [1]，上游模型拒收整条请求（AIServer 返回 1210），
     * 带平台工具的轮次全部失败，而平台这边没有任何报错。关键字类型写错时注册就要失败。
     */
    @Test
    void register_rejectsSchemaWhoseKeywordHasTheWrongType() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        McpToolRegistry registry = McpToolRegistry.firstVersion(
                new McpResourceCatalog(List.of(), List.of(), List.of(), List.of(), Map.of(), Map.of()), mapper);
        var broken = mapper.readTree("""
                {"type":"object","properties":{"results":{"type":"array","minItems":[1],"items":{"type":"object",
                 "properties":{"caseId":{"type":"integer"},"result":{"type":"string","enum":["PASS","FAIL"]}},
                 "required":["caseId","result"]}}},"required":["results"]}
                """);

        IllegalArgumentException rejected = org.junit.jupiter.api.Assertions.assertThrows(IllegalArgumentException.class,
                () -> registry.register("report_test_case_results", "回写测试结果", broken, ToolAnnotations.readOnly(true), args -> null));

        assertTrue(rejected.getMessage().contains("report_test_case_results"), rejected.getMessage());
        assertTrue(rejected.getMessage().contains("/properties/results/minItems 应为数字，实际是数组"), rejected.getMessage());
        assertFalse(registry.contains("report_test_case_results"));

        for (Map.Entry<String, String> wrong : Map.of(
                "{\"type\":1}", "/type 应为类型名或类型名数组，实际是数字",
                "{\"required\":\"caseId\"}", "/required 应为字段名数组",
                "{\"enum\":\"PASS\"}", "/enum 应为非空数组",
                "{\"properties\":{\"a\":[\"string\"]}}", "/properties/a 必须是对象",
                "{\"items\":{\"type\":\"object\",\"maxLength\":\"5\"}}", "/items/maxLength 应为数字，实际是字符串").entrySet()) {
            JsonNode schema = mapper.readTree(wrong.getKey());
            String problem = McpToolSchemas.problem(schema, "");
            assertNotNull(problem, wrong.getKey());
            assertEquals(wrong.getValue(), problem, wrong.getKey());
        }
    }

    /** 注册表自己拼出来的入参（含数值、枚举、oneOf）都要能通过同一项检查。 */
    @Test
    void everyRegisteredSchema_passesTheStructuralCheck() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        McpToolRegistry registry = McpToolRegistry.firstVersion(
                new McpResourceCatalog(List.of(), List.of(), List.of(), List.of(), Map.of(), Map.of()), mapper);
        registry.register("typed", "带数值、枚举与 oneOf 的入参",
                registry.typedSchema().requiredInteger("configId", 1, Integer.MAX_VALUE).optionalText("checkDate")
                        .requiredEnum("result", "PASS", "FAIL").build(),
                ToolAnnotations.readOnly(true), args -> null);
        registry.register("nested", "嵌套数组的入参", mapper.readTree("""
                {"type":"object","properties":{"results":{"type":"array","minItems":1,"items":{"type":"object",
                 "properties":{"caseId":{"type":"integer"}}}}}}
                """), ToolAnnotations.readOnly(false), args -> null);

        List<String> checked = new java.util.ArrayList<>();
        for (JsonNode tool : registry.listTools()) {
            org.junit.jupiter.api.Assertions.assertNull(McpToolSchemas.problem(tool.get("inputSchema"), ""), tool.get("name").asText());
            checked.add(tool.get("name").asText());
        }
        assertTrue(checked.containsAll(List.of("typed", "nested", "run_readonly_query")), checked.toString());
    }
}
