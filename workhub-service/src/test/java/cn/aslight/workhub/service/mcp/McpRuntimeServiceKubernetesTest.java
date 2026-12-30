package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.mcp.kubernetes.KubernetesConnection;
import cn.aslight.workhub.mcp.kubernetes.KubernetesDiagnosticService;
import cn.aslight.workhub.model.mcp.McpCapabilityGroup;
import cn.aslight.workhub.model.mcp.McpCatalogResponse;
import cn.aslight.workhub.service.intake.GitlabRepositoryService;
import cn.aslight.workhub.service.intake.IntakeService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * REQ-78c9b901：K8s 只读工具在运行时的注册、发现与参数收敛。诊断服务用替身，只核对运行时交给它什么。
 */
class McpRuntimeServiceKubernetesTest {
    private static final String STATUS = McpCapabilityCatalog.K8S_WORKLOAD_STATUS_TOOL;
    private static final String EVENTS = McpCapabilityCatalog.K8S_EVENTS_TOOL;
    private static final String LOGS = McpCapabilityCatalog.K8S_POD_LOGS_TOOL;
    private static final String TROUBLESHOOTING = McpCapabilityCatalog.TROUBLESHOOTING_CONTEXT_TOOL;
    private static final String TARGET = "bl000005-test-k8s-test-ol";
    private static final KubernetesDiagnosticService.Limits LIMITS =
            new KubernetesDiagnosticService.Limits(200, 10, 65536, 50);

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final McpK8sService kubernetes = mock(McpK8sService.class);
    private final KubernetesDiagnosticService diagnostics = mock(KubernetesDiagnosticService.class);
    /** 运行时调用连接时才拿到的解密结果；断言它不会出现在任何工具输出里。 */
    private final KubernetesConnection connection = new KubernetesConnection(
            "https://rancher.example.com/k8s/clusters/c-1", "pem", "decrypted-read-only-token");

    @Test
    void kubernetesToolsAreListedOnlyWhenTheTargetServiceIsWired() throws Exception {
        List<String> names = toolNames(runtime(catalogWithTargets(), true));
        assertEquals(List.of(STATUS, EVENTS, LOGS), names.stream().filter(this::isKubernetesTool).toList());
        var metadata = new McpCapabilityCatalog();
        for (String tool : List.of(STATUS, EVENTS, LOGS)) {
            JsonNode toolNode = toolNode(runtime(catalogWithTargets(), true), tool);
            assertEquals("true", toolNode.at("/annotations/readOnlyHint").asText());
            assertEquals("false", toolNode.at("/annotations/destructiveHint").asText());
            assertEquals(McpCapabilityGroup.K8S_READ, metadata.resolveOrDefault(tool).capabilityGroup());
        }
        assertTrue(toolNode(runtime(catalogWithTargets(), true), LOGS).at("/inputSchema/required").toString()
                .contains("\"podRef\""));

        assertTrue(toolNames(runtime(catalogWithTargets(), false)).stream().noneMatch(this::isKubernetesTool));
    }

    @Test
    void kubernetesTargetsAppearInDiscoveryOnlyWhereTheyBelong() throws Exception {
        McpRuntimeService runtime = runtime(catalogWithTargets(), false);

        JsonNode targets = resultOf(callTool(runtime, "list_mcp_targets", "{}"));
        assertEquals(1, targets.at("/kubernetesTargets").size());
        JsonNode target = targets.at("/kubernetesTargets/0");
        assertEquals(TARGET, target.path("key").asText());
        assertEquals("测试集群", target.path("clusterName").asText());
        assertEquals("test-ol", target.path("namespace").asText());
        assertEquals(List.of("ol-gateway", "ol-order-api"), objectMapper.convertValue(target.path("workloads"), List.class));
        assertEquals(List.of("diagnostic"), objectMapper.convertValue(target.path("profiles"), List.class));
        String text = targets.toString();
        assertFalse(text.contains("caCertPem"), "目录不暴露 CA 与入口地址");
        assertFalse(text.contains("apiBaseUrl"));
        assertFalse(text.contains("decrypted-read-only-token"));

        assertEquals(TARGET, resultOf(callTool(runtime, "get_business_line_context", "{\"businessLine\":\"智能柜\"}"))
                .at("/kubernetesTargets/0/key").asText());
        assertFalse(resultOf(callTool(runtime, "get_business_line_context", "{\"businessLine\":\"物流平台\"}"))
                .has("kubernetesTargets"));
    }

    @Test
    void withoutRegisteredTargetsDiscoveryOutputIsUnchanged() throws Exception {
        McpRuntimeService runtime = runtime(catalog(List.of()), false);

        JsonNode targets = resultOf(callTool(runtime, "list_mcp_targets", "{}"));
        assertFalse(targets.has("kubernetesTargets"));
        assertEquals(List.of("businessLines", "environments", "databaseTargets", "serverTargets", "knowledge", "gitlab"),
                fieldNames(targets));
    }

    @Test
    void podLogsResolveTheTargetDecryptTheTokenAndHandTheProfileToTheDiagnosticService() throws Exception {
        McpRuntimeService runtime = runtime(catalogWithTargets(), true);
        when(diagnostics.podLogs(any(), eq("test-ol"), eq("ol-gateway"), eq("ol-gateway-7d9f-abcde"), isNull(),
                eq(false), eq(50), eq(900), eq(LIMITS))).thenReturn(Map.of("content", "masked", "container", "ol-gateway"));

        JsonNode result = resultOf(callTool(runtime, LOGS, """
                {"targetKey":"%s","workload":"ol-gateway","podRef":"ol-gateway-7d9f-abcde","lines":50}
                """.formatted(TARGET)));

        assertEquals("masked", result.path("content").asText());
        verify(kubernetes).connection(7L);
        assertFalse(result.toString().contains("decrypted-read-only-token"));
    }

    @Test
    void statusAndEventsUseTheSameTargetRulesAndOnlyLowerTheProfileLimits() throws Exception {
        McpRuntimeService runtime = runtime(catalogWithTargets(), true);
        when(diagnostics.workloadStatus(any(), eq("test-ol"), eq("ol-order-api"), eq(LIMITS))).thenReturn(Map.of("podCount", 0));
        when(diagnostics.events(any(), eq("test-ol"), eq("ol-order-api"), eq("ol-order-api-abcde"),
                eq(new KubernetesDiagnosticService.Limits(200, 10, 65536, 20)))).thenReturn(Map.of("events", List.of()));

        resultOf(callTool(runtime, STATUS, "{\"targetKey\":\"" + TARGET + "\",\"workload\":\"ol-order-api\"}"));
        resultOf(callTool(runtime, EVENTS, "{\"targetKey\":\"" + TARGET + "\",\"workload\":\"ol-order-api\","
                + "\"podRef\":\"ol-order-api-abcde\",\"maxEvents\":20}"));
        assertEquals("MCP 参数超出范围：maxEvents，允许范围 1-100",
                errorTextOf(callTool(runtime, EVENTS, "{\"targetKey\":\"" + TARGET + "\",\"workload\":\"ol-order-api\",\"maxEvents\":500}")));
        assertEquals("MCP 参数超出范围：lines，允许范围 1-1000",
                errorTextOf(callTool(runtime, LOGS, "{\"targetKey\":\"" + TARGET + "\",\"workload\":\"ol-gateway\","
                        + "\"podRef\":\"ol-gateway-7d9f-abcde\",\"lines\":5000}")));
    }

    @Test
    void kubernetesToolsRefuseUnregisteredWorkloadsAndUnknownTargetsBeforeTouchingTheCluster() throws Exception {
        McpRuntimeService runtime = runtime(catalogWithTargets(), true);

        assertEquals("工作负载未登记在该 K8s 目标里：ol-risk，可读取：ol-gateway、ol-order-api",
                errorTextOf(callTool(runtime, LOGS, "{\"targetKey\":\"" + TARGET + "\",\"workload\":\"ol-risk\"}")));
        assertEquals("K8s 目标不存在：nope", errorTextOf(callTool(runtime, STATUS,
                "{\"targetKey\":\"nope\",\"workload\":\"ol-gateway\"}")));
        assertEquals("MCP 参数缺少字段：workload",
                errorTextOf(callTool(runtime, EVENTS, "{\"targetKey\":\"" + TARGET + "\"}")));

        verify(kubernetes, never()).connection(anyLong());
        verifyNoInteractions(diagnostics);
    }

    @Test
    void troubleshootingContextSaysElkIsNotNeededWhenTheEnvironmentHasKubernetesTargetsAndNoElkScope() throws Exception {
        TroubleshootingContextService service = mock(TroubleshootingContextService.class);
        when(service.repositories(any(), eq("BL000005"), any(), isNull())).thenReturn(Map.of("available", true, "items", List.of()));
        String note = "当前业务线环境没有启用的 ELK 日志范围，search_business_logs 会拒绝查询。";
        when(service.logScopes("BL000005", "TEST")).thenReturn(new TroubleshootingContextService.LogScopes(List.of(), note));
        when(service.logScopes("BL000005", "SIT")).thenReturn(new TroubleshootingContextService.LogScopes(List.of(), note));
        McpRuntimeService runtime = runtime(catalogWithTargets(), false);
        runtime.setTroubleshootingContextService(service);

        // 有 K8s 目标：按设计不走 ELK，把数据库和 Pod 日志两条路直接写出来
        JsonNode test = resultOf(callTool(runtime, TROUBLESHOOTING, "{\"businessLine\":\"BL000005\",\"environmentCode\":\"test\"}"));
        assertEquals(TARGET, test.at("/kubernetesTargets/0/key").asText());
        assertEquals("该环境有 K8s 目标、没有登记 ELK 日志范围，排查不依赖 ELK：数据库用 run_readonly_query，目标见 databaseTargets；"
                        + "K8s 上的应用用 read_k8s_pod_logs 读 Pod 日志、list_k8s_events 看事件，目标见 kubernetesTargets；"
                        + "只能读 Pod 里还留着的日志，没有历史日志检索。"
                        + "search_business_logs 会拒绝查询，不必尝试，也不用补登记 ELK 范围。",
                test.path("logScopeNote").asText());

        // 这个环境里没有 K8s 目标：不带目标段，提示照旧
        JsonNode sit = resultOf(callTool(runtime, TROUBLESHOOTING, "{\"businessLine\":\"BL000005\",\"environmentCode\":\"sit\"}"));
        assertFalse(sit.has("kubernetesTargets"));
        assertEquals(note, sit.path("logScopeNote").asText());
    }

    @Test
    void troubleshootingContextKeepsTheElkScopeNotesAndStillPointsToPodLogs() throws Exception {
        TroubleshootingContextService service = mock(TroubleshootingContextService.class);
        when(service.repositories(any(), eq("BL000005"), any(), isNull())).thenReturn(Map.of("available", true, "items", List.of()));
        String two = "当前业务线环境启用了 2 个 ELK 日志范围，search_business_logs 会拒绝查询；请先只保留一个启用的范围。";
        when(service.logScopes("BL000005", "TEST"))
                .thenReturn(new TroubleshootingContextService.LogScopes(List.<Map<String, Object>>of(Map.of("id", 1L), Map.of("id", 2L)), two))
                .thenReturn(new TroubleshootingContextService.LogScopes(List.<Map<String, Object>>of(Map.of("id", 1L)), null));
        McpRuntimeService runtime = runtime(catalogWithTargets(), false);
        runtime.setTroubleshootingContextService(service);

        // 多个 ELK 范围：原说明保留，再补 K8s 的去向
        JsonNode twoScopes = resultOf(callTool(runtime, TROUBLESHOOTING, "{\"businessLine\":\"BL000005\",\"environmentCode\":\"test\"}"));
        assertEquals(2, twoScopes.path("logScopes").size());
        assertEquals(two + "K8s 上的应用用 read_k8s_pod_logs 读 Pod 日志、list_k8s_events 看事件，目标见 kubernetesTargets；"
                + "只能读 Pod 里还留着的日志，没有历史日志检索。", twoScopes.path("logScopeNote").asText());

        // 恰好一个 ELK 范围：原来不带提示；有 K8s 目标时仍要说明 K8s 应用的日志不在 ELK 里
        JsonNode oneScope = resultOf(callTool(runtime, TROUBLESHOOTING, "{\"businessLine\":\"BL000005\",\"environmentCode\":\"test\"}"));
        assertEquals(1, oneScope.path("logScopes").size());
        assertEquals("K8s 上的应用用 read_k8s_pod_logs 读 Pod 日志、list_k8s_events 看事件，目标见 kubernetesTargets；"
                + "只能读 Pod 里还留着的日志，没有历史日志检索。", oneScope.path("logScopeNote").asText());
    }

    // ================= helpers =================

    private boolean isKubernetesTool(String name) {
        return STATUS.equals(name) || EVENTS.equals(name) || LOGS.equals(name);
    }

    private McpRuntimeService runtime(McpCatalogResponse catalog, boolean wired) {
        McpRuntimeService runtime = new McpRuntimeService(resourceService(catalog), mock(IntakeService.class),
                new GitlabRepositoryService(null, null, null));
        if (wired) {
            when(kubernetes.diagnostics()).thenReturn(diagnostics);
            when(kubernetes.connection(7L)).thenReturn(connection);
            runtime.setKubernetesService(kubernetes);
        }
        return runtime;
    }

    private McpCatalogResponse catalogWithTargets() {
        return catalog(List.of(kubernetesTarget(TARGET, 7L, "BL000005", "TEST", List.of("ol-gateway", "ol-order-api"))));
    }

    private McpCatalogResponse catalog(List<Map<String, Object>> kubernetesTargets) {
        return new McpCatalogResponse(
                List.of(Map.of("code", "BL000005", "name", "智能柜"), Map.of("code", "BL000006", "name", "物流平台")),
                List.of(Map.of("code", "TEST", "name", "TEST", "production", false, "enabled", true),
                        Map.of("code", "SIT", "name", "SIT", "production", false, "enabled", true)),
                List.of(), List.of(), Map.of(), Map.of(), kubernetesTargets);
    }

    private static Map<String, Object> kubernetesTarget(String key, Long clusterId, String line, String environment,
                                                        List<String> workloads) {
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("key", key);
        target.put("clusterId", clusterId);
        target.put("clusterName", "测试集群");
        target.put("businessLineCodes", List.of(line));
        target.put("environmentCode", environment);
        target.put("name", "设备测试目标");
        target.put("namespace", "test-ol");
        target.put("apiBaseUrl", "https://rancher.example.com/k8s/clusters/c-1");
        target.put("caCertPem", "-----BEGIN CERTIFICATE-----");
        target.put("workloads", workloads);
        target.put("profiles", List.of(Map.of("key", "diagnostic", "maxLines", 200, "timeoutSeconds", 10,
                "maxBytes", 65536, "maxEvents", 50)));
        return target;
    }

    private List<String> toolNames(McpRuntimeService runtime) throws Exception {
        List<String> names = new ArrayList<>();
        runtime.handle(objectMapper.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"))
                .at("/result/tools").forEach(tool -> names.add(tool.path("name").asText()));
        return names;
    }

    private JsonNode toolNode(McpRuntimeService runtime, String tool) throws Exception {
        for (JsonNode node : runtime.handle(objectMapper.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"))
                .at("/result/tools")) {
            if (tool.equals(node.path("name").asText())) {
                return node;
            }
        }
        throw new AssertionError("tools/list 里没有 " + tool);
    }

    private JsonNode callTool(McpRuntimeService runtime, String tool, String arguments) throws Exception {
        return runtime.handle(objectMapper.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"" + tool + "\",\"arguments\":" + arguments + "}}"));
    }

    private JsonNode resultOf(JsonNode response) throws Exception {
        assertFalse(response.at("/result/isError").asBoolean(), response.at("/result/content/0/text").asText());
        return objectMapper.readTree(response.at("/result/content/0/text").asText());
    }

    private String errorTextOf(JsonNode response) {
        assertTrue(response.at("/result/isError").asBoolean(), response.at("/result/content/0/text").asText());
        return response.at("/result/content/0/text").asText();
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private static McpResourceService resourceService(McpCatalogResponse catalog) {
        return new FakeMcpResourceService(catalog);
    }

    private static final class FakeMcpResourceService extends McpResourceService {
        private final McpCatalogResponse catalog;

        FakeMcpResourceService(McpCatalogResponse catalog) {
            super(null, null, null, null, null, null);
            this.catalog = catalog;
        }

        @Override
        public McpCatalogResponse catalog() {
            return catalog;
        }
    }
}
