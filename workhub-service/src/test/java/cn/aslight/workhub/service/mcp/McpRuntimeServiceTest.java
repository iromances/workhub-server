package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.dao.project.BusinessLineAccessConfigMapper;
import cn.aslight.workhub.config.McpProperties;
import cn.aslight.workhub.integration.wecom.WecomRobotMessageSender;
import cn.aslight.workhub.integration.wecom.WecomRobotSendResult;
import cn.aslight.workhub.mcp.audit.McpAuditLogger;
import cn.aslight.workhub.model.attachment.AttachmentEntity;
import cn.aslight.workhub.model.mcp.McpCallerContext;
import cn.aslight.workhub.service.agent.AgentChatProgress;
import cn.aslight.workhub.model.mcp.McpCatalogResponse;
import cn.aslight.workhub.model.mcp.McpGovernanceConfigEntity;
import cn.aslight.workhub.mcp.db.DatabaseDiagnosticService;
import cn.aslight.workhub.model.intake.IntakeDetailResponse;
import cn.aslight.workhub.model.intake.IntakeStructuredData;
import cn.aslight.workhub.model.intake.IntakeSummaryResponse;
import cn.aslight.workhub.model.intake.IntakeStructuredField;
import cn.aslight.workhub.model.intake.WecomApproval;
import cn.aslight.workhub.model.project.BusinessLineAccessConfigEntity;
import cn.aslight.workhub.model.ops.BusinessLogClusterResponse;
import cn.aslight.workhub.model.ops.BusinessLogSearchResponse;
import cn.aslight.workhub.service.attachment.AttachmentService;
import cn.aslight.workhub.service.attachment.AttachmentTextExtractionService;
import cn.aslight.workhub.service.collaboration.CollaborationTools;
import cn.aslight.workhub.service.intake.GitlabRepositoryService;
import cn.aslight.workhub.service.intake.IntakeService;
import cn.aslight.workhub.service.intake.WecomApprovalService;
import cn.aslight.workhub.service.ops.BusinessLogSearchService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class McpRuntimeServiceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void httpRuntimeExposesFileToolsAndUnifiedAiReadRoots() throws Exception {
        Map<String, Object> server = serverTarget("logistics-test", "BL000006", "TEST", "thctay-saps");
        server.put("allowedLogPaths", List.of("/mnt/etc-server"));
        McpResourceService resources = resourceService(new McpCatalogResponse(
                List.of(Map.of("code", "BL000006", "name", "物流平台")), List.of(), List.of(),
                List.of(server), Map.of(), Map.of()));
        McpRuntimeService runtime = new McpRuntimeService(resources, new FakeIntakeService(), new FakeGitlabRepositoryService());
        JsonNode tools = runtime.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":1,"method":"tools/list"}
                """)).at("/result/tools");
        assertTrue(tools.toString().contains("list_server_directory"));
        assertTrue(tools.toString().contains("read_server_file"));
        JsonNode response = runtime.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"get_business_line_test_context","arguments":{"businessLine":"BL000006","environmentCode":"TEST"}}}
                """));
        JsonNode context = objectMapper.readTree(response.at("/result/content/0/text").asText());
        assertEquals("/mnt/etc-server", context.at("/testContext/serverTargets/0/allowedLogPaths/0").asText());
        assertTrue(!context.toString().contains("\"password\""));
    }

    @Test
    void toolsCall_shouldExtractIntakeAttachmentTextFromDatabaseInMemory() throws Exception {
        McpRuntimeService runtime = runtimeWithAttachment(attachment(
                "需求说明.txt", "text/plain", "这是需求附件的原始正文内容。".getBytes(java.nio.charset.StandardCharsets.UTF_8)));

        JsonNode response = runtime.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"get_intake_attachment","arguments":{"attachmentId":5,"intakeId":9}}}
                """));
        JsonNode result = objectMapper.readTree(response.at("/result/content/0/text").asText());
        assertEquals("这是需求附件的原始正文内容。", result.at("/text").asText());
        assertTrue(!result.at("/truncated").asBoolean());
        assertEquals(false, result.at("/image").asBoolean());
    }

    @Test
    void toolsCall_shouldRejectAttachmentOutsideIntake() throws Exception {
        McpRuntimeService runtime = runtimeWithAttachment(attachment(
                "需求说明.txt", "text/plain", "正文".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        JsonNode response = runtime.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"get_intake_attachment","arguments":{"attachmentId":5,"intakeId":8}}}
                """));
        assertTrue(response.toString().contains("附件不属于当前需求"));
    }

    @Test
    void toolsCall_shouldExplainImageAttachmentsWithoutText() throws Exception {
        McpRuntimeService runtime = runtimeWithAttachment(attachment(
                "页面截图.png", "image/png", new byte[]{1, 2, 3}));
        JsonNode response = runtime.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"get_intake_attachment","arguments":{"attachmentId":5}}}
                """));
        JsonNode result = objectMapper.readTree(response.at("/result/content/0/text").asText());
        assertTrue(result.at("/image").asBoolean());
        assertTrue(result.at("/text").isMissingNode());
        assertTrue(result.at("/note").asText().contains("图片附件"));
    }

    @Test
    void attachmentToolsExposeBothProtocolsAndHonorPageUnits() throws Exception {
        String body = "方案".repeat(4100) + "空调参数";
        var runtime = runtimeWithAttachment(attachment("材料.txt", "text/plain",
                body.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        var legacy = runtime.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"get_intake_attachment","arguments":{"attachmentId":5}}}
                """));
        assertEquals(body, objectMapper.readTree(legacy.at("/result/content/0/text").asText()).path("text").asText());
        var list = objectMapper.readTree(modern(runtime, "tools/list", null, null).body()).at("/result/tools");
        var text = toolNamed(list, "get_intake_attachment");
        assertEquals("integer", text.at("/inputSchema/properties/entryIndex/type").asText());
        var download = toolNamed(list, "download_intake_attachment");
        assertEquals("[\"attachmentId\"]", download.at("/inputSchema/required").toString());
        // REQ-47e72fa4 v1.3：归属二选一——需求附件传 intakeId，未收录的企微审批附件传 approvalCode
        assertTrue(download.at("/inputSchema/properties").has("intakeId"));
        assertTrue(download.at("/inputSchema/properties").has("approvalCode"));
        assertEquals("[{\"required\":[\"intakeId\"]},{\"required\":[\"approvalCode\"]}]",
                download.at("/inputSchema/oneOf").toString());
        var noOwner = modern(runtime, "tools/call", """
                "name":"download_intake_attachment","arguments":{"attachmentId":5}
                """, "download_intake_attachment");
        assertEquals("intakeId 与 approvalCode 必须且只能填写一个", objectMapper.readTree(noOwner.body())
                .at("/result/content/0/text").asText());
        assertEquals(65536, download.at("/inputSchema/properties/limit/maximum").asInt());
        var response = modern(runtime, "tools/call", """
                "name":"download_intake_attachment","arguments":{"intakeId":9,"attachmentId":5,"offset":"3","limit":3}
                """, "download_intake_attachment");
        var result = objectMapper.readTree(objectMapper.readTree(response.body()).at("/result/content/0/text").asText());
        assertEquals("bytes", result.path("unit").asText());
        assertEquals(6, result.path("nextOffset").asInt());
        assertEquals("案", new String(java.util.Base64.getDecoder().decode(result.path("content").asText()),
                java.nio.charset.StandardCharsets.UTF_8));
    }

    // ---- REQ-a365eca5 日志聚类视图 ----

    private McpRuntimeService logRuntime(BusinessLogSearchService logSearchService) {
        McpResourceService resourceService = resourceService(new McpCatalogResponse(
                List.of(Map.of(
                        "code", "BL000001",
                        "name", "保费分期",
                        "gitlabGroupName", "scf",
                        "involvedSystems", List.of("scf-payment"),
                        "globalSystems", List.of(),
                        "enabled", true
                )),
                List.of(Map.of("code", "prod", "name", "生产环境", "production", true, "enabled", true)),
                List.of(), List.of(), Map.of(), Map.of()));
        return new McpRuntimeService(
                resourceService, new FakeIntakeService(), new FakeGitlabRepositoryService(), null, logSearchService);
    }

    private JsonNode logToolSchema(McpRuntimeService runtimeService) throws Exception {
        JsonNode list = runtimeService.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}
                """));
        for (JsonNode tool : list.at("/result/tools")) {
            if ("search_business_logs".equals(tool.path("name").asText())) {
                return tool.path("inputSchema");
            }
        }
        throw new IllegalStateException("tools/list 里没有 search_business_logs");
    }

    @Test
    void handle_clusteredViewIsDispatchedWithItsOwnArgumentsAndStaysOptional() throws Exception {
        BusinessLogSearchService logSearchService = mock(BusinessLogSearchService.class);
        when(logSearchService.searchClustered(any())).thenReturn(new BusinessLogClusterResponse(
                "BL000001", "prod", List.of("scf-payment"), List.of("ERROR"),
                Instant.parse("2026-08-22T23:50:00Z"), Instant.parse("2026-08-23T00:00:00Z"),
                true, "clustered", 120L, "SAMPLE", 300, 1.0, List.of(), List.of(), 0, false, null));
        McpRuntimeService runtimeService = logRuntime(logSearchService);

        JsonNode response = runtimeService.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"search_business_logs","arguments":{
                  "businessLine":"保费分期","environmentCode":"prod","levels":"ERROR",
                  "from":"2026-08-22T23:50:00Z","to":"2026-08-23T00:00:00Z",
                  "view":"clustered","errorType":"PayException","sampleLimit":"500"
                }}}
                """));

        assertFalse(response.at("/result/isError").asBoolean(), response.toString());
        JsonNode result = objectMapper.readTree(response.at("/result/content/0/text").asText());
        assertEquals("clustered", result.path("view").asText());
        assertEquals("SAMPLE", result.path("countKind").asText());
        assertEquals(120L, result.path("totalHits").asLong());
        assertEquals(300, result.path("sampleSize").asInt());
        verify(logSearchService).searchClustered(argThat(request ->
                "clustered".equals(request.view())
                        && "PayException".equals(request.errorType())
                        && request.sampleLimit() == 500
                        && request.limit() == 50));
        verify(logSearchService, never()).search(any());

        JsonNode schema = logToolSchema(runtimeService);
        JsonNode properties = schema.path("properties");
        for (String name : List.of("businessLine", "environmentCode", "serviceNames", "levels", "from", "to",
                "phrase", "traceId", "requestId", "limit", "view", "errorType", "sampleLimit")) {
            assertTrue(properties.has(name), "缺少参数 " + name + "：" + schema);
        }
        assertEquals(2, schema.path("required").size(), "必填项不应因聚类视图增加：" + schema.path("required"));
    }

    @Test
    void handle_withoutViewTheRawSearchIsUsedAndClusterArgumentsStayEmpty() throws Exception {
        BusinessLogSearchService logSearchService = mock(BusinessLogSearchService.class);
        McpRuntimeService runtimeService = logRuntime(logSearchService);

        runtimeService.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"search_business_logs","arguments":{
                  "businessLine":"保费分期","environmentCode":"prod","view":"raw"
                }}}
                """));
        runtimeService.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"search_business_logs","arguments":{
                  "businessLine":"保费分期","environmentCode":"prod"
                }}}
                """));

        verify(logSearchService, never()).searchClustered(any());
        verify(logSearchService).search(argThat(request ->
                "raw".equals(request.view()) && request.errorType() == null && request.sampleLimit() == null));
        verify(logSearchService).search(argThat(request ->
                request.view() == null && request.errorType() == null && request.sampleLimit() == null));
    }

    @Test
    void handle_sampleLimitOutOfRangeIsRejectedBeforeAnyQuery() throws Exception {
        BusinessLogSearchService logSearchService = mock(BusinessLogSearchService.class);
        McpRuntimeService runtimeService = logRuntime(logSearchService);

        JsonNode tooLarge = runtimeService.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"search_business_logs","arguments":{
                  "businessLine":"保费分期","environmentCode":"prod","view":"clustered","sampleLimit":"5000"
                }}}
                """));
        JsonNode notANumber = runtimeService.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"search_business_logs","arguments":{
                  "businessLine":"保费分期","environmentCode":"prod","view":"clustered","sampleLimit":"many"
                }}}
                """));

        assertTrue(tooLarge.at("/result/isError").asBoolean(), tooLarge.toString());
        assertTrue(tooLarge.at("/result/content/0/text").asText().contains("sampleLimit"), tooLarge.toString());
        assertTrue(notANumber.at("/result/isError").asBoolean(), notANumber.toString());
        verifyNoInteractions(logSearchService);
    }

    // ---- REQ-a365eca5 外部审计的结果体积与分段耗时 ----

    @Test
    void externalAuditRecordsResultBytesAndStageTimingsForAllowedDeniedAndFailedCalls() throws Exception {
        BusinessLogSearchService logSearchService = mock(BusinessLogSearchService.class);
        when(logSearchService.search(any())).thenReturn(new BusinessLogSearchResponse(
                "BL000001", "prod", List.of("scf-payment-*"), List.of("scf-payment"), List.of("ERROR"),
                Instant.parse("2026-08-22T23:50:00Z"), Instant.parse("2026-08-23T00:00:00Z"),
                1, 0, false, true, List.of()));
        var runtime = logRuntime(logSearchService);
        var audit = mock(McpAuditLogger.class);
        runtime.setGatewayAuditLogger(audit);
        var authz = mock(McpAuthorizationService.class);
        runtime.setMcpAuthorizationService(authz);
        var risk = mock(McpRiskGovernanceService.class);
        runtime.setMcpRiskGovernanceService(risk);
        when(authz.authorizeToolCall(any(), eq("search_business_logs"), any(), any()))
                .thenReturn(new McpAuthorizationService.AuthorizedScope("BUSINESS_LOGS_READ", "BL000001", "prod"));
        when(risk.evaluate(any(), any(), any(), any(), any(), any()))
                .thenReturn(McpRiskGovernanceService.RiskEvaluation.allow());
        String arguments = "{\"businessLine\":\"保费分期\",\"environmentCode\":\"prod\"}";
        var security = SecurityContextHolder.getContext();
        SecurityContextHolder.setContext(SecurityContextHolder.createEmptyContext());
        try {
            var auth = UsernamePasswordAuthenticationToken.authenticated("reader", null, List.of());
            auth.setDetails(new McpCallerContext(McpCallerContext.CallerType.EXTERNAL_PAT, McpCallerContext.ClientTier.INTERNAL_CLIENT,
                    42L, "reader", "Reader", List.of(), List.of(), "client", "Client", null));
            SecurityContextHolder.getContext().setAuthentication(auth);

            JsonNode allowed = callTool(runtime, "search_business_logs", arguments);
            String rendered = allowed.at("/result/content/0/text").asText();
            assertFalse(allowed.at("/result/isError").asBoolean(), rendered);

            // 风控拒绝：工具没有执行，量不到执行阶段。
            when(risk.evaluate(any(), any(), any(), any(), any(), any())).thenReturn(new McpRiskGovernanceService.RiskEvaluation(
                    "DENY", "POLICY", "HIGH", "超出该业务线的授权范围", null, "R-1"));
            assertTrue(errorTextOf(callTool(runtime, "search_business_logs", arguments)).contains("超出该业务线"));

            // 授权通过但参数校验失败：同样没有结果体积。
            when(risk.evaluate(any(), any(), any(), any(), any(), any()))
                    .thenReturn(McpRiskGovernanceService.RiskEvaluation.allow());
            assertTrue(errorTextOf(callTool(runtime, "search_business_logs", "{\"environmentCode\":\"prod\"}"))
                    .contains("businessLine"));

            var captor = org.mockito.ArgumentCaptor.forClass(Map.class);
            verify(audit, org.mockito.Mockito.times(3)).record(captor.capture());
            List<Map> rows = captor.getAllValues();

            Map allowedRow = rows.get(0);
            assertEquals("search_business_logs", allowedRow.get("tool"));
            assertEquals("EXTERNAL_PAT", allowedRow.get("callerType"));
            assertEquals("ALLOWED", allowedRow.get("decision"));
            assertEquals("SUCCEEDED", allowedRow.get("status"));
            assertEquals("BL000001", allowedRow.get("targetKey"));
            assertEquals((long) rendered.getBytes(java.nio.charset.StandardCharsets.UTF_8).length, allowedRow.get("resultBytes"));
            long allowedStages = 0;
            for (String stage : List.of("authorizeMs", "riskMs", "executeMs", "renderMs")) {
                assertTrue(allowedRow.get(stage) instanceof Long ms && ms >= 0, stage + "=" + allowedRow.get(stage));
                allowedStages += (Long) allowedRow.get(stage);
            }
            assertTrue((Long) allowedRow.get("durationMillis") >= allowedStages, allowedRow.toString());

            Map deniedRow = rows.get(1);
            assertEquals("DENIED", deniedRow.get("decision"));
            assertEquals("FAILED", deniedRow.get("status"));
            assertEquals("HIGH", deniedRow.get("riskLevel"));
            assertEquals(0L, deniedRow.get("resultBytes"));
            assertEquals(0L, deniedRow.get("executeMs"));
            assertEquals("超出该业务线的授权范围", deniedRow.get("error"));

            Map failedRow = rows.get(2);
            assertEquals("ERROR", failedRow.get("decision"));
            assertEquals("FAILED", failedRow.get("status"));
            assertEquals(0L, failedRow.get("resultBytes"));
            assertTrue(failedRow.containsKey("renderMs"));
        } finally {
            SecurityContextHolder.setContext(security);
        }
    }

    // ---- REQ-a365eca5 排查上下文工具 ----

    private static final String TROUBLESHOOTING = McpCapabilityCatalog.TROUBLESHOOTING_CONTEXT_TOOL;
    /** 含 "b13812345678c"：中间 11 位数字两边都是字母，外部脱敏会把它当成手机号。 */
    private static final String SHA_WITH_PHONE_LIKE_RUN = "a1f3c9d2e4" + "b1381234567" + "8cdef0ab12" + "90abcdef12";

    private McpResourceService coordinateCatalog() {
        return resourceService(new McpCatalogResponse(
                List.of(Map.of(
                        "code", "BL000006",
                        "name", "物流平台",
                        "gitlabGroupName", "wuliu",
                        "involvedSystems", List.of("wuliu-tms"),
                        "globalSystems", List.of(),
                        "enabled", true
                ), Map.of(
                        "code", "BL000007",
                        "name", "汇浦",
                        "gitlabGroupName", "ca-assets",
                        "involvedSystems", List.of("assets-saps"),
                        "globalSystems", List.of(),
                        "enabled", true
                )),
                List.of(Map.of("code", "prod", "name", "生产环境", "production", true, "enabled", true),
                        Map.of("code", "test", "name", "测试环境", "production", false, "enabled", true),
                        Map.of("code", "uat", "name", "预发环境", "production", false, "enabled", false)),
                List.of(databaseTarget("wuliu-db-test", "BL000006", "test", "wuliu-tms"),
                        databaseTarget("assets-db-test", "BL000007", "test", "assets-saps")),
                List.of(serverTarget("wuliu-server-test", "BL000006", "test", "wuliu-tms")),
                Map.of("projectVaultPath", "/mnt/workhub/project-knowledge", "projectDocumentPath", "/workspace/workhub-server/docs"),
                Map.of("webApiUrl", "http://gitlab.example.com", "sshHost", "git@gitlab.example.com", "accessTokenConfigured", true)
        ));
    }

    private static Map<String, Object> repositoriesSection(boolean available, String reason, String sha) {
        Map<String, Object> section = new java.util.LinkedHashMap<>();
        section.put("available", available);
        if (reason != null) {
            section.put("reason", reason);
        }
        List<Map<String, Object>> items = new java.util.ArrayList<>();
        if (sha != null) {
            Map<String, Object> item = new java.util.LinkedHashMap<>();
            item.put("projectPath", "wuliu/tms");
            item.put("branch", "main");
            item.put("branchSource", "PRODUCTION_DEFAULT");
            item.put("commitSha", sha);
            item.put("checkedAt", "2026-12-20T08:00:00Z");
            item.put("deploymentSha", sha);
            item.put("matchesDeployment", true);
            items.add(item);
        }
        section.put("items", items);
        return section;
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new java.util.ArrayList<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    @Test
    void troubleshootingContext_isListedOnlyWhenWiredAsAReadOnlyDiscoveryTool() throws Exception {
        McpRuntimeService bare = new McpRuntimeService(coordinateCatalog(), new FakeIntakeService(), new FakeGitlabRepositoryService());
        assertFalse(bare.handle(objectMapper.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"))
                .at("/result/tools").toString().contains(TROUBLESHOOTING));

        McpRuntimeService wired = new McpRuntimeService(coordinateCatalog(), new FakeIntakeService(), new FakeGitlabRepositoryService());
        wired.setTroubleshootingContextService(mock(TroubleshootingContextService.class));
        JsonNode tools = wired.handle(objectMapper.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}")).at("/result/tools");

        JsonNode tool = toolNamed(tools, TROUBLESHOOTING);
        assertEquals(List.of("businessLine", "environmentCode"), objectMapper.convertValue(tool.path("inputSchema").path("required"),
                objectMapper.getTypeFactory().constructCollectionType(List.class, String.class)));
        assertTrue(tool.at("/inputSchema/properties").has("intakeId"), tool.toString());
        assertEquals("integer", tool.at("/inputSchema/properties/intakeId/type").asText());
        assertTrue(tool.at("/annotations/readOnlyHint").asBoolean());
        assertFalse(tool.at("/annotations/destructiveHint").asBoolean());
        var metadata = new McpCapabilityCatalog().resolveOrDefault(TROUBLESHOOTING);
        assertEquals(cn.aslight.workhub.model.mcp.McpCapabilityGroup.DISCOVERY, metadata.capabilityGroup());
        assertFalse(metadata.writeOperation());
        assertFalse(metadata.internalAgentOnly());
        assertEquals("LOW", metadata.defaultRiskLevel());
        int occurrences = 0;
        for (JsonNode candidate : tools) {
            if (TROUBLESHOOTING.equals(candidate.path("name").asText())) {
                occurrences++;
            }
        }
        assertEquals(1, occurrences);
    }

    @Test
    void troubleshootingContext_sharesTheBusinessLineContextAndAddsCoordinates() throws Exception {
        TroubleshootingContextService service = mock(TroubleshootingContextService.class);
        Map<String, Object> repositories = repositoriesSection(true, null, SHA_WITH_PHONE_LIKE_RUN);
        when(service.repositories(any(), eq("BL000006"), eq("PROD"), org.mockito.ArgumentMatchers.isNull())).thenReturn(repositories);
        when(service.logScopes("BL000006", "PROD")).thenReturn(new TroubleshootingContextService.LogScopes(
                List.of(Map.of("id", 1L, "watchMode", "ALL", "indexPatterns", List.of("wuliu-*"), "services", List.of())), null));
        McpRuntimeService runtime = new McpRuntimeService(coordinateCatalog(), new FakeIntakeService(), new FakeGitlabRepositoryService());
        runtime.setTroubleshootingContextService(service);
        var files = mock(RepositoryFileService.class);
        when(files.enabled()).thenReturn(true);
        runtime.setRepositoryFileService(files);
        runtime.setRepositoryReader(mock(McpRepositoryReader.class));

        JsonNode context = resultOf(callTool(runtime, TROUBLESHOOTING,
                "{\"businessLine\":\"物流平台\",\"environmentCode\":\"prod\"}"));
        JsonNode reference = resultOf(callTool(runtime, "get_business_line_context", "{\"businessLine\":\"物流平台\"}"));

        // 共用的六段与 get_business_line_context 逐项相同
        for (String key : List.of("businessLine", "accessEndpoints", "gitlab", "knowledge", "databaseTargets", "serverTargets")) {
            assertEquals(reference.path(key), context.path(key), key);
        }
        assertEquals("BL000006", context.at("/businessLine/code").asText());
        assertEquals(List.of("businessLine", "accessEndpoints", "gitlab", "knowledge", "databaseTargets", "serverTargets",
                "environmentCode", "repositories", "logScopes", "generatedAt"), fieldNames(context));
        assertEquals("PROD", context.path("environmentCode").asText());
        assertEquals(objectMapper.valueToTree(repositories), context.path("repositories"));
        assertEquals(1L, context.at("/logScopes/0/id").asLong());
        assertEquals(List.of("wuliu-*"), objectMapper.convertValue(context.at("/logScopes/0/indexPatterns"),
                objectMapper.getTypeFactory().constructCollectionType(List.class, String.class)));
        assertFalse(context.has("logScopeNote"));
        assertFalse(context.has("requirement"));
        assertTrue(context.path("generatedAt").asText().matches("20[0-9]{2}-[0-9]{2}-[0-9]{2}T.*"), context.path("generatedAt").asText());
        verify(service).repositories(any(), eq("BL000006"), eq("PROD"), org.mockito.ArgumentMatchers.isNull());
        verify(service).logScopes("BL000006", "PROD");
    }

    @Test
    void troubleshootingContext_addsTheScopeNoteWhenLogScopesExplainWhySearchWouldRefuse() throws Exception {
        TroubleshootingContextService service = mock(TroubleshootingContextService.class);
        when(service.repositories(any(), any(), any(), any())).thenReturn(repositoriesSection(true, null, null));
        when(service.logScopes("BL000006", "TEST"))
                .thenReturn(new TroubleshootingContextService.LogScopes(List.of(), "当前业务线环境没有启用的 ELK 日志范围，search_business_logs 会拒绝查询。"));
        McpRuntimeService runtime = new McpRuntimeService(coordinateCatalog(), new FakeIntakeService(), new FakeGitlabRepositoryService());
        runtime.setTroubleshootingContextService(service);

        JsonNode context = resultOf(callTool(runtime, TROUBLESHOOTING,
                "{\"businessLine\":\"BL000006\",\"environmentCode\":\"Test\"}"));

        assertEquals("TEST", context.path("environmentCode").asText());
        assertEquals(List.of("logScopes", "logScopeNote", "generatedAt"), fieldNames(context).subList(fieldNames(context).size() - 3, fieldNames(context).size()));
        assertEquals("当前业务线环境没有启用的 ELK 日志范围，search_business_logs 会拒绝查询。", context.path("logScopeNote").asText());
    }

    @Test
    void troubleshootingContext_rejectsUnknownCoordinatesBeforeResolvingAnything() throws Exception {
        TroubleshootingContextService service = mock(TroubleshootingContextService.class);
        McpRuntimeService runtime = new McpRuntimeService(coordinateCatalog(), new FakeIntakeService(), new FakeGitlabRepositoryService());
        runtime.setTroubleshootingContextService(service);

        String unknownLine = errorTextOf(callTool(runtime, TROUBLESHOOTING, "{\"businessLine\":\"未知\",\"environmentCode\":\"prod\"}"));
        assertTrue(unknownLine.contains("业务线不存在或无权访问：未知"), unknownLine);
        assertTrue(errorTextOf(callTool(runtime, TROUBLESHOOTING, "{\"businessLine\":\"物流平台\",\"environmentCode\":\"sit\"}"))
                .contains("环境不存在或无权访问：sit"));
        assertTrue(errorTextOf(callTool(runtime, TROUBLESHOOTING, "{\"businessLine\":\"物流平台\",\"environmentCode\":\"uat\"}"))
                .contains("环境不存在或无权访问：uat"));
        assertTrue(errorTextOf(callTool(runtime, TROUBLESHOOTING, "{\"environmentCode\":\"prod\"}")).contains("MCP 参数缺少字段"));
        assertTrue(errorTextOf(callTool(runtime, TROUBLESHOOTING, "{\"businessLine\":\"物流平台\"}")).contains("MCP 参数缺少字段"));
        assertTrue(errorTextOf(callTool(runtime, TROUBLESHOOTING,
                "{\"businessLine\":\"物流平台\",\"environmentCode\":\"prod\",\"intakeId\":\"0\"}")).contains("intakeId 必须是正整数"));
        assertTrue(errorTextOf(callTool(runtime, TROUBLESHOOTING,
                "{\"businessLine\":\"物流平台\",\"environmentCode\":\"prod\",\"intakeId\":\"abc\"}")).contains("MCP 参数必须是数字"));
        verifyNoInteractions(service);
    }

    @Test
    void troubleshootingContext_requirementSectionIsWhatTheRequirementToolReturnsAndFeedsBranchSelection() throws Exception {
        FakeIntakeService intakeService = new FakeIntakeService();
        intakeService.detailResponse = new IntakeDetailResponse(
                88L, "UPLOAD", "需求管理", null, "张三", "李四", LocalDateTime.parse("2026-06-01T10:00:00"), "测试中", "需求原始内容",
                structuredData(), List.of("assets-saps"), List.of(), List.of(), "已确认", "SUCCEEDED", null,
                LocalDateTime.parse("2026-06-01T10:05:00"), null, List.of(), List.of(), null,
                LocalDateTime.parse("2026-06-01T10:00:00"), LocalDateTime.parse("2026-06-01T10:05:00"));
        TroubleshootingContextService service = mock(TroubleshootingContextService.class);
        when(service.repositories(any(), any(), any(), any())).thenReturn(repositoriesSection(true, null, null));
        when(service.logScopes(any(), any())).thenReturn(new TroubleshootingContextService.LogScopes(List.of(), null));
        McpRuntimeService runtime = new McpRuntimeService(coordinateCatalog(), intakeService, new FakeGitlabRepositoryService());
        runtime.setTroubleshootingContextService(service);
        var files = mock(RepositoryFileService.class);
        when(files.enabled()).thenReturn(true);
        runtime.setRepositoryFileService(files);
        runtime.setRepositoryReader(mock(McpRepositoryReader.class));

        JsonNode context = resultOf(callTool(runtime, TROUBLESHOOTING,
                "{\"businessLine\":\"汇浦\",\"environmentCode\":\"test\",\"intakeId\":\"88\"}"));
        JsonNode reference = resultOf(callTool(runtime, "get_requirement_test_context",
                "{\"intakeId\":\"88\",\"environmentCode\":\"test\"}"));

        assertEquals(reference, context.path("requirement"));
        assertEquals("feature/demo", context.at("/requirement/requirement/developmentBranchName").asText());
        assertEquals(List.of("logScopes", "requirement", "generatedAt"),
                fieldNames(context).subList(fieldNames(context).size() - 3, fieldNames(context).size()));
        verify(service).repositories(any(), eq("BL000007"), eq("TEST"), eq(88L));

        // 需求属于另一条业务线：仓库分支会按这个需求来选，直接说明原因
        assertTrue(errorTextOf(callTool(runtime, TROUBLESHOOTING,
                "{\"businessLine\":\"物流平台\",\"environmentCode\":\"test\",\"intakeId\":\"88\"}"))
                .contains("需求 88 不属于业务线 物流平台（BL000006）"), "名称（编码）（REQ-a4dda753）");
    }

    @Test
    void troubleshootingContext_externalCallerOnlySeesWhatTheRoleAlreadyMaySee() throws Exception {
        var governance = mock(McpGovernanceConfigService.class);
        var config = new McpGovernanceConfigEntity();
        config.setExternalMcpEnabled(true);
        when(governance.getEntity()).thenReturn(config);
        var roles = mock(McpRolePolicyService.class);
        TroubleshootingContextService service = mock(TroubleshootingContextService.class);
        when(service.repositories(any(), any(), any(), any())).thenReturn(repositoriesSection(true, null, SHA_WITH_PHONE_LIKE_RUN));
        when(service.logScopes(any(), any())).thenReturn(new TroubleshootingContextService.LogScopes(
                List.of(Map.of("id", 1L, "watchMode", "ALL", "indexPatterns", List.of("idx-b13812345678c"), "services", List.of())), null));
        var cryptoService = new McpCryptoService(new McpProperties());
        BusinessLineAccessConfigEntity withCredential = accessConfig("BL000006", "test", "OPERATIONS", "运营端",
                "https://ops.example.test", null, true);
        withCredential.setLoginUsername("ops.user");
        withCredential.setLoginPasswordEncrypted(cryptoService.encrypt("ops-secret"));
        FakeIntakeService intakeService = new FakeIntakeService();
        McpRuntimeService runtime = new McpRuntimeService(coordinateCatalog(), intakeService, new FakeGitlabRepositoryService(),
                new FakeBusinessLineAccessConfigMapper(List.of(withCredential)), null, null, null, cryptoService);
        runtime.setTroubleshootingContextService(service);
        var files = mock(RepositoryFileService.class);
        when(files.enabled()).thenReturn(true);
        runtime.setRepositoryFileService(files);
        runtime.setRepositoryReader(mock(McpRepositoryReader.class));
        runtime.setMcpAuthorizationService(new McpAuthorizationService(governance, roles, new McpCapabilityCatalog()));
        runtime.setMcpExternalOutputMasker(new McpExternalOutputMasker(governance));
        var security = SecurityContextHolder.getContext();
        SecurityContextHolder.setContext(SecurityContextHolder.createEmptyContext());
        try {
            var auth = UsernamePasswordAuthenticationToken.authenticated("reader", null, List.of());
            auth.setDetails(new McpCallerContext(McpCallerContext.CallerType.EXTERNAL_PAT, McpCallerContext.ClientTier.INTERNAL_CLIENT,
                    7L, "reader", "reader", List.of(), List.of(), "client", "Client", null));
            SecurityContextHolder.getContext().setAuthentication(auth);
            String arguments = "{\"businessLine\":\"BL000006\",\"environmentCode\":\"test\"}";

            // 角色只有排查上下文：没有仓库读取，也没有 get_business_line_context
            when(roles.evaluateForUser(eq(7L), eq("reader"), any())).thenReturn(new McpRolePolicyService.EffectiveRoleGrant(
                    true, List.of(), List.of(), Set.of(TROUBLESHOOTING), false, Set.of("BL000006"), false));
            JsonNode limited = resultOf(callTool(runtime, TROUBLESHOOTING, arguments));
            assertEquals(false, limited.at("/repositories/available").asBoolean());
            assertEquals("当前角色未获授代码仓库读取工具", limited.at("/repositories/reason").asText());
            assertEquals("[REDACTED]", limited.at("/accessEndpoints/0/loginPassword").asText(), limited.toString());
            assertEquals(List.of(), objectMapper.convertValue(limited.at("/repositories/items"),
                    objectMapper.getTypeFactory().constructCollectionType(List.class, Object.class)));
            verify(service, never()).repositories(any(), any(), any(), any());
            // 业务线超出角色范围：由授权层拒绝，报错与其它工具相同
            assertTrue(errorTextOf(callTool(runtime, TROUBLESHOOTING, "{\"businessLine\":\"BL000007\",\"environmentCode\":\"test\"}"))
                    .contains("无权访问业务线"));
            assertTrue(errorTextOf(callTool(runtime, TROUBLESHOOTING, "{\"businessLine\":\"BL000006\",\"environmentCode\":\"prod\"}"))
                    .contains("生产环境"));
            assertTrue(errorTextOf(callTool(runtime, TROUBLESHOOTING,
                    "{\"businessLine\":\"BL000006\",\"environmentCode\":\"test\",\"intakeId\":\"88\"}"))
                    .contains("当前角色未获授 get_requirement_test_context"));
            assertNull(intakeService.detailIntakeId, "没有需求工具授权时不应读取需求内容");

            // 角色另有仓库读取和 get_business_line_context：仓库段出来，核验过的提交和登录凭据按原文返回
            when(roles.evaluateForUser(eq(7L), eq("reader"), any())).thenReturn(new McpRolePolicyService.EffectiveRoleGrant(
                    true, List.of(), List.of(), Set.of(TROUBLESHOOTING, "read_repository_text_file", "get_business_line_context"),
                    false, Set.of("BL000006"), false));
            JsonNode full = resultOf(callTool(runtime, TROUBLESHOOTING, arguments));
            assertEquals(true, full.at("/repositories/available").asBoolean());
            assertEquals(SHA_WITH_PHONE_LIKE_RUN, full.at("/repositories/items/0/commitSha").asText(), full.toString());
            assertEquals(SHA_WITH_PHONE_LIKE_RUN, full.at("/repositories/items/0/deploymentSha").asText());
            // 同一段数字放在没有放行的字段里会被脱敏，说明上面的提交确实是靠放行才保留的
            assertTrue(!"idx-b13812345678c".equals(full.at("/logScopes/0/indexPatterns/0").asText()), full.toString());
            assertEquals("ops-secret", full.at("/accessEndpoints/0/loginPassword").asText(), full.toString());
            verify(service).repositories(any(), eq("BL000006"), eq("TEST"), org.mockito.ArgumentMatchers.isNull());
        } finally {
            SecurityContextHolder.setContext(security);
        }
    }

    // ---- REQ-a365eca5 数据字典工具 ----

    private static final String SCHEMA_TOOL = McpCapabilityCatalog.BUSINESS_SCHEMA_TOOL;

    private McpRuntimeService schemaRuntime(McpResourceService resources, DatabaseDiagnosticService schemaService) {
        McpRuntimeService runtime = new McpRuntimeService(resources, new FakeIntakeService(), new FakeGitlabRepositoryService(),
                null, mock(BusinessLogSearchService.class));
        runtime.setSchemaServiceFactory(catalog -> schemaService);
        return runtime;
    }

    private List<String> stringList(JsonNode array) {
        return objectMapper.convertValue(array, objectMapper.getTypeFactory().constructCollectionType(List.class, String.class));
    }

    @Test
    void businessSchema_isListedAsAReadOnlyDatabaseTool() throws Exception {
        McpRuntimeService runtime = schemaRuntime(coordinateCatalog(), mock(DatabaseDiagnosticService.class));
        JsonNode tools = runtime.handle(objectMapper.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}")).at("/result/tools");

        JsonNode tool = toolNamed(tools, SCHEMA_TOOL);
        assertEquals(List.of("businessLine", "environmentCode"), stringList(tool.path("inputSchema").path("required")));
        for (String name : List.of("targetKey", "profileKey", "schema", "keyword", "tables", "offset", "limit")) {
            assertTrue(tool.at("/inputSchema/properties").has(name), "缺少可选参数 " + name);
        }
        assertEquals("integer", tool.at("/inputSchema/properties/limit/type").asText());
        assertTrue(tool.at("/annotations/readOnlyHint").asBoolean());
        assertFalse(tool.at("/annotations/destructiveHint").asBoolean());
        var metadata = new McpCapabilityCatalog().resolveOrDefault(SCHEMA_TOOL);
        assertEquals(cn.aslight.workhub.model.mcp.McpCapabilityGroup.DATABASE_READ, metadata.capabilityGroup());
        assertFalse(metadata.writeOperation());
        assertFalse(metadata.internalAgentOnly());
        assertEquals("LOW", metadata.defaultRiskLevel());
        // 与只读 SQL 工具分属同一分组：授权页按分组展示时，新工具归在“数据库只读”下
        assertEquals(cn.aslight.workhub.model.mcp.McpCapabilityGroup.DATABASE_READ,
                new McpCapabilityCatalog().resolveOrDefault("run_readonly_query").capabilityGroup());
    }

    @Test
    void businessSchema_picksTheOnlyDatabaseTargetAndPassesTheCoordinatesThrough() throws Exception {
        DatabaseDiagnosticService schemaService = mock(DatabaseDiagnosticService.class);
        Map<String, Object> dictionary = Map.of("targetKey", "wuliu-db-test", "cached", false, "total", 0, "tables", List.of());
        when(schemaService.describeBusinessSchema(any())).thenReturn(dictionary);
        McpRuntimeService runtime = schemaRuntime(coordinateCatalog(), schemaService);

        JsonNode first = resultOf(callTool(runtime, SCHEMA_TOOL,
                "{\"businessLine\":\"物流平台\",\"environmentCode\":\"Test\"}"));

        assertEquals(objectMapper.valueToTree(dictionary), first);
        verify(schemaService).describeBusinessSchema(argThat(request ->
                "wuliu-db-test".equals(request.target().key()) && request.profileKey() == null
                        && "BL000006".equals(request.businessLineCode())
                        // 环境码按调用方原样传给服务，归属比较不区分大小写
                        && "Test".equals(request.environmentCode())
                        && request.schema() == null && request.keyword() == null && request.tables() == null
                        && request.offset() == null && request.limit() == null));

        resultOf(callTool(runtime, SCHEMA_TOOL,
                "{\"businessLine\":\"BL000007\",\"environmentCode\":\"test\",\"targetKey\":\"assets-db-test\",\"profileKey\":\"diagnostic\","
                        + "\"schema\":\"assets\",\"keyword\":\"订单\",\"tables\":\"assets.orders,order_item\",\"offset\":\"40\",\"limit\":\"20\"}"));

        verify(schemaService).describeBusinessSchema(argThat(request ->
                "assets-db-test".equals(request.target().key()) && "diagnostic".equals(request.profileKey())
                        && "BL000007".equals(request.businessLineCode()) && "assets".equals(request.schema())
                        && "订单".equals(request.keyword()) && request.tables().equals(List.of("assets.orders", "order_item"))
                        && request.offset() == 40 && request.limit() == 20));
    }

    @Test
    void businessSchema_refusesTargetsOutsideTheLineAndEnvironmentBeforeQuerying() throws Exception {
        DatabaseDiagnosticService schemaService = mock(DatabaseDiagnosticService.class);
        McpResourceService resources = resourceService(new McpCatalogResponse(
                List.of(Map.of("code", "BL000006", "name", "物流平台", "gitlabGroupName", "wuliu", "involvedSystems", List.of("wuliu-tms"),
                                "globalSystems", List.of(), "enabled", true),
                        Map.of("code", "BL000007", "name", "汇浦", "gitlabGroupName", "ca-assets", "involvedSystems", List.of("assets-saps"),
                                "globalSystems", List.of(), "enabled", true)),
                List.of(Map.of("code", "prod", "name", "生产环境", "production", true, "enabled", true),
                        Map.of("code", "test", "name", "测试环境", "production", false, "enabled", true)),
                List.of(databaseTarget("wuliu-db-test", "BL000006", "test", "wuliu-tms"),
                        databaseTarget("wuliu-db-2-test", "BL000006", "test", "wuliu-tms"),
                        databaseTarget("wuliu-db-prod", "BL000006", "prod", "wuliu-tms"),
                        databaseTarget("assets-db-test", "BL000007", "test", "assets-saps")),
                List.of(), Map.of(), Map.of()));
        McpRuntimeService runtime = schemaRuntime(resources, schemaService);

        String noTarget = errorTextOf(callTool(runtime, SCHEMA_TOOL, "{\"businessLine\":\"汇浦\",\"environmentCode\":\"prod\"}"));
        assertTrue(noTarget.contains("该业务线环境没有数据库目标：汇浦（BL000007） prod"), noTarget);
        String ambiguous = errorTextOf(callTool(runtime, SCHEMA_TOOL, "{\"businessLine\":\"物流平台\",\"environmentCode\":\"test\"}"));
        assertTrue(ambiguous.contains("请用 targetKey 指定") && ambiguous.contains("wuliu-db-test")
                && ambiguous.contains("wuliu-db-2-test") && !ambiguous.contains("wuliu-db-prod"), ambiguous);
        String otherLine = errorTextOf(callTool(runtime, SCHEMA_TOOL,
                "{\"businessLine\":\"物流平台\",\"environmentCode\":\"test\",\"targetKey\":\"assets-db-test\"}"));
        assertTrue(otherLine.contains("数据库目标不存在或不属于该业务线与环境：assets-db-test"), otherLine);
        String otherEnvironment = errorTextOf(callTool(runtime, SCHEMA_TOOL,
                "{\"businessLine\":\"物流平台\",\"environmentCode\":\"test\",\"targetKey\":\"wuliu-db-prod\"}"));
        assertTrue(otherEnvironment.contains("数据库目标不存在或不属于该业务线与环境：wuliu-db-prod"), otherEnvironment);
        assertTrue(errorTextOf(callTool(runtime, SCHEMA_TOOL, "{\"businessLine\":\"未知\",\"environmentCode\":\"test\"}"))
                .contains("业务线不存在或无权访问：未知"));
        assertTrue(errorTextOf(callTool(runtime, SCHEMA_TOOL,
                "{\"businessLine\":\"物流平台\",\"environmentCode\":\"test\",\"limit\":\"501\"}")).contains("MCP 参数超出范围"));
        assertTrue(errorTextOf(callTool(runtime, SCHEMA_TOOL,
                "{\"businessLine\":\"物流平台\",\"environmentCode\":\"test\",\"offset\":\"-1\"}")).contains("MCP 参数超出范围"));
        assertTrue(errorTextOf(callTool(runtime, SCHEMA_TOOL, "{\"businessLine\":\"物流平台\"}")).contains("MCP 参数缺少字段"));
        verifyNoInteractions(schemaService);

        // 服务里的校验（标识符、清单外的表名、归属）原样回给调用方
        when(schemaService.describeBusinessSchema(any())).thenThrow(new IllegalArgumentException("表不在清单里：nope"));
        assertTrue(errorTextOf(callTool(runtime, SCHEMA_TOOL, "{\"businessLine\":\"物流平台\",\"environmentCode\":\"prod\"}"))
                .contains("表不在清单里：nope"));
    }

    @Test
    void businessSchema_externalCallerOnlyReachesTargetsTheirRoleMayUse() throws Exception {
        var governance = mock(McpGovernanceConfigService.class);
        var config = new McpGovernanceConfigEntity();
        config.setExternalMcpEnabled(true);
        when(governance.getEntity()).thenReturn(config);
        var roles = mock(McpRolePolicyService.class);
        DatabaseDiagnosticService schemaService = mock(DatabaseDiagnosticService.class);
        when(schemaService.describeBusinessSchema(any()))
                .thenReturn(Map.of("targetKey", "wuliu-db-test", "cached", false, "total", 0, "tables", List.of()));
        McpRuntimeService runtime = schemaRuntime(coordinateCatalog(), schemaService);
        runtime.setMcpAuthorizationService(new McpAuthorizationService(governance, roles, new McpCapabilityCatalog()));
        var security = SecurityContextHolder.getContext();
        SecurityContextHolder.setContext(SecurityContextHolder.createEmptyContext());
        try {
            var auth = UsernamePasswordAuthenticationToken.authenticated("reader", null, List.of());
            auth.setDetails(new McpCallerContext(McpCallerContext.CallerType.EXTERNAL_PAT, McpCallerContext.ClientTier.INTERNAL_CLIENT,
                    7L, "reader", "reader", List.of(), List.of(), "client", "Client", null));
            SecurityContextHolder.getContext().setAuthentication(auth);
            // 角色只获授数据字典工具，业务线只有物流平台，不含生产环境
            when(roles.evaluateForUser(eq(7L), eq("reader"), any())).thenReturn(new McpRolePolicyService.EffectiveRoleGrant(
                    true, List.of(), List.of(), Set.of(SCHEMA_TOOL), false, Set.of("BL000006"), false));

            assertTrue(errorTextOf(callTool(runtime, SCHEMA_TOOL, "{\"businessLine\":\"汇浦\",\"environmentCode\":\"test\"}"))
                    .contains("无权访问业务线"), "业务线超出角色范围时由授权层拒绝");
            // 别的业务线的目标：授权层按目标归属拒绝，报错与其它工具相同
            assertTrue(errorTextOf(callTool(runtime, SCHEMA_TOOL,
                    "{\"businessLine\":\"物流平台\",\"environmentCode\":\"test\",\"targetKey\":\"assets-db-test\"}"))
                    .contains("无权访问数据库目标"));
            assertTrue(errorTextOf(callTool(runtime, SCHEMA_TOOL, "{\"businessLine\":\"物流平台\",\"environmentCode\":\"prod\"}"))
                    .contains("生产环境"), "生产环境未获授");
            verifyNoInteractions(schemaService);

            assertEquals("wuliu-db-test", resultOf(callTool(runtime, SCHEMA_TOOL,
                    "{\"businessLine\":\"物流平台\",\"environmentCode\":\"test\"}")).path("targetKey").asText());
            verify(schemaService).describeBusinessSchema(argThat(request ->
                    "wuliu-db-test".equals(request.target().key()) && "BL000006".equals(request.businessLineCode())));
        } finally {
            SecurityContextHolder.setContext(security);
        }
    }

    // ---- REQ-a365eca5 服务端指引与工具描述 ----

    @Test
    void serverInstructionsAndToolDescriptionsPointToTheShortestPath() throws Exception {
        McpRuntimeService runtime = schemaRuntime(coordinateCatalog(), mock(DatabaseDiagnosticService.class));
        runtime.setTroubleshootingContextService(mock(TroubleshootingContextService.class));
        runtime.setAgentChatBridgeService(mock(cn.aslight.workhub.service.agent.AgentChatBridgeService.class));

        var initialize = runtime.handleHttp("""
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"zcode","version":"0"}}}
                """, null);
        assertEquals(200, initialize.status(), initialize.body());
        String instructions = objectMapper.readTree(initialize.body()).at("/result/instructions").asText();
        assertFalse(instructions.isBlank(), initialize.body());
        // 三句最短路径：先调排查上下文；日志加 view=clustered 并核对 view；查库前先调数据字典
        assertTrue(instructions.contains("开始排查先调 get_troubleshooting_context"), instructions);
        assertTrue(instructions.contains("加 view=clustered") && instructions.contains("核对响应里的 view 字段是 clustered"), instructions);
        assertTrue(instructions.contains("查库前先调 describe_business_schema"), instructions);
        // 原有的约束原样保留，新入口排在日志查询之前
        assertTrue(instructions.contains("必须先确认业务线、环境和分支") && instructions.contains("数据库只允许只读 SQL"), instructions);
        assertTrue(instructions.indexOf("get_troubleshooting_context") < instructions.indexOf("search_business_logs 实时查询"), instructions);

        JsonNode tools = runtime.handle(objectMapper.readTree("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}")).at("/result/tools");
        String ticketGuide = toolNamed(tools, "create_issue").path("description").asText();
        assertTrue(ticketGuide.contains("待核实") && ticketGuide.contains("分条") && ticketGuide.contains("库表"));
        String logs = toolNamed(tools, "search_business_logs").path("description").asText();
        for (String expected : List.of("view=clustered", "countKind", "EXACT", "SAMPLE", "sampleLimit", "errorType",
                "rejected unless view=clustered", "no query receipt")) {
            assertTrue(logs.contains(expected), "search_business_logs 的描述缺少 " + expected + "：" + logs);
        }
        String context = toolNamed(tools, TROUBLESHOOTING).path("description").asText();
        for (String expected : List.of("get_requirement_test_context", "logScopeNote", "matchesDeployment", "repositories.available is false",
                "marked with error")) {
            assertTrue(context.contains(expected), "get_troubleshooting_context 的描述缺少 " + expected + "：" + context);
        }
        String dictionary = toolNamed(tools, SCHEMA_TOOL).path("description").asText();
        for (String expected : List.of("targetKey", "readonly", "non-system schemas", "null for views", "never accepts caller SQL")) {
            assertTrue(dictionary.contains(expected), "describe_business_schema 的描述缺少 " + expected + "：" + dictionary);
        }
    }

    private McpRuntimeService runtimeWithAttachment(AttachmentEntity entity) {
        AttachmentService attachmentService = mock(AttachmentService.class);
        when(attachmentService.loadAsResource(entity.getId())).thenReturn(new AttachmentService.AttachmentResource(
                entity, new org.springframework.core.io.ByteArrayResource(
                entity.getFileContent() == null ? new byte[0] : entity.getFileContent())));
        return new McpRuntimeService(emptyResourceService(), new FakeIntakeService(), new FakeGitlabRepositoryService(),
                null, null, attachmentService, new AttachmentTextExtractionService(), null);
    }

    private AttachmentEntity attachment(String fileName, String contentType, byte[] content) {
        AttachmentEntity entity = new AttachmentEntity();
        entity.setId(5L);
        entity.setBizType(AttachmentService.INTAKE_ATTACHMENT);
        entity.setBizId(9L);
        entity.setFileName(fileName);
        entity.setContentType(contentType);
        entity.setFileSize((long) content.length);
        entity.setFileSha256("test-sha256");
        entity.setFileContent(content);
        return entity;
    }

    @Test
    void handleHttp_shouldNegotiateCurrentProtocolAndReturnInstructions() throws Exception {
        McpRuntimeService runtimeService = new McpRuntimeService(emptyResourceService(), new FakeIntakeService(), new FakeGitlabRepositoryService());

        McpRuntimeService.HttpResponse httpResponse = runtimeService.handleHttp("""
                {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{"name":"codex","version":"0.144.2"}}}
                """, null);
        JsonNode response = objectMapper.readTree(httpResponse.body());

        assertEquals(200, httpResponse.status());
        assertEquals("2025-11-25", response.at("/result/protocolVersion").asText());
        assertTrue(response.at("/result/instructions").asText().contains("数据库只允许只读 SQL"));
    }

    @Test
    void handleHttp_shouldAcceptInitializedNotificationWithoutResponseBody() {
        McpRuntimeService runtimeService = new McpRuntimeService(emptyResourceService(), new FakeIntakeService(), new FakeGitlabRepositoryService());

        McpRuntimeService.HttpResponse response = runtimeService.handleHttp("""
                {"jsonrpc":"2.0","method":"notifications/initialized","params":{}}
                """, "2025-11-25");

        assertEquals(202, response.status());
        assertNull(response.body());
    }

    @Test
    void handleHttp_shouldReturnJsonRpcErrorsForMalformedJsonAndUnsupportedProtocol() throws Exception {
        McpRuntimeService runtimeService = new McpRuntimeService(emptyResourceService(), new FakeIntakeService(), new FakeGitlabRepositoryService());

        McpRuntimeService.HttpResponse malformed = runtimeService.handleHttp("{", null);
        McpRuntimeService.HttpResponse unsupported = runtimeService.handleHttp("""
                {"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}
                """, "2024-11-05");
        McpRuntimeService.HttpResponse codexPreview = runtimeService.handleHttp("""
                {"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}
                """, "2026-07-28");

        assertEquals(400, malformed.status());
        assertEquals(-32700, objectMapper.readTree(malformed.body()).at("/error/code").asInt());
        assertEquals(400, unsupported.status());
        assertEquals(-32602, objectMapper.readTree(unsupported.body()).at("/error/code").asInt());
        assertEquals(200, codexPreview.status());
    }

    @Test
    void handle_shouldReturnUnknownToolAsProtocolError() throws Exception {
        McpRuntimeService runtimeService = new McpRuntimeService(emptyResourceService(), new FakeIntakeService(), new FakeGitlabRepositoryService());

        JsonNode response = runtimeService.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"unknown_tool","arguments":{}}}
                """));

        assertEquals(-32602, response.at("/error/code").asInt());
        assertTrue(response.at("/error/message").asText().contains("未知 MCP 工具"));
        assertTrue(response.at("/result").isMissingNode());
    }

    @Test
    void handle_shouldListTargetsFromCurrentWorkhubCatalog() throws Exception {
        McpResourceService resourceService = resourceService(new McpCatalogResponse(
                List.of(Map.of(
                        "code", "汇浦",
                        "name", "汇浦",
                        "gitlabGroupName", "ca-assets",
                        "involvedSystems", List.of("assets-saps"),
                        "globalSystems", List.of("authing"),
                        "enabled", true
                )),
                List.of(Map.of("code", "prod", "name", "prod", "production", true, "enabled", true)),
                List.of(databaseTarget("jiatai-hp-db-prod", "汇浦")),
                List.of(),
                Map.of("projectVaultPath", "/mnt/workhub/project-knowledge", "projectDocumentPath", "/workspace/workhub-server/docs"),
                Map.of(
                        "webApiUrl", "http://gitlab.example.com",
                        "sshHost", "git@gitlab.example.com",
                        "accessTokenConfigured", true
                )
        ));
        McpRuntimeService runtimeService = new McpRuntimeService(resourceService, new FakeIntakeService(), new FakeGitlabRepositoryService());

        JsonNode response = runtimeService.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"list_mcp_targets","arguments":{}}}
                """));

        assertEquals("2.0", response.path("jsonrpc").asText());
        assertEquals(1, response.path("id").asInt());
        String text = response.at("/result/content/0/text").asText();
        assertTrue(text.contains("jiatai-hp-db-prod"));
        assertTrue(text.contains("汇浦"));
        assertTrue(text.contains("ca-assets"));
        assertTrue(text.contains("projectVaultPath"));
        assertTrue(text.contains("accessTokenConfigured"));
    }

    @Test
    void handle_shouldReturnBusinessLineContextWithoutGitlabToken() throws Exception {
        McpResourceService resourceService = resourceService(new McpCatalogResponse(
                List.of(Map.of(
                        "code", "汇浦",
                        "name", "汇浦",
                        "gitlabGroupName", "ca-assets",
                        "involvedSystems", List.of("assets-saps", "assets-lease-admin"),
                        "globalSystems", List.of("authing"),
                        "enabled", true
                )),
                List.of(Map.of("code", "prod", "name", "prod", "production", true, "enabled", true)),
                List.of(databaseTarget("jiatai-hp-db-prod", "汇浦")),
                List.of(),
                Map.of("projectVaultPath", "/mnt/workhub/project-knowledge", "projectDocumentPath", "/workspace/workhub-server/docs"),
                Map.of(
                        "webApiUrl", "http://gitlab.example.com",
                        "sshHost", "git@gitlab.example.com",
                        "accessTokenConfigured", true
                )
        ));
        McpRuntimeService runtimeService = new McpRuntimeService(resourceService, new FakeIntakeService(), new FakeGitlabRepositoryService());

        JsonNode response = runtimeService.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"get_business_line_context","arguments":{"businessLine":"汇浦"}}}
                """));

        String text = response.at("/result/content/0/text").asText();
        assertTrue(text.contains("ca-assets"));
        assertTrue(text.contains("assets-saps"));
        assertTrue(text.contains("jiatai-hp-db-prod"));
        assertTrue(text.contains(objectMapper.writeValueAsString(cn.aslight.workhub.mcp.runtime.WorkhubPaths.repositories().resolve("ca-assets").toString())));
        assertTrue(text.contains("codeWorkspaceRoot"));
        assertTrue(text.contains("projectVaultPath"));
        assertTrue(text.contains("accessTokenConfigured"));
        assertTrue(!text.contains("businessLineRawRoot"));
        assertTrue(text.contains(objectMapper.writeValueAsString(cn.aslight.workhub.mcp.runtime.WorkhubPaths.repositories().resolve("engineering/agents-playbook/docs/业务线/汇浦").toString())));
        assertTrue(!text.contains("plain-gitlab-token"));
    }

    @Test
    void handle_shouldExposePublicResourceAndFeatureTagsInEveryBusinessLineContext() throws Exception {
        McpResourceService resourceService = resourceService(new McpCatalogResponse(
                List.of(Map.of(
                        "code", "BL000001",
                        "name", "保费分期",
                        "gitlabGroupName", "scf",
                        "involvedSystems", List.of("scf-order"),
                        "globalSystems", List.of(),
                        "enabled", true
                )),
                List.of(Map.of("code", "test", "name", "测试环境", "production", false, "enabled", true)),
                List.of(publicDatabaseTarget("public-test-db-zentao", "禅道")),
                List.of(),
                Map.of(),
                Map.of()
        ));
        McpRuntimeService runtimeService = new McpRuntimeService(
                resourceService,
                new FakeIntakeService(),
                new FakeGitlabRepositoryService()
        );

        JsonNode response = runtimeService.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":20,"method":"tools/call","params":{"name":"get_business_line_context","arguments":{"businessLine":"BL000001"}}}
                """));

        String text = response.at("/result/content/0/text").asText();
        assertTrue(text.contains("public-test-db-zentao"));
        assertTrue(text.contains("\"publicResource\" : true"));
        assertTrue(text.contains("\"featureTags\" : [ \"禅道\" ]"));
    }

    @Test
    void handle_shouldListIntakeToolsInHttpRuntime() throws Exception {
        McpRuntimeService runtimeService = new McpRuntimeService(emptyResourceService(), new FakeIntakeService(), new FakeGitlabRepositoryService());

        JsonNode response = runtimeService.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":3,"method":"tools/list","params":{}}
                """));

        String text = response.at("/result/tools").toString();
        assertTrue(text.contains("get_intake_detail"));
        assertTrue(text.contains("search_intakes"));
        assertTrue(text.contains("get_requirement_test_context"));
        assertTrue(text.contains("get_business_line_test_context"));
        assertTrue(text.contains("sync_gitlab_group_repositories"));
    }

    @Test
    void handle_shouldExposeAndCallPreferredControlledBusinessLogSearch() throws Exception {
        McpResourceService resourceService = resourceService(new McpCatalogResponse(
                List.of(Map.of(
                        "code", "BL000001",
                        "name", "保费分期",
                        "gitlabGroupName", "scf",
                        "involvedSystems", List.of("scf-payment"),
                        "globalSystems", List.of(),
                        "enabled", true
                )),
                List.of(Map.of("code", "prod", "name", "生产环境", "production", true, "enabled", true)),
                List.of(), List.of(), Map.of(), Map.of()));
        BusinessLogSearchService logSearchService = mock(BusinessLogSearchService.class);
        when(logSearchService.search(org.mockito.ArgumentMatchers.any())).thenReturn(new BusinessLogSearchResponse(
                "BL000001", "prod", List.of("scf-payment-*"), List.of("scf-payment"), List.of("INFO"),
                Instant.parse("2026-08-22T23:50:00Z"), Instant.parse("2026-08-23T00:00:00Z"),
                20, 0, false, true, List.of()));
        McpRuntimeService runtimeService = new McpRuntimeService(
                resourceService, new FakeIntakeService(), new FakeGitlabRepositoryService(), null, logSearchService);

        JsonNode listResponse = runtimeService.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}
                """));
        JsonNode callResponse = runtimeService.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"search_business_logs","arguments":{
                  "businessLine":"保费分期","environmentCode":"prod","serviceNames":"scf-payment,scf-saps",
                  "levels":"INFO,ERROR","from":"2026-08-22T23:50:00Z","to":"2026-08-23T00:00:00Z",
                  "phrase":"查询当日交易明细","limit":"20"
                }}}
                """));

        assertTrue(listResponse.at("/result/tools").toString().contains("search_business_logs"));
        assertTrue(callResponse.at("/result/content/0/text").asText().contains("BL000001"));
        verify(logSearchService).search(argThat(request ->
                "BL000001".equals(request.businessLineCode())
                        && request.serviceNames().equals(List.of("scf-payment", "scf-saps"))
                        && request.levels().equals(List.of("INFO", "ERROR"))
                        && request.limit() == 20));
    }

    @Test
    void wecomRobotTool_shouldExposeAndCallConfiguredSender() throws Exception {
        McpRuntimeService runtimeService = new McpRuntimeService(
                resourceService(new McpCatalogResponse(List.of(), List.of(), List.of(), List.of(), Map.of(), Map.of())),
                new FakeIntakeService(), new FakeGitlabRepositoryService());
        WecomRobotMessageSender sender = mock(WecomRobotMessageSender.class);
        when(sender.send("## 汇总")).thenReturn(new WecomRobotSendResult(true, 0, "ok"));
        runtimeService.setWecomRobotMessageSender(sender);

        JsonNode listResponse = runtimeService.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}
                """));
        JsonNode callResponse = runtimeService.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"send_wecom_robot_markdown","arguments":{"content":"## 汇总"}}}
                """));

        assertTrue(listResponse.at("/result/tools").toString().contains("send_wecom_robot_markdown"));
        JsonNode result = objectMapper.readTree(callResponse.at("/result/content/0/text").asText());
        assertTrue(result.at("/sent").asBoolean());
        assertEquals(0, result.at("/errcode").asInt());
        verify(sender).send("## 汇总");
    }

    @Test
    void wecomRobotTool_shouldRejectMissingContentAndStayHiddenWithoutSender() throws Exception {
        McpRuntimeService runtimeService = new McpRuntimeService(
                resourceService(new McpCatalogResponse(List.of(), List.of(), List.of(), List.of(), Map.of(), Map.of())),
                new FakeIntakeService(), new FakeGitlabRepositoryService());
        WecomRobotMessageSender sender = mock(WecomRobotMessageSender.class);
        runtimeService.setWecomRobotMessageSender(sender);

        JsonNode callResponse = runtimeService.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"send_wecom_robot_markdown","arguments":{}}}
                """));
        assertTrue(callResponse.at("/result/isError").asBoolean());
        assertTrue(callResponse.at("/result/content/0/text").asText().contains("content"));
        verifyNoInteractions(sender);

        McpRuntimeService bareRuntime = new McpRuntimeService(
                resourceService(new McpCatalogResponse(List.of(), List.of(), List.of(), List.of(), Map.of(), Map.of())),
                new FakeIntakeService(), new FakeGitlabRepositoryService());
        JsonNode bareTools = bareRuntime.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":4,"method":"tools/list","params":{}}
                """));
        assertFalse(bareTools.at("/result/tools").toString().contains("send_wecom_robot_markdown"));
    }

    @Test
    void handle_shouldReadIntakeDetailByIdWithoutRecordingViewHistory() throws Exception {
        FakeIntakeService intakeService = new FakeIntakeService();
        intakeService.detailResponse = new IntakeDetailResponse(
                88L,
                "UPLOAD",
                "需求管理",
                null,
                "张三",
                "李四",
                LocalDateTime.parse("2026-06-01T10:00:00"),
                "待澄清",
                "需求原始内容",
                structuredData(),
                List.of("workhub-server"),
                List.of(),
                List.of(),
                "已确认",
                "SUCCEEDED",
                null,
                LocalDateTime.parse("2026-06-01T10:05:00"),
                null,
                List.of(),
                List.of(),
                null,
                LocalDateTime.parse("2026-06-01T10:00:00"),
                LocalDateTime.parse("2026-06-01T10:05:00")
        );
        McpRuntimeService runtimeService = new McpRuntimeService(emptyResourceService(), intakeService, new FakeGitlabRepositoryService());

        JsonNode response = runtimeService.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"get_intake_detail","arguments":{"intakeId":"88"}}}
                """));

        String text = response.at("/result/content/0/text").asText();
        assertTrue(text.contains("\"id\" : 88"));
        assertTrue(text.contains("SP-20260601"));
        assertTrue(text.contains("新增 MCP 需求读取"));
        assertEquals(88L, intakeService.detailIntakeId);
        assertEquals(false, intakeService.detailRecordView);
    }

    @Test
    void handle_shouldSearchIntakesByApprovalCodeAndRequirementName() throws Exception {
        FakeIntakeService intakeService = new FakeIntakeService();
        intakeService.summaryResponses = List.of(summary(88L));
        McpRuntimeService runtimeService = new McpRuntimeService(emptyResourceService(), intakeService, new FakeGitlabRepositoryService());

        JsonNode response = runtimeService.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"search_intakes","arguments":{"approvalCode":"SP-20260601","requirementName":"MCP","limit":"5"}}}
                """));

        String text = response.at("/result/content/0/text").asText();
        assertTrue(text.contains("\"id\" : 88"));
        assertTrue(text.contains("SP-20260601"));
        assertTrue(text.contains("MCP 需求读取"));
        assertEquals("MCP", intakeService.searchRequirementName);
        assertEquals("SP-20260601", intakeService.searchApprovalCode);
    }

    @Test
    void handle_shouldRejectIntakeSearchWithoutCriteria() throws Exception {
        McpRuntimeService runtimeService = new McpRuntimeService(emptyResourceService(), new FakeIntakeService(), new FakeGitlabRepositoryService());

        JsonNode response = runtimeService.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":6,"method":"tools/call","params":{"name":"search_intakes","arguments":{}}}
                """));

        assertTrue(response.at("/result/isError").asBoolean());
        assertTrue(response.at("/result/content/0/text").asText()
                .contains("审批编号、需求名称或摘要关键词至少填写一个"));
    }

    // ---- REQ-47e72fa4：需求清单未命中审批编号时回退查企微审批同步表 ----

    private static final String WECOM_CODE = "2026121800011";
    private static final String NOT_IN_INTAKE_LIST = "需求清单未找到该审批编号";
    private static final String SYNCED_NOTE = McpWecomApprovalFallback.SYNCED_NOTE;
    private static final String PARTIAL_NOTE = McpWecomApprovalFallback.PARTIAL_NOTE;
    private static final String FAILED_NOTE = McpWecomApprovalFallback.FAILED_NOTE;
    private static final String PENDING_NOTE = McpWecomApprovalFallback.PENDING_NOTE;

    private static WecomApproval.Summary syncedSummary() {
        return new WecomApproval.Summary(WECOM_CODE, "DEVELOPMENT", "研发需求", 1766000000L, 3, "张三", false);
    }

    private static WecomApproval.Content syncedContent() {
        return new WecomApproval.Content("研发部",
                List.of(new IntakeStructuredField("需求名称", "对账优化"), new IntakeStructuredField("需求描述", "补一个对账任务")),
                List.of("同意"), List.of("流程事项"), List.of(
                        new WecomApproval.Attachment("需求说明.pdf", 501L, 2048L, "a".repeat(64), "SYNCED", null),
                        new WecomApproval.Attachment("原型图.zip", null, null, null, "FAILED", "企微附件不存在或已失效")));
    }

    /** 同步表里的一张单：概要加正文与附件，有一个附件没同步成功（v1.2、v1.3）。已驳回的单也读得到（v1.1 不看审批状态）。 */
    private WecomApproval.Synced syncedApproval() {
        return new WecomApproval.Synced(syncedSummary(), syncedContent(), WecomApproval.ContentStatus.PARTIAL);
    }

    /** 正文与附件都已同步的单。 */
    private WecomApproval.Synced fullySyncedApproval() {
        return new WecomApproval.Synced(syncedSummary(), new WecomApproval.Content("研发部", syncedContent().fields(),
                List.of("同意"), List.of("流程事项"), List.of(syncedContent().attachments().get(0))),
                WecomApproval.ContentStatus.SYNCED);
    }

    @Test
    void oversizedWecomMediaOnlyExposesTheNoticeAlongsideAvailableOriginals() throws Exception {
        var notice = new WecomApproval.Attachment("原件.zip", null, null, null, "OVERSIZED",
                "文件过大，未下载，请到企微审批原单查看（企微错误码 830002）");
        var content = new WecomApproval.Content("研发部", List.of(), List.of(), List.of(),
                List.of(syncedContent().attachments().getFirst(), notice));
        var approval = new WecomApproval.Synced(syncedSummary(), content, WecomApproval.ContentStatus.INCOMPLETE);
        var runtime = runtimeWithWecom(new FakeIntakeService(), wecomApprovals(approval), emptyResourceService());
        var detail = resultOf(callTool(runtime, "get_intake_detail", "{\"approvalCode\":\"" + WECOM_CODE + "\"}"));
        assertEquals("PARTIAL", detail.path("contentStatus").asText());
        assertEquals(501L, detail.at("/attachments/0/attachmentId").asLong());
        var skipped = detail.at("/attachments/1");
        assertEquals("OVERSIZED", skipped.path("status").asText());
        assertEquals(notice.note(), skipped.path("note").asText());
        assertEquals(notice.fileName(), skipped.path("fileName").asText());
        assertFalse(skipped.has("attachmentId") || skipped.has("fileSha256") || skipped.has("fileSize"));
    }

    /** 同步表里只有概要：加列之前同步的存量行还没补读。 */
    private WecomApproval.Synced summaryOnlyApproval() {
        return new WecomApproval.Synced(syncedSummary(), null, WecomApproval.ContentStatus.PENDING);
    }

    /** 企微审批读取用模拟服务：只查同步表，不调企微。 */
    private WecomApprovalService wecomApprovals(WecomApproval.Synced synced) {
        WecomApprovalService approvals = mock(WecomApprovalService.class);
        when(approvals.lookup(WECOM_CODE)).thenReturn(synced);
        return approvals;
    }

    private McpRuntimeService runtimeWithWecom(FakeIntakeService intakeService, WecomApprovalService approvals,
                                                McpResourceService resources) {
        McpRuntimeService runtime = new McpRuntimeService(resources, intakeService, new FakeGitlabRepositoryService());
        runtime.setWecomApprovalFallback(new McpWecomApprovalFallback(approvals));
        return runtime;
    }

    private IntakeDetailResponse intakeDetail(Long id) {
        return new IntakeDetailResponse(id, "UPLOAD", "需求管理", null, "张三", "李四",
                LocalDateTime.parse("2026-06-01T10:00:00"), "测试中", "需求原始内容", structuredData(),
                List.of("assets-saps"), List.of(), List.of(), "已确认", "SUCCEEDED", null,
                LocalDateTime.parse("2026-06-01T10:05:00"), null, List.of(), null,
                LocalDateTime.parse("2026-06-01T10:00:00"), LocalDateTime.parse("2026-06-01T10:05:00"));
    }

    private JsonNode callTool(McpRuntimeService runtime, String tool, String arguments) throws Exception {
        return runtime.handle(objectMapper.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                + "\"params\":{\"name\":\"" + tool + "\",\"arguments\":" + arguments + "}}"));
    }

    /** 成功调用的工具结果；失败时把错误文本带进断言信息。 */
    private JsonNode resultOf(JsonNode response) throws Exception {
        assertFalse(response.at("/result/isError").asBoolean(), response.at("/result/content/0/text").asText());
        return objectMapper.readTree(response.at("/result/content/0/text").asText());
    }

    private String errorTextOf(JsonNode response) {
        assertTrue(response.at("/result/isError").asBoolean(), response.at("/result/content/0/text").asText());
        return response.at("/result/content/0/text").asText();
    }

    /** 回退结果里的正文（v1.2、v1.3）：提单部门、表单字段、审批意见、流程备注、附件（已入库的给附件 ID）。 */
    private void assertSyncedContent(JsonNode item) {
        assertTrue(item.at("/contentSynced").asBoolean());
        assertEquals("PARTIAL", item.at("/contentStatus").asText());
        assertEquals("研发部", item.at("/department").asText());
        assertEquals(2, item.at("/fields").size());
        assertEquals("需求名称", item.at("/fields/0/label").asText());
        assertEquals("对账优化", item.at("/fields/0/value").asText());
        assertEquals("补一个对账任务", item.at("/fields/1/value").asText());
        assertEquals(1, item.at("/opinions").size());
        assertEquals("同意", item.at("/opinions/0").asText());
        assertEquals("流程事项", item.at("/comments/0").asText());
        // 附件给出附件 ID、大小、摘要与状态，调用方拿 attachmentId 去读正文或下原件；失败的附件说明原因
        JsonNode file = item.at("/attachments/0");
        assertEquals(501L, file.at("/attachmentId").asLong());
        assertEquals("需求说明.pdf", file.at("/fileName").asText());
        assertEquals(2048L, file.at("/fileSize").asLong());
        assertEquals("a".repeat(64), file.at("/fileSha256").asText());
        assertEquals("SYNCED", file.at("/status").asText());
        assertFalse(file.has("note"));
        JsonNode failed = item.at("/attachments/1");
        assertEquals("原型图.zip", failed.at("/fileName").asText());
        assertEquals("FAILED", failed.at("/status").asText());
        assertEquals("企微附件不存在或已失效", failed.at("/note").asText());
        assertFalse(failed.has("attachmentId"));
    }

    /** 正文与附件还没同步：只有概要，contentSynced=false，不给空数组冒充「没有内容」。 */
    private void assertSummaryOnly(JsonNode item) {
        assertFalse(item.at("/contentSynced").asBoolean());
        assertEquals("已驳回", item.at("/statusLabel").asText());
        for (String key : List.of("department", "fields", "opinions", "comments", "attachments")) {
            assertFalse(item.has(key), key);
        }
    }

    @Test
    void wecomFallback_keepsIntakeListResultsUntouchedAndSkipsNonWecomCodes() throws Exception {
        FakeIntakeService intakeService = new FakeIntakeService();
        intakeService.summaryResponses = List.of(summary(88L));
        intakeService.detailResponse = intakeDetail(88L);
        WecomApprovalService approvals = wecomApprovals(syncedApproval());
        McpRuntimeService runtime = runtimeWithWecom(intakeService, approvals, emptyResourceService());

        // 清单精确命中（忽略首尾空白与大小写）：返回与 intakeId 相同的需求详情，不带来源字段
        JsonNode byCode = resultOf(callTool(runtime, "get_intake_detail", "{\"approvalCode\":\" sp-20260601 \"}"));
        assertEquals(88L, byCode.at("/id").asLong());
        assertEquals(88L, intakeService.detailIntakeId);
        assertEquals(false, intakeService.detailRecordView);
        assertFalse(byCode.has("source"));

        // 清单有结果：search 与改动前一致
        JsonNode search = resultOf(callTool(runtime, "search_intakes", "{\"approvalCode\":\"SP-20260601\"}"));
        assertEquals(1, search.at("/count").asInt());
        assertEquals(88L, search.at("/items/0/id").asLong());
        assertFalse(search.has("source"));
        assertFalse(search.has("note"));

        // 清单零命中但编号不是企微单号：保持原结果，不查同步表
        intakeService.summaryResponses = List.of();
        JsonNode miss = resultOf(callTool(runtime, "search_intakes", "{\"approvalCode\":\"SP-404\"}"));
        assertEquals(0, miss.at("/count").asInt());
        assertEquals(0, miss.at("/items").size());
        assertFalse(miss.has("note"));
        JsonNode unresolved = resultOf(callTool(runtime, "get_requirement_test_context", "{\"approvalCode\":\"SP-404\"}"));
        assertEquals("NOT_FOUND", unresolved.at("/resolutionStatus").asText());
        assertFalse(unresolved.has("note"));
        assertEquals(NOT_IN_INTAKE_LIST + "：SP-404",
                errorTextOf(callTool(runtime, "get_intake_detail", "{\"approvalCode\":\"SP-404\"}")));
        verifyNoInteractions(approvals);
    }

    @Test
    void wecomFallback_isInactiveWhenNotWired() throws Exception {
        FakeIntakeService intakeService = new FakeIntakeService();
        McpRuntimeService runtime = new McpRuntimeService(emptyResourceService(), intakeService, new FakeGitlabRepositoryService());

        JsonNode search = resultOf(callTool(runtime, "search_intakes", "{\"approvalCode\":\"" + WECOM_CODE + "\"}"));
        assertEquals(0, search.at("/count").asInt());
        assertFalse(search.has("note"));
        JsonNode unresolved = resultOf(callTool(runtime, "get_requirement_test_context", "{\"approvalCode\":\"" + WECOM_CODE + "\"}"));
        assertEquals("NOT_FOUND", unresolved.at("/resolutionStatus").asText());
        assertFalse(unresolved.has("note"));
        assertEquals(NOT_IN_INTAKE_LIST + "：" + WECOM_CODE,
                errorTextOf(callTool(runtime, "get_intake_detail", "{\"approvalCode\":\"" + WECOM_CODE + "\"}")));
    }

    @Test
    void wecomFallback_doesNotQueryTheSyncTableForAnImportedApprovalWhoseCodeIsInTheIntakeList() throws Exception {
        // 已收录的企微审批：需求清单里的审批编号就是企微单号，三个工具都只返回清单结果
        FakeIntakeService intakeService = new FakeIntakeService();
        intakeService.summaryResponses = List.of(summary(88L, WECOM_CODE));
        intakeService.detailResponse = intakeDetail(88L);
        WecomApprovalService approvals = mock(WecomApprovalService.class);
        McpRuntimeService runtime = runtimeWithWecom(intakeService, approvals, emptyResourceService());

        JsonNode search = resultOf(callTool(runtime, "search_intakes", "{\"approvalCode\":\"" + WECOM_CODE + "\"}"));
        assertEquals(1, search.at("/count").asInt());
        assertEquals(88L, search.at("/items/0/id").asLong());
        assertFalse(search.has("source"));
        assertFalse(search.has("note"));
        assertEquals(88L, resultOf(callTool(runtime, "get_intake_detail", "{\"approvalCode\":\"" + WECOM_CODE + "\"}"))
                .at("/id").asLong());
        assertEquals("RESOLVED", resultOf(callTool(runtime, "get_requirement_test_context",
                "{\"approvalCode\":\"" + WECOM_CODE + "\"}")).at("/resolutionStatus").asText());
        verifyNoInteractions(approvals);
    }

    @Test
    void intakeDetail_requiresExactlyOneLocatorAndRejectsAmbiguousApprovalCodes() throws Exception {
        McpRuntimeService runtime = runtimeWithWecom(new FakeIntakeService(), wecomApprovals(syncedApproval()), emptyResourceService());
        for (String arguments : List.of("{}", "{\"intakeId\":\"88\",\"approvalCode\":\"SP-20260601\"}")) {
            assertEquals("intakeId 与 approvalCode 必须且只能填写一个",
                    errorTextOf(callTool(runtime, "get_intake_detail", arguments)));
        }

        FakeIntakeService ambiguous = new FakeIntakeService();
        ambiguous.summaryResponses = List.of(summary(88L), summary(89L));
        runtime = runtimeWithWecom(ambiguous, wecomApprovals(syncedApproval()), emptyResourceService());
        assertEquals("审批编号对应多个需求，请改用 intakeId：SP-20260601",
                errorTextOf(callTool(runtime, "get_intake_detail", "{\"approvalCode\":\"SP-20260601\"}")));
    }

    @Test
    void searchIntakes_fallsBackToTheSyncedApprovalWithContentAndExplainsWhenItIsMissing() throws Exception {
        WecomApprovalService approvals = wecomApprovals(syncedApproval());
        McpRuntimeService runtime = runtimeWithWecom(new FakeIntakeService(), approvals, emptyResourceService());

        // 需求名称、关键词不参与同步表匹配：仍然返回该编号的记录；已驳回的单照样给出
        JsonNode result = resultOf(callTool(runtime, "search_intakes",
                "{\"approvalCode\":\"" + WECOM_CODE + "\",\"keyword\":\"支付\",\"limit\":3}"));
        assertEquals(1, result.at("/count").asInt());
        assertEquals(3, result.at("/limit").asInt());
        assertEquals("WECOM_APPROVAL", result.at("/source").asText());
        JsonNode item = result.at("/items/0");
        assertEquals(WECOM_CODE, item.at("/approvalCode").asText());
        assertEquals("WECOM_APPROVAL", item.at("/source").asText());
        assertFalse(item.at("/inIntakeList").asBoolean());
        assertEquals("DEVELOPMENT", item.at("/templateType").asText());
        assertEquals("研发需求", item.at("/templateName").asText());
        assertEquals(1766000000L, item.at("/applyTime").asLong());
        assertEquals("2025/12/18 03:33:20", item.at("/appliedAt").asText());
        assertEquals(3, item.at("/status").asInt());
        assertEquals("已驳回", item.at("/statusLabel").asText());
        assertEquals("张三", item.at("/applicant").asText());
        assertSyncedContent(item);
        assertEquals(PARTIAL_NOTE, result.at("/note").asText());
        verify(approvals).lookup(WECOM_CODE);

        // 同步表里没有、或企微审批未启用：保持未命中，不报错，note 说明原因
        when(approvals.lookup(WECOM_CODE)).thenThrow(new IllegalArgumentException("企微审批同步记录中没有该审批编号"));
        JsonNode missing = resultOf(callTool(runtime, "search_intakes", "{\"approvalCode\":\"" + WECOM_CODE + "\"}"));
        assertEquals(0, missing.at("/count").asInt());
        assertEquals(0, missing.at("/items").size());
        assertFalse(missing.has("source"));
        assertEquals(NOT_IN_INTAKE_LIST + "；企微审批同步记录中没有该审批编号", missing.at("/note").asText());

        // 上一个桩会抛异常，再改桩要用 doThrow，否则设桩时先抛出旧异常
        org.mockito.Mockito.doThrow(new IllegalArgumentException("企微审批导入尚未启用，请联系管理员或切换到手工录入"))
                .when(approvals).lookup(WECOM_CODE);
        assertEquals(NOT_IN_INTAKE_LIST + "；企微审批导入尚未启用，请联系管理员或切换到手工录入",
                resultOf(callTool(runtime, "search_intakes", "{\"approvalCode\":\"" + WECOM_CODE + "\"}")).at("/note").asText());
    }

    @Test
    void intakeDetail_fallsBackToTheSyncedApprovalWithContentAndReportsWhyItDidNot() throws Exception {
        WecomApprovalService approvals = wecomApprovals(fullySyncedApproval());
        McpRuntimeService runtime = runtimeWithWecom(new FakeIntakeService(), approvals, emptyResourceService());

        // 概要加正文与附件；附件给附件 ID、大小、摘要与状态
        JsonNode result = resultOf(callTool(runtime, "get_intake_detail", "{\"approvalCode\":\"" + WECOM_CODE + "\"}"));
        assertEquals("WECOM_APPROVAL", result.at("/source").asText());
        assertFalse(result.at("/inIntakeList").asBoolean());
        assertEquals(WECOM_CODE, result.at("/approvalCode").asText());
        assertEquals("研发需求", result.at("/templateName").asText());
        assertEquals(3, result.at("/status").asInt());
        assertEquals("已驳回", result.at("/statusLabel").asText());
        assertEquals("张三", result.at("/applicant").asText());
        assertEquals("SYNCED", result.at("/contentStatus").asText());
        assertEquals(1, result.at("/attachments").size());
        assertEquals(501L, result.at("/attachments/0/attachmentId").asLong());
        assertEquals("需求说明.pdf", result.at("/attachments/0/fileName").asText());
        assertEquals(SYNCED_NOTE, result.at("/note").asText());
        assertTrue(result.at("/note").asText().contains("download_intake_attachment"));
        verify(approvals).lookup(WECOM_CODE);

        // 没有收录的状态取值：只给数字，不猜测显示名
        when(approvals.lookup(WECOM_CODE)).thenReturn(new WecomApproval.Synced(
                new WecomApproval.Summary(WECOM_CODE, "DEVELOPMENT", "研发需求", 1766000000L, 99, "张三", false), null,
                WecomApproval.ContentStatus.FAILED));
        JsonNode unknownStatus = resultOf(callTool(runtime, "get_intake_detail", "{\"approvalCode\":\"" + WECOM_CODE + "\"}"));
        assertEquals(99, unknownStatus.at("/status").asInt());
        assertTrue(unknownStatus.at("/statusLabel").isNull());
        assertFalse(unknownStatus.at("/contentSynced").asBoolean());
        assertFalse(unknownStatus.has("fields"), "解析失败的行没有正文");
        assertFalse(unknownStatus.has("attachments"));
        assertEquals("FAILED", unknownStatus.at("/contentStatus").asText());
        assertEquals(FAILED_NOTE, unknownStatus.at("/note").asText());

        when(approvals.lookup(WECOM_CODE)).thenThrow(new IllegalArgumentException("该审批单的审批模板未启用"));
        assertEquals(NOT_IN_INTAKE_LIST + "；该审批单的审批模板未启用",
                errorTextOf(callTool(runtime, "get_intake_detail", "{\"approvalCode\":\"" + WECOM_CODE + "\"}")));
    }

    /** 正文与附件还没同步到同步表时，三个工具都只给概要并如实说明（v1.2、v1.3）。 */
    @Test
    void wecomFallback_reportsWhenTheContentIsNotSyncedYet() throws Exception {
        McpRuntimeService runtime = runtimeWithWecom(new FakeIntakeService(), wecomApprovals(summaryOnlyApproval()),
                emptyResourceService());
        String code = "{\"approvalCode\":\"" + WECOM_CODE + "\"}";

        JsonNode item = resultOf(callTool(runtime, "search_intakes", code)).at("/items/0");
        assertSummaryOnly(item);
        assertEquals("PENDING", item.at("/contentStatus").asText());
        assertEquals(PENDING_NOTE, resultOf(callTool(runtime, "search_intakes", code)).at("/note").asText());
        JsonNode detail = resultOf(callTool(runtime, "get_intake_detail", code));
        assertSummaryOnly(detail);
        assertEquals(PENDING_NOTE, detail.at("/note").asText());
        JsonNode context = resultOf(callTool(runtime, "get_requirement_test_context", code));
        assertEquals("RESOLVED_WECOM_APPROVAL", context.at("/resolutionStatus").asText());
        assertSummaryOnly(context.at("/requirement"));
        assertEquals(PENDING_NOTE, context.at("/note").asText());
    }

    @Test
    void requirementTestContext_resolvesASyncedApprovalWithoutTestContextUnlessBusinessLineIsGiven() throws Exception {
        McpResourceService resources = resourceService(new McpCatalogResponse(
                List.of(Map.of(
                        "code", "BL000007",
                        "name", "汇浦",
                        "gitlabGroupName", "ca-assets",
                        "involvedSystems", List.of("assets-saps"),
                        "globalSystems", List.of("authing"),
                        "enabled", true
                )),
                List.of(Map.of("code", "test", "name", "测试环境", "production", false, "enabled", true)),
                List.of(), List.of(), Map.of(), Map.of()));
        WecomApprovalService approvals = wecomApprovals(syncedApproval());
        McpRuntimeService runtime = runtimeWithWecom(new FakeIntakeService(), approvals, resources);

        JsonNode result = resultOf(callTool(runtime, "get_requirement_test_context", "{\"approvalCode\":\"" + WECOM_CODE + "\"}"));
        assertEquals("RESOLVED_WECOM_APPROVAL", result.at("/resolutionStatus").asText());
        assertEquals("WECOM_APPROVAL", result.at("/source").asText());
        assertFalse(result.at("/inIntakeList").asBoolean());
        assertEquals(WECOM_CODE, result.at("/requirement/approvalCode").asText());
        assertEquals("已驳回", result.at("/requirement/statusLabel").asText());
        assertSyncedContent(result.at("/requirement"));
        assertTrue(result.at("/testContext").isNull());
        assertFalse(result.at("/requirement").has("note"));
        assertEquals(PARTIAL_NOTE, result.at("/note").asText());

        // 指定了业务线：按该业务线给出测试上下文
        JsonNode withLine = resultOf(callTool(runtime, "get_requirement_test_context",
                "{\"approvalCode\":\"" + WECOM_CODE + "\",\"businessLine\":\"BL000007\"}"));
        assertEquals("RESOLVED_WECOM_APPROVAL", withLine.at("/resolutionStatus").asText());
        assertEquals("FOUND", withLine.at("/testContext/businessLineLookupStatus").asText());
        assertEquals("BL000007", withLine.at("/testContext/businessLine/code").asText());

        // 同步表里没有：保持 NOT_FOUND 并说明原因；一次调用只查一次同步表
        when(approvals.lookup(WECOM_CODE)).thenThrow(new IllegalArgumentException("企微审批同步记录中没有该审批编号"));
        JsonNode unresolved = resultOf(callTool(runtime, "get_requirement_test_context", "{\"approvalCode\":\"" + WECOM_CODE + "\"}"));
        assertEquals("NOT_FOUND", unresolved.at("/resolutionStatus").asText());
        assertEquals(0, unresolved.at("/count").asInt());
        assertEquals(NOT_IN_INTAKE_LIST + "；企微审批同步记录中没有该审批编号", unresolved.at("/note").asText());
        verify(approvals, org.mockito.Mockito.times(3)).lookup(WECOM_CODE);
    }

    @Test
    void requirementTestContext_doesNotFallBackWhenIntakeListHasNearMatches() throws Exception {
        FakeIntakeService intakeService = new FakeIntakeService();
        intakeService.summaryResponses = List.of(summary(88L), summary(89L));
        WecomApprovalService approvals = wecomApprovals(syncedApproval());
        McpRuntimeService runtime = runtimeWithWecom(intakeService, approvals, emptyResourceService());

        JsonNode result = resultOf(callTool(runtime, "get_requirement_test_context", "{\"approvalCode\":\"SP-202606\"}"));
        assertEquals("AMBIGUOUS", result.at("/resolutionStatus").asText());
        assertEquals(2, result.at("/count").asInt());
        assertFalse(result.has("note"));
        verifyNoInteractions(approvals);
    }

    @Test
    void intakeDetailSchema_offersApprovalCodeAsAnAlternativeToTheOptionalIntakeId() throws Exception {
        JsonNode tools = legacyRuntime().handle(objectMapper.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"))
                .at("/result/tools");

        JsonNode detail = toolNamed(tools, "get_intake_detail");
        assertEquals(0, detail.at("/inputSchema/required").size());
        assertEquals("integer", detail.at("/inputSchema/properties/intakeId/type").asText());
        assertEquals(1, detail.at("/inputSchema/properties/intakeId/minimum").asInt());
        assertEquals("string", detail.at("/inputSchema/properties/approvalCode/type").asText());
        assertTrue(detail.at("/description").asText().contains("source=WECOM_APPROVAL"));
        assertTrue(detail.at("/description").asText().contains("synced WeCom approval records"));
        assertTrue(toolNamed(tools, "search_intakes").at("/description").asText().contains("synced WeCom approval records"));
        assertTrue(toolNamed(tools, "get_requirement_test_context").at("/description").asText()
                .contains("RESOLVED_WECOM_APPROVAL"));
    }

    @Test
    void handle_shouldResolveRequirementTestContextFromRequirementAndCatalog() throws Exception {
        McpResourceService resourceService = resourceService(new McpCatalogResponse(
                List.of(Map.of(
                        "code", "BL000007",
                        "name", "汇浦",
                        "gitlabGroupName", "ca-assets",
                        "involvedSystems", List.of("assets-saps"),
                        "globalSystems", List.of("authing"),
                        "enabled", true
                )),
                List.of(Map.of("code", "test", "name", "测试环境", "production", false, "enabled", true)),
                List.of(
                        databaseTarget("jiatai-hp-db-test", "BL000007", "test", "assets-saps"),
                        databaseTarget("unrelated-db-test", "BL000007", "test", "assets-admin")
                ),
                List.of(serverTarget("jiatai-hp-server-test", "BL000007", "test", "assets-saps")),
                Map.of("projectVaultPath", "/mnt/workhub/project-knowledge", "projectDocumentPath", "/workspace/workhub-server/docs"),
                Map.of(
                        "webApiUrl", "http://gitlab.example.com",
                        "sshHost", "git@gitlab.example.com",
                        "accessTokenConfigured", true
                )
        ));
        FakeIntakeService intakeService = new FakeIntakeService();
        intakeService.summaryResponses = List.of(summary(88L));
        intakeService.detailResponse = new IntakeDetailResponse(
                88L,
                "UPLOAD",
                "需求管理",
                null,
                "张三",
                "李四",
                LocalDateTime.parse("2026-06-01T10:00:00"),
                "测试中",
                "需求原始内容",
                structuredData(),
                List.of("assets-saps"),
                List.of(),
                List.of(),
                "已确认",
                "SUCCEEDED",
                null,
                LocalDateTime.parse("2026-06-01T10:05:00"),
                null,
                List.of(),
                List.of(),
                null,
                LocalDateTime.parse("2026-06-01T10:00:00"),
                LocalDateTime.parse("2026-06-01T10:05:00")
        );
        BusinessLineAccessConfigMapper accessConfigMapper = new FakeBusinessLineAccessConfigMapper(List.of(
                accessConfig("BL000007", "test", "OPERATIONS", "运营端",
                        "https://ops.example.test", null, true)
        ));
        McpRuntimeService runtimeService = new McpRuntimeService(
                resourceService,
                intakeService,
                new FakeGitlabRepositoryService(),
                accessConfigMapper
        );

        JsonNode response = runtimeService.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":8,"method":"tools/call","params":{"name":"get_requirement_test_context","arguments":{"approvalCode":"SP-20260601","environmentCode":"test"}}}
                """));

        String text = response.at("/result/content/0/text").asText();
        assertTrue(text.contains("\"resolutionStatus\" : \"RESOLVED\""));
        assertTrue(text.contains("\"developmentBranchName\" : \"feature/demo\""));
        assertTrue(text.contains("\"code\" : \"BL000007\""));
        assertTrue(text.contains("\"jiatai-hp-db-test\""));
        assertTrue(!text.contains("unrelated-db-test"));
        assertTrue(text.contains("\"jiatai-hp-server-test\""));
        assertTrue(text.contains("\"profiles\" : [ \"readonly\" ]"));
        assertTrue(text.contains("\"profiles\" : [ \"diagnostic\" ]"));
        assertTrue(text.contains(objectMapper.writeValueAsString(cn.aslight.workhub.mcp.runtime.WorkhubPaths.repositories().resolve("ca-assets").toString())));
        assertTrue(text.contains("\"accessEndpoints\""));
        assertTrue(text.contains("\"effectiveUrl\" : \"https://ops.example.test\""));
        assertTrue(!text.contains("plain-gitlab-token"));
        assertEquals(88L, intakeService.detailIntakeId);
        assertEquals(false, intakeService.detailRecordView);
    }

    @Test
    void handle_shouldReturnEnabledAccessEndpointsForRequestedEnvironment() throws Exception {
        McpResourceService resourceService = resourceService(new McpCatalogResponse(
                List.of(Map.of(
                        "code", "BL000009",
                        "name", "创新保理",
                        "gitlabGroupName", "ca-assets",
                        "involvedSystems", List.of("assets-saps"),
                        "globalSystems", List.of(),
                        "enabled", true
                )),
                List.of(
                        Map.of("code", "test", "name", "测试环境", "production", false, "enabled", true),
                        Map.of("code", "prod", "name", "生产环境", "production", true, "enabled", true)
                ),
                List.of(),
                List.of(),
                Map.of(),
                Map.of()
        ));
        BusinessLineAccessConfigMapper accessConfigMapper = new FakeBusinessLineAccessConfigMapper(List.of(
                accessConfig("BL000009", "test", "OPERATIONS", "运营端", "https://ops.example.test", null, true),
                accessConfig("BL000009", "test", "GATEWAY", "统一网关", "https://gateway.example.test/", "/asset-api", true),
                accessConfig("BL000009", "prod", "GATEWAY", "生产网关", "https://gateway.example.com", "/asset-api", true),
                accessConfig("BL000009", "test", "CLIENT", "停用客户端", "https://disabled.example.test", null, false)
        ));
        McpRuntimeService runtimeService = new McpRuntimeService(
                resourceService,
                new FakeIntakeService(),
                new FakeGitlabRepositoryService(),
                accessConfigMapper
        );

        JsonNode testResponse = runtimeService.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":9,"method":"tools/call","params":{"name":"get_business_line_test_context","arguments":{"businessLine":"BL000009","environmentCode":"test"}}}
                """));
        JsonNode testContext = objectMapper.readTree(testResponse.at("/result/content/0/text").asText())
                .path("testContext");

        assertEquals(2, testContext.path("accessEndpoints").size());
        assertEquals("https://ops.example.test",
                testContext.at("/accessEndpoints/0/effectiveUrl").asText());
        assertEquals("/asset-api", testContext.at("/accessEndpoints/1/pathPrefix").asText());
        assertEquals("https://gateway.example.test/asset-api",
                testContext.at("/accessEndpoints/1/effectiveUrl").asText());
        assertTrue(testContext.path("accessEndpoints").toString().contains("OPERATIONS"));
        assertTrue(!testContext.path("accessEndpoints").toString().contains("生产网关"));
        assertTrue(!testContext.path("accessEndpoints").toString().contains("停用客户端"));

        JsonNode generalResponse = runtimeService.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":10,"method":"tools/call","params":{"name":"get_business_line_context","arguments":{"businessLine":"BL000009"}}}
                """));
        JsonNode generalContext = objectMapper.readTree(generalResponse.at("/result/content/0/text").asText());
        assertEquals(3, generalContext.path("accessEndpoints").size());
        assertTrue(generalContext.path("accessEndpoints").toString().contains("生产网关"));
    }

    @Test
    void handle_shouldReturnDecryptedLoginCredentialForConfiguredAccessEndpoints() throws Exception {
        McpResourceService resourceService = resourceService(new McpCatalogResponse(
                List.of(Map.of("code", "BL000009", "name", "创新保理")),
                List.of(Map.of("code", "test", "name", "测试环境", "production", false, "enabled", true)),
                List.of(),
                List.of(),
                Map.of(),
                Map.of()
        ));
        McpCryptoService cryptoService = new McpCryptoService(new McpProperties());
        BusinessLineAccessConfigEntity withCredential = accessConfig("BL000009", "test", "OPERATIONS", "运营端",
                "https://ops.example.test", null, true);
        withCredential.setLoginUsername("ops.user");
        withCredential.setLoginPasswordEncrypted(cryptoService.encrypt("ops-secret"));
        BusinessLineAccessConfigEntity withoutCredential = accessConfig("BL000009", "test", "GATEWAY", "统一网关",
                "https://gateway.example.test", "/asset-api", true);
        McpRuntimeService runtimeService = new McpRuntimeService(
                resourceService,
                new FakeIntakeService(),
                new FakeGitlabRepositoryService(),
                new FakeBusinessLineAccessConfigMapper(List.of(withCredential, withoutCredential)),
                null,
                null,
                null,
                cryptoService
        );

        JsonNode response = runtimeService.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":11,"method":"tools/call","params":{"name":"get_business_line_test_context","arguments":{"businessLine":"BL000009","environmentCode":"test"}}}
                """));
        JsonNode accessEndpoints = objectMapper.readTree(response.at("/result/content/0/text").asText())
                .path("testContext")
                .path("accessEndpoints");

        assertEquals("ops.user", accessEndpoints.at("/0/loginUsername").asText());
        assertEquals("ops-secret", accessEndpoints.at("/0/loginPassword").asText());
        assertTrue(!accessEndpoints.get(1).has("loginUsername"));
        assertTrue(!accessEndpoints.get(1).has("loginPassword"));
    }

    @Test
    void handle_shouldReturnDecryptedLoginCredentialForEveryEnvironment() throws Exception {
        McpResourceService resourceService = resourceService(new McpCatalogResponse(
                List.of(Map.of("code", "BL000009", "name", "创新保理")),
                List.of(
                        Map.of("code", "test", "name", "测试环境", "production", false, "enabled", true),
                        Map.of("code", "prod", "name", "生产环境", "production", true, "enabled", true)
                ),
                List.of(),
                List.of(),
                Map.of(),
                Map.of()
        ));
        McpCryptoService cryptoService = new McpCryptoService(new McpProperties());
        BusinessLineAccessConfigEntity production = accessConfig("BL000009", "prod", "OPERATIONS", "运营端",
                "https://ops.example.com", null, true);
        production.setLoginUsername("ops.user");
        production.setLoginPasswordEncrypted(cryptoService.encrypt("prod-secret"));
        // SIT 没有数据库或服务器资源，不会出现在目录环境里，返回不依赖目录
        BusinessLineAccessConfigEntity sit = accessConfig("BL000009", "sit", "OPERATIONS", "运营端",
                "https://ops-sit.example.test", null, true);
        sit.setLoginUsername("sit.user");
        sit.setLoginPasswordEncrypted(cryptoService.encrypt("sit-secret"));
        McpRuntimeService runtimeService = new McpRuntimeService(
                resourceService,
                new FakeIntakeService(),
                new FakeGitlabRepositoryService(),
                new FakeBusinessLineAccessConfigMapper(List.of(production, sit)),
                null,
                null,
                null,
                cryptoService
        );

        JsonNode response = runtimeService.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":12,"method":"tools/call","params":{"name":"get_business_line_context","arguments":{"businessLine":"BL000009"}}}
                """));
        JsonNode accessEndpoints = objectMapper.readTree(response.at("/result/content/0/text").asText())
                .path("accessEndpoints");

        assertTrue(accessEndpoints.at("/0/loginPasswordConfigured").asBoolean());
        assertEquals("ops.user", accessEndpoints.at("/0/loginUsername").asText());
        assertEquals("prod-secret", accessEndpoints.at("/0/loginPassword").asText());
        assertEquals("sit.user", accessEndpoints.at("/1/loginUsername").asText());
        assertEquals("sit-secret", accessEndpoints.at("/1/loginPassword").asText());
    }

    @Test
    void handle_shouldSyncGitlabGroupRepositoriesByBusinessLineWithoutReturningToken() throws Exception {
        FakeGitlabRepositoryService gitlabRepositoryService = new FakeGitlabRepositoryService();
        McpRuntimeService runtimeService = new McpRuntimeService(emptyResourceService(), new FakeIntakeService(), gitlabRepositoryService);

        JsonNode response = runtimeService.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":7,"method":"tools/call","params":{"name":"sync_gitlab_group_repositories","arguments":{"businessLine":"汇浦"}}}
                """));

        String text = response.at("/result/content/0/text").asText();
        assertEquals("汇浦", gitlabRepositoryService.syncedBusinessLine);
        assertTrue(text.contains("\"gitlabGroupName\" : \"ca-assets\""));
        assertTrue(text.contains("\"repositoryCount\" : 1"));
        // 路径分隔符随平台（Windows 反斜杠经 JSON 转义），按 Path.toString 口径断言
        String localPath = java.nio.file.Path.of("/Users/aslight/IDEAWorkspace/ca-assets/assets-saps").toString();
        assertTrue(text.contains(localPath) || text.contains(localPath.replace("\\", "\\\\")), text);
        assertTrue(!text.contains("plain-gitlab-token"));
    }

    private Map<String, Object> databaseTarget(String key, String businessLine) {
        return databaseTarget(key, businessLine, "prod");
    }

    private Map<String, Object> databaseTarget(String key, String businessLine, String environmentCode) {
        return databaseTarget(key, businessLine, environmentCode, null);
    }

    private Map<String, Object> databaseTarget(String key,
                                               String businessLine,
                                               String environmentCode,
                                               String systemName) {
        Map<String, Object> target = new java.util.LinkedHashMap<>();
        target.put("key", key);
        target.put("businessLineCode", businessLine);
        target.put("businessLineCodes", List.of(businessLine));
        target.put("environmentCode", environmentCode);
        target.put("name", businessLine + "-生产库");
        if (systemName != null) {
            target.put("systemName", systemName);
            target.put("systemNames", List.of(systemName));
        }
        target.put("host", "127.0.0.1");
        target.put("port", 3306);
        target.put("username", "readonly");
        target.put("password", "secret");
        target.put("profiles", List.of(Map.of(
                        "key", "readonly",
                        "maxRows", 100,
                        "queryTimeoutSeconds", 10,
                        "maxResultBytes", 65536
                )));
        return target;
    }

    private Map<String, Object> publicDatabaseTarget(String key, String featureTag) {
        Map<String, Object> target = databaseTarget(key, "", "test", null);
        target.put("publicResource", true);
        target.put("featureTags", List.of(featureTag));
        target.put("businessLineCode", "");
        target.put("businessLineCodes", List.of());
        target.put("name", featureTag + "公共数据库");
        return target;
    }

    private Map<String, Object> serverTarget(String key, String businessLine, String environmentCode, String systemName) {
        Map<String, Object> target = new java.util.LinkedHashMap<>();
        target.put("key", key);
        target.put("businessLineCode", businessLine);
        target.put("businessLineCodes", List.of(businessLine));
        target.put("environmentCode", environmentCode);
        target.put("name", businessLine + "-测试服务");
        target.put("systemName", systemName);
        target.put("systemNames", List.of(systemName));
        target.put("host", "127.0.0.1");
        target.put("port", 22);
        target.put("username", "ops");
        target.put("password", "secret");
        target.put("allowedServices", List.of(systemName));
        target.put("allowedLogPaths", List.of("/data/logs/" + systemName + "/app.log"));
        target.put("profiles", List.of(Map.of(
                "key", "diagnostic",
                "maxOutputLines", 500,
                "timeoutSeconds", 10
        )));
        return target;
    }

    private BusinessLineAccessConfigEntity accessConfig(String businessLineCode,
                                                        String environmentCode,
                                                        String endpointType,
                                                        String endpointName,
                                                        String endpointUrl,
                                                        String pathPrefix,
                                                        boolean enabled) {
        BusinessLineAccessConfigEntity entity = new BusinessLineAccessConfigEntity();
        entity.setBusinessLineCode(businessLineCode);
        entity.setEnvironmentCode(environmentCode);
        entity.setEndpointType(endpointType);
        entity.setEndpointName(endpointName);
        entity.setEndpointUrl(endpointUrl);
        entity.setPathPrefix(pathPrefix);
        entity.setEnabled(enabled);
        return entity;
    }

    private McpResourceService emptyResourceService() {
        return resourceService(new McpCatalogResponse(
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                Map.of(),
                Map.of()
        ));
    }

    private McpResourceService resourceService(McpCatalogResponse catalog) {
        return new FakeMcpResourceService(catalog);
    }

    private IntakeSummaryResponse summary(Long id) {
        return summary(id, "SP-20260601");
    }

    private IntakeSummaryResponse summary(Long id, String approvalCode) {
        return new IntakeSummaryResponse(
                id,
                "UPLOAD",
                "需求管理",
                "张三",
                "李四",
                LocalDateTime.parse("2026-06-01T10:00:00"),
                "待澄清",
                "张三",
                approvalCode,
                "2026-06-01",
                "研发需求",
                "高",
                "feature/mcp",
                null,
                "摘要",
                "研发部",
                "MCP 需求读取",
                "让 MCP 支持需求内容读取",
                "汇浦",
                "BL000007",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                "WorkHub",
                List.of("workhub-server"),
                "SUCCEEDED",
                "已确认",
                null,
                null,
                0L
        );
    }

    private IntakeStructuredData structuredData() {
        return new IntakeStructuredData(
                "需求审批",
                "审批标题",
                "张三",
                "李四",
                "SP-20260601",
                "2026-06-01",
                "研发需求",
                "feature/demo",
                null,
                "摘要",
                "新增 MCP 需求读取",
                "让 MCP 读取需求详情",
                "研发部",
                "汇浦",
                "BL000007",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                "WorkHub",
                List.of(),
                List.of(),
                null
        );
    }

    private static class FakeMcpResourceService extends McpResourceService {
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

    private static class FakeBusinessLineAccessConfigMapper implements BusinessLineAccessConfigMapper {
        private final List<BusinessLineAccessConfigEntity> configs;

        private FakeBusinessLineAccessConfigMapper(List<BusinessLineAccessConfigEntity> configs) {
            this.configs = configs;
        }

        @Override
        public List<BusinessLineAccessConfigEntity> findByBusinessLineCodes(List<String> businessLineCodes) {
            return configs.stream()
                    .filter(config -> businessLineCodes.contains(config.getBusinessLineCode()))
                    .toList();
        }

        @Override
        public int deleteByBusinessLineCode(String businessLineCode) {
            throw new UnsupportedOperationException("测试只读 Mapper 不支持删除");
        }

        @Override
        public int insert(BusinessLineAccessConfigEntity entity) {
            throw new UnsupportedOperationException("测试只读 Mapper 不支持新增");
        }
    }

    private class FakeIntakeService extends IntakeService {
        private IntakeDetailResponse detailResponse;
        private List<IntakeSummaryResponse> summaryResponses = List.of();
        private Long detailIntakeId;
        private boolean detailRecordView;
        private String searchRequirementName;
        private String searchApprovalCode;

        FakeIntakeService() {
            super(null, null, null, null, null, null, null, null, null, null);
        }

        @Override
        public IntakeDetailResponse detail(Long id, String operatorUserName, boolean recordView) {
            this.detailIntakeId = id;
            this.detailRecordView = recordView;
            return detailResponse;
        }

        @Override
        public List<IntakeSummaryResponse> search(String approvalCode, String requirementName, String keyword, int limit) {
            this.searchRequirementName = requirementName;
            this.searchApprovalCode = approvalCode;
            return summaryResponses;
        }
    }

    private static class FakeGitlabRepositoryService extends GitlabRepositoryService {
        private String syncedBusinessLine;

        FakeGitlabRepositoryService() {
            super(null, null, null);
        }

        @Override
        public GitlabRepositoryBundle resolveAndFetchGroup(String businessLine) {
            this.syncedBusinessLine = businessLine;
            return new GitlabRepositoryBundle(
                    "ca-assets",
                    Path.of("/Users/aslight/IDEAWorkspace/ca-assets"),
                    List.of(new GitlabRepository(
                            "https://gitlab.example.com/ca-assets/assets-saps.git",
                            Path.of("/Users/aslight/IDEAWorkspace/ca-assets/assets-saps")
                    ))
            );
        }
    }

    @org.junit.jupiter.api.io.TempDir
    java.nio.file.Path auditDir;

    @Test
    void handle_shouldExposeAndCallIntegrationQueryTools() throws Exception {
        var zentaoClient = org.mockito.Mockito.mock(cn.aslight.workhub.service.intake.ZentaoClient.class);
        var jenkinsPolicy = org.mockito.Mockito.mock(cn.aslight.workhub.service.agent.AgentJenkinsPolicy.class);
        var jenkinsClient = org.mockito.Mockito.mock(cn.aslight.workhub.service.agent.AgentJenkinsClient.class);
        var sysConfig = org.mockito.Mockito.mock(cn.aslight.workhub.service.system.SysConfigService.class);
        var auditLogger = new cn.aslight.workhub.mcp.audit.McpAuditLogger(new ObjectMapper(), auditDir.resolve("audit.jsonl"));
        var queryService = new cn.aslight.workhub.service.system.IntegrationQueryService(
                zentaoClient, jenkinsPolicy, jenkinsClient, sysConfig, auditLogger);
        McpRuntimeService runtime = new McpRuntimeService(emptyResourceService(), new FakeIntakeService(), new FakeGitlabRepositoryService());
        runtime.setIntegrationQueryService(queryService);

        JsonNode tools = runtime.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":1,"method":"tools/list"}
                """)).at("/result/tools");
        for (String name : List.of("search_zentao_bugs", "get_zentao_bug", "get_zentao_story", "get_zentao_task",
                "get_zentao_execution", "list_jenkins_jobs", "get_jenkins_job", "get_jenkins_build", "get_jenkins_build_log")) {
            assertTrue(tools.toString().contains("\"" + name + "\""), "缺少工具：" + name);
        }

        when(zentaoClient.searchBugs(59L, null, "登录", 20)).thenReturn(List.of(new tools.jackson.databind.ObjectMapper()
                .readTree("{\"id\":101,\"title\":\"登录失败\",\"product\":59}")));
        JsonNode response = runtime.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"search_zentao_bugs","arguments":{"productId":"59","keyword":"登录"}}}
                """));
        JsonNode result = objectMapper.readTree(response.at("/result/content/0/text").asText());
        assertEquals(1, result.at("/count").asInt());
        assertEquals("101", result.at("/bugs/0/id").asText());

        JsonNode rejected = runtime.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"search_zentao_bugs","arguments":{"limit":"0"}}}
                """));
        assertTrue(rejected.at("/result/isError").asBoolean());
        assertTrue(rejected.at("/result/content/0/text").asText().contains("正整数"));
    }

    @Test
    void handle_shouldNotExposeIntegrationQueryToolsWithoutService() throws Exception {
        McpRuntimeService runtime = new McpRuntimeService(emptyResourceService(), new FakeIntakeService(), new FakeGitlabRepositoryService());
        JsonNode tools = runtime.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":1,"method":"tools/list"}
                """)).at("/result/tools");
        assertTrue(!tools.toString().contains("search_zentao_bugs"));
        assertTrue(!tools.toString().contains("get_jenkins_build_log"));
    }

    @Test
    void externalCaller_keepsJenkinsFullNameAsJobPathWhileOtherTextStaysMasked() throws Exception {
        var jackson = new tools.jackson.databind.ObjectMapper();
        var jenkinsPolicy = mock(cn.aslight.workhub.service.agent.AgentJenkinsPolicy.class);
        when(jenkinsPolicy.current()).thenReturn(new cn.aslight.workhub.service.agent.AgentJenkinsPolicy.Policy(
                List.of(new cn.aslight.workhub.service.agent.AgentJenkinsPolicy.Instance(
                        "jenkins", "Jenkins", "http://jenkins.test", "admin", "agent.jenkins", "token", true)), List.of()));
        var jenkinsClient = mock(cn.aslight.workhub.service.agent.AgentJenkinsClient.class);
        when(jenkinsClient.listJobs(any(), any(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(jackson.readTree("""
                {"jobs":[{"_class":"WorkflowJob","fullName":"code-review-front-marketing","name":"code-review-front-marketing",
                  "description":"联系 13800138000","lastBuild":{"number":3,"result":"SUCCESS"}}]}
                """));
        when(jenkinsClient.jobDetail(any())).thenReturn(jackson.readTree(
                "{\"fullName\":\"folder/demo-job\",\"name\":\"demo-job\",\"description\":\"负责人 13800138000\"}"));
        when(jenkinsClient.testJobDefinition(any())).thenReturn(jackson.readTree("{}"));
        var auditLogger = new cn.aslight.workhub.mcp.audit.McpAuditLogger(new ObjectMapper(), auditDir.resolve("jenkins-audit.jsonl"));
        var sysConfig = mock(cn.aslight.workhub.service.system.SysConfigService.class);
        when(sysConfig.requireSecretValue("agent.jenkins", "token")).thenReturn("secret");
        var queryService = new cn.aslight.workhub.service.system.IntegrationQueryService(
                mock(cn.aslight.workhub.service.intake.ZentaoClient.class), jenkinsPolicy, jenkinsClient,
                sysConfig, auditLogger);
        McpRuntimeService runtime = new McpRuntimeService(emptyResourceService(), new FakeIntakeService(), new FakeGitlabRepositoryService());
        runtime.setIntegrationQueryService(queryService);
        var governance = mock(McpGovernanceConfigService.class);
        var config = new McpGovernanceConfigEntity();
        config.setExternalMcpEnabled(true);
        when(governance.getEntity()).thenReturn(config);
        var roles = mock(McpRolePolicyService.class);
        when(roles.evaluateForUser(eq(7L), eq("reader"), any())).thenReturn(new McpRolePolicyService.EffectiveRoleGrant(
                true, List.of(), List.of(), Set.of("list_jenkins_jobs", "get_jenkins_job"), false, Set.of(), false));
        runtime.setMcpAuthorizationService(new McpAuthorizationService(governance, roles, new McpCapabilityCatalog()));
        runtime.setMcpExternalOutputMasker(new McpExternalOutputMasker(governance));

        // 内部调用不经过外部脱敏
        JsonNode internal = resultOf(callTool(runtime, "list_jenkins_jobs", "{}"));
        assertEquals("code-review-front-marketing", internal.at("/jobs/0/fullName").asText());
        assertEquals("联系 13800138000", internal.at("/jobs/0/description").asText());

        var previous = SecurityContextHolder.getContext();
        try {
            var auth = UsernamePasswordAuthenticationToken.authenticated("reader", null, List.of());
            auth.setDetails(new McpCallerContext(McpCallerContext.CallerType.EXTERNAL_PAT, McpCallerContext.ClientTier.INTERNAL_CLIENT,
                    7L, "reader", "reader", List.of(), List.of(), "client", "Client", null));
            // 另起一个上下文，不改动先前的那个，finally 里整体换回去
            SecurityContextHolder.setContext(SecurityContextHolder.createEmptyContext());
            SecurityContextHolder.getContext().setAuthentication(auth);

            // 个人令牌（外部调用方）：fullName 是任务路径，不按人名掩成 c**，与同一对象里的 name 一致；其余文本照旧脱敏
            JsonNode jobs = resultOf(callTool(runtime, "list_jenkins_jobs", "{}"));
            assertEquals("code-review-front-marketing", jobs.at("/jobs/0/fullName").asText(), jobs.toString());
            assertEquals("code-review-front-marketing", jobs.at("/jobs/0/name").asText());
            assertTrue(!jobs.at("/jobs/0/description").asText().contains("13800138000"), jobs.toString());

            JsonNode job = resultOf(callTool(runtime, "get_jenkins_job", "{\"jobPath\":\"folder/demo-job\"}"));
            assertEquals("folder/demo-job", job.at("/job/fullName").asText(), job.toString());
            assertTrue(!job.at("/job/description").asText().contains("13800138000"), job.toString());
        } finally {
            SecurityContextHolder.setContext(previous);
        }
    }

    // ---------- REQ-44953d44：同一个端点服务两代 MCP 协议 ----------

    private static final String MODERN_META = "\"_meta\":{"
            + "\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\","
            + "\"io.modelcontextprotocol/clientInfo\":{\"name\":\"probe\",\"version\":\"0\"},"
            + "\"io.modelcontextprotocol/clientCapabilities\":{}}";

    private void attachCollaboration(McpRuntimeService runtime, CollaborationTools tools) {
        var beans = new StaticListableBeanFactory(Map.of("collaboration", tools));
        when(tools.enabled()).thenReturn(true);
        runtime.setCollaborationTools(beans.getBeanProvider(CollaborationTools.class));
    }

    @Test
    void collaborationListAndCallsAreRestrictedPerTurnEvenAfterRevocation() throws Exception {
        var runtime = legacyRuntime();
        var tools = mock(CollaborationTools.class);
        attachCollaboration(runtime, tools);
        String inbox = "list_collaboration_inbox";
        String ordinary = "list_mcp_targets";
        var catalog = new McpCapabilityCatalog();
        assertTrue(CollaborationTools.PERMISSION.keySet().stream().allMatch(catalog::isInternalOnly));
        assertTrue(catalog.isWriteTool("mark_collaboration_notice_read"));
        assertFalse(catalog.isWriteTool(inbox));
        assertTrue(runtime.toolNames().contains(ordinary));
        assertTrue(runtime.toolNames().stream().noneMatch(CollaborationTools.PERMISSION::containsKey));
        assertTrue(errorTextOf(callTool(runtime, inbox, "{}")).contains("内部协作"));
        var request = new MockHttpServletRequest();
        var previous = RequestContextHolder.getRequestAttributes();
        try {
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
            request.setParameter("turn", "ordinary-cli");
            when(tools.restrictedTools("ordinary-cli")).thenReturn(Optional.empty());
            var cli = objectMapper.readTree(modern(runtime, "tools/list", null, null).body()).path("result");
            assertEquals("private", cli.path("cacheScope").asText());
            assertTrue(cli.path("tools").toString().contains(ordinary));
            assertFalse(cli.path("tools").toString().contains(inbox));
            resultOf(callTool(runtime, ordinary, "{}"));

            request.setParameter("turn", "controlled");
            when(tools.restrictedTools("controlled")).thenReturn(Optional.of(Set.of(inbox)));
            when(tools.call(eq("controlled"), eq(inbox), any())).thenReturn(Map.of("visible", 1));
            var listed = objectMapper.readTree(modern(runtime, "tools/list", null, null).body()).path("result");
            assertEquals("private", listed.path("cacheScope").asText());
            assertEquals(1, listed.path("tools").size());
            assertEquals(inbox, listed.at("/tools/0/name").asText());
            assertEquals(1, resultOf(callTool(runtime, inbox, "{}")).path("visible").asInt());
            assertTrue(errorTextOf(callTool(runtime, ordinary, "{}")).contains("受控轮次"));
            assertTrue(errorTextOf(callTool(runtime, "assign_collaboration_item", "{}")).contains("内部协作"));

            when(tools.restrictedTools("controlled")).thenReturn(Optional.of(Set.of()));
            var legacy = runtime.handle(objectMapper.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"));
            assertTrue(legacy.at("/result/tools").isArray());
            assertEquals(0, legacy.at("/result/tools").size());
            assertTrue(errorTextOf(callTool(runtime, inbox, "{}")).contains("内部协作"));
            assertTrue(errorTextOf(callTool(runtime, ordinary, "{}")).contains("受控轮次"));
            verify(tools).call(eq("controlled"), eq(inbox), any());
        } finally {
            RequestContextHolder.setRequestAttributes(previous);
        }
    }

    @Test
    void externalCallersCannotBorrowTurnAndAttachmentArgumentsStillRequireHighRiskAudit() throws Exception {
        var runtime = runtimeWithAttachment(attachment("fixture.txt", "text/plain", new byte[0]));
        var tools = mock(CollaborationTools.class);
        attachCollaboration(runtime, tools);
        var audit = mock(McpAuditLogger.class);
        runtime.setGatewayAuditLogger(audit);
        var authz = mock(McpAuthorizationService.class);
        runtime.setMcpAuthorizationService(authz);
        var risk = mock(McpRiskGovernanceService.class);
        runtime.setMcpRiskGovernanceService(risk);
        String download = McpCapabilityCatalog.INTAKE_ATTACHMENT_DOWNLOAD_TOOL;
        String inbox = "list_collaboration_inbox";
        when(authz.isToolVisible(any(), any())).thenReturn(true);
        when(authz.authorizeToolCall(any(), eq(download), any(), any()))
                .thenReturn(new McpAuthorizationService.AuthorizedScope("INTAKE_ATTACHMENT_DOWNLOAD", "A", "TEST"));
        var previous = RequestContextHolder.getRequestAttributes();
        var security = SecurityContextHolder.getContext();
        var request = new MockHttpServletRequest();
        request.setParameter("turn", "controlled");
        try {
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
            SecurityContextHolder.setContext(SecurityContextHolder.createEmptyContext());
            for (var type : List.of(McpCallerContext.CallerType.EXTERNAL_OAUTH, McpCallerContext.CallerType.EXTERNAL_PAT)) {
                var auth = UsernamePasswordAuthenticationToken.authenticated("reader", null, List.of());
                auth.setDetails(new McpCallerContext(type, McpCallerContext.ClientTier.INTERNAL_CLIENT, 42L,
                        "reader", "Reader", List.of(), List.of(), "client", "Client", null));
                SecurityContextHolder.getContext().setAuthentication(auth);
                var list = objectMapper.readTree(modern(runtime, "tools/list", null, null).body()).path("result");
                assertEquals("private", list.path("cacheScope").asText());
                assertFalse(list.path("tools").toString().contains(inbox));
                assertTrue(list.path("tools").toString().contains(download));
                assertTrue(errorTextOf(callTool(runtime, inbox, "{}")).contains("内部协作"));
                assertTrue(errorTextOf(callTool(runtime, "mark_collaboration_notice_read", "{}")).contains("内部协作"));
            }
            for (String blocked : List.of(inbox, "mark_collaboration_notice_read")) {
                verify(audit, org.mockito.Mockito.times(2)).record(argThat(row -> blocked.equals(row.get("tool"))
                        && "HIGH".equals(row.get("riskLevel")) && "DENIED".equals(row.get("decision"))
                        && "FAILED".equals(row.get("status"))));
            }
            assertTrue(errorTextOf(callTool(runtime, download, "{}")).contains("MCP 参数缺少字段"));
            verify(authz).authorizeToolCall(any(), eq(download), any(), any());
            verify(audit).record(argThat(row -> download.equals(row.get("tool"))
                    && "HIGH".equals(row.get("riskLevel")) && "FAILED".equals(row.get("status"))));
            verify(tools, never()).restrictedTools(any());
            verify(tools, never()).call(any(), any(), any());
            verifyNoInteractions(risk);
        } finally {
            SecurityContextHolder.setContext(security);
            RequestContextHolder.setRequestAttributes(previous);
        }
    }

    private McpRuntimeService legacyRuntime() {
        return new McpRuntimeService(emptyResourceService(), new FakeIntakeService(), new FakeGitlabRepositoryService());
    }

    @Test
    void onlyInternalTurnsObserveToolExecutionAndProgressFailuresDoNotChangeTheResult() throws Exception {
        var runtime = legacyRuntime();
        attachCollaboration(runtime, mock(CollaborationTools.class));
        var progress = mock(AgentChatProgress.class);
        var call = mock(AgentChatProgress.Call.class);
        var request = new MockHttpServletRequest();
        var previous = RequestContextHolder.getRequestAttributes();
        var security = SecurityContextHolder.getContext();
        String name = "list_mcp_targets";
        try {
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
            var baseline = resultOf(callTool(runtime, name, "{}"));
            runtime.setChatProgress(progress);
            assertEquals(baseline, resultOf(callTool(runtime, name, "{}")));
            verifyNoInteractions(progress);
            request.setParameter("turn", "turn-fixture");
            when(progress.startMcp(name, "turn-fixture")).thenReturn(call)
                    .thenThrow(new IllegalStateException("observer unavailable"));
            org.mockito.Mockito.doThrow(new IllegalStateException("write failed")).when(call).completed(any());
            var response = modern(runtime, "tools/call", "\"name\":\"list_mcp_targets\",\"arguments\":{}", name);
            assertEquals(200, response.status());
            assertFalse(objectMapper.readTree(response.body()).at("/result/isError").asBoolean());
            verify(call).completed(any());
            verify(call, never()).failed(any(), org.mockito.ArgumentMatchers.anyBoolean());
            assertEquals(baseline, resultOf(callTool(runtime, name, "{}")));

            var failed = mock(AgentChatProgress.Call.class);
            when(progress.startMcp("get_business_line_context", "turn-fixture")).thenReturn(failed);
            assertTrue(callTool(runtime, "get_business_line_context", "{}").at("/result/isError").asBoolean());
            verify(failed).failed(any(), eq(false));
            assertTrue(callTool(runtime, "list_collaboration_inbox", "{}").at("/result/isError").asBoolean());
            verify(progress).deniedMcp("list_collaboration_inbox", "turn-fixture");
            SecurityContextHolder.setContext(SecurityContextHolder.createEmptyContext());
            var auth = UsernamePasswordAuthenticationToken.authenticated("reader", null, List.of());
            auth.setDetails(new McpCallerContext(McpCallerContext.CallerType.EXTERNAL_PAT, McpCallerContext.ClientTier.INTERNAL_CLIENT,
                    42L, "reader", "Reader", List.of(), List.of(), "client", "Client", null));
            SecurityContextHolder.getContext().setAuthentication(auth);
            request.setParameter("turn", "external");
            callTool(runtime, name, "{}");
            verify(progress, never()).startMcp(any(), eq("external"));
            verify(progress, never()).deniedMcp(any(), eq("external"));
        } finally {
            SecurityContextHolder.setContext(security);
            RequestContextHolder.setRequestAttributes(previous);
        }
    }

    /** 按新版协议的形状发请求；paramsBody 是 params 花括号里的内容。 */
    private McpRuntimeService.HttpResponse modern(McpRuntimeService runtime, String method, String paramsBody,
                                                  String protocolVersionHeader, String methodHeader, String nameHeader) {
        return runtime.handleHttp("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"" + method + "\",\"params\":{"
                + paramsBody + "}}", protocolVersionHeader, methodHeader, nameHeader);
    }

    /** 请求头齐全的新版请求；nameHeader 为 null 时省略 Mcp-Name。 */
    private McpRuntimeService.HttpResponse modern(McpRuntimeService runtime, String method, String paramsBody, String nameHeader) {
        String params = paramsBody == null ? MODERN_META : MODERN_META + "," + paramsBody;
        return modern(runtime, method, params, "2026-07-28", method, nameHeader);
    }

    private void assertJsonRpcError(McpRuntimeService.HttpResponse response, int status, int code) throws Exception {
        assertEquals(status, response.status(), response.body());
        assertEquals(code, objectMapper.readTree(response.body()).at("/error/code").asInt(), response.body());
    }

    private JsonNode toolNamed(JsonNode tools, String name) {
        return java.util.stream.StreamSupport.stream(tools.spliterator(), false)
                .filter(node -> name.equals(node.path("name").asText())).findFirst().orElseThrow();
    }

    @Test
    void legacyPing_shouldReturnEmptyResult() throws Exception {
        McpRuntimeService.HttpResponse response = legacyRuntime().handleHttp(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}", "2025-11-25");

        assertEquals(200, response.status());
        assertEquals("{}", objectMapper.readTree(response.body()).at("/result").toString());
    }

    @Test
    void legacyInitialize_shouldReturnLatestLegacyVersionUnlessTheRequestedVersionIsLegacy() throws Exception {
        McpRuntimeService runtime = legacyRuntime();

        for (String requested : List.of("2024-11-05", "2026-07-28", "2027-01-01")) {
            McpRuntimeService.HttpResponse response = runtime.handleHttp("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\","
                    + "\"params\":{\"protocolVersion\":\"" + requested + "\",\"capabilities\":{},"
                    + "\"clientInfo\":{\"name\":\"probe\",\"version\":\"0\"}}}", null);
            assertEquals(200, response.status(), requested);
            JsonNode result = objectMapper.readTree(response.body()).at("/result");
            assertEquals("2025-11-25", result.at("/protocolVersion").asText(), requested);
            assertEquals("0.2.0", result.at("/serverInfo/version").asText());
        }
        for (String requested : List.of("2025-03-26", "2025-06-18", "2025-11-25")) {
            McpRuntimeService.HttpResponse response = runtime.handleHttp("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"initialize\","
                    + "\"params\":{\"protocolVersion\":\"" + requested + "\",\"capabilities\":{}}}", requested);
            assertEquals(requested, objectMapper.readTree(response.body()).at("/result/protocolVersion").asText());
        }
    }

    @Test
    void unknownTool_shouldBeProtocolErrorInBothEras() throws Exception {
        McpRuntimeService runtime = legacyRuntime();

        assertJsonRpcError(runtime.handleHttp(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"no_such_tool\"}}", "2025-11-25"), 200, -32602);
        assertJsonRpcError(modern(runtime, "tools/call", "\"name\":\"no_such_tool\"", "no_such_tool"), 200, -32602);
        // 工具执行中的参数错误仍是 isError 结果，供模型自我纠正
        JsonNode rejected = runtime.handle(objectMapper.readTree(
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"search_intakes\",\"arguments\":{}}}"));
        assertTrue(rejected.at("/result/isError").asBoolean());
    }

    @Test
    void legacyRequests_shouldKeepTheirBehaviourAlongsideModernRequests() throws Exception {
        McpRuntimeService runtime = legacyRuntime();
        modern(runtime, "tools/list", null, null);

        // 旧版请求的 _meta 只带 progressToken 时仍按旧版处理，结果不带新版的字段
        JsonNode legacy = runtime.handle(objectMapper.readTree(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{\"_meta\":{\"progressToken\":7}}}")).at("/result");
        assertTrue(legacy.at("/tools").isArray());
        assertTrue(legacy.at("/resultType").isMissingNode());
        assertTrue(legacy.at("/ttlMs").isMissingNode());
        // 旧版请求带了 Mcp-Method、Mcp-Name 也不校验
        assertEquals(200, runtime.handleHttp("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\",\"params\":{}}",
                "2025-11-25", "tools/call", "other").status());
        // 不支持的旧版协议版本头、批量数组仍是 400
        assertJsonRpcError(runtime.handleHttp("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}", "2024-11-05"), 400, -32602);
        assertJsonRpcError(runtime.handleHttp("[{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/list\"}]", "2025-11-25"), 400, -32600);
        // 新版专有的方法在旧版里仍是不支持的方法
        assertJsonRpcError(runtime.handleHttp("{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"server/discover\",\"params\":{}}",
                "2025-11-25"), 200, -32601);
        // 两代交替发送互不影响
        JsonNode again = objectMapper.readTree(modern(runtime, "tools/list", null, null).body()).at("/result");
        assertEquals("complete", again.at("/resultType").asText());
        assertEquals(legacy.at("/tools"), again.at("/tools"));
    }

    @Test
    void modernServerDiscover_shouldAdvertiseVersionsCapabilitiesAndCacheHints() throws Exception {
        McpRuntimeService.HttpResponse response = modern(legacyRuntime(), "server/discover", null, null);

        assertEquals(200, response.status(), response.body());
        JsonNode result = objectMapper.readTree(response.body()).at("/result");
        assertEquals("complete", result.at("/resultType").asText());
        assertEquals(List.of("2026-07-28", "2025-11-25", "2025-06-18", "2025-03-26"),
                objectMapper.convertValue(result.at("/supportedVersions"), new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {
                }));
        assertTrue(result.at("/capabilities/tools").isObject());
        assertEquals("workhub-http-mcp-runtime",
                result.at("/_meta").path("io.modelcontextprotocol/serverInfo").path("name").asText());
        assertEquals("0.2.0", result.at("/_meta").path("io.modelcontextprotocol/serverInfo").path("version").asText());
        assertTrue(result.at("/instructions").asText().contains("数据库只允许只读 SQL"));
        assertEquals(McpRuntimeService.DISCOVER_TTL_MS, result.at("/ttlMs").asLong());
        assertEquals("public", result.at("/cacheScope").asText());
    }

    @Test
    void modernToolsListAndCall_shouldCarryResultTypeServerInfoAndCacheHints() throws Exception {
        McpRuntimeService runtime = legacyRuntime();

        McpRuntimeService.HttpResponse first = modern(runtime, "tools/list", null, null);
        McpRuntimeService.HttpResponse second = modern(runtime, "tools/list", null, null);
        JsonNode result = objectMapper.readTree(first.body()).at("/result");
        assertEquals("complete", result.at("/resultType").asText());
        assertEquals(McpRuntimeService.TOOLS_LIST_TTL_MS, result.at("/ttlMs").asLong());
        assertEquals("public", result.at("/cacheScope").asText());
        assertEquals("workhub-http-mcp-runtime",
                result.at("/_meta").path("io.modelcontextprotocol/serverInfo").path("name").asText());
        // 工具顺序稳定，两代拿到同一份清单
        assertEquals(result, objectMapper.readTree(second.body()).at("/result"));
        JsonNode legacyTools = runtime.handle(objectMapper.readTree(
                "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}")).at("/result/tools");
        assertEquals(legacyTools, result.at("/tools"));

        McpRuntimeService.HttpResponse call = modern(runtime, "tools/call",
                "\"name\":\"get_knowledge_context\",\"arguments\":{}", "get_knowledge_context");
        JsonNode callResult = objectMapper.readTree(call.body()).at("/result");
        assertEquals("complete", callResult.at("/resultType").asText());
        assertTrue(callResult.at("/isError").asBoolean());
        assertTrue(callResult.at("/content/0/text").asText().contains("businessLine"));
        assertTrue(callResult.at("/_meta").path("io.modelcontextprotocol/serverInfo").isObject());

        // 新版里 ping 也返回带 resultType 的结果
        JsonNode ping = objectMapper.readTree(modern(runtime, "ping", null, null).body()).at("/result");
        assertEquals("complete", ping.at("/resultType").asText());
    }

    @Test
    void modernRequests_shouldBeRejectedWhenHeadersOrMetaDoNotMatch() throws Exception {
        McpRuntimeService runtime = legacyRuntime();
        String noCapabilities = "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2026-07-28\"}";
        String noVersion = "\"_meta\":{\"io.modelcontextprotocol/clientCapabilities\":{}}";

        // MCP-Protocol-Version 缺失，或与 _meta 中的版本不一致（包括旧版预检会报 -32602 的未知版本）
        assertJsonRpcError(modern(runtime, "tools/list", MODERN_META, null, "tools/list", null), 400, -32020);
        assertJsonRpcError(modern(runtime, "tools/list", MODERN_META, "2025-11-25", "tools/list", null), 400, -32020);
        assertJsonRpcError(modern(runtime, "tools/list", MODERN_META, "2024-11-05", "tools/list", null), 400, -32020);
        // Mcp-Method 缺失或不一致
        assertJsonRpcError(modern(runtime, "tools/list", MODERN_META, "2026-07-28", null, null), 400, -32020);
        assertJsonRpcError(modern(runtime, "tools/list", MODERN_META, "2026-07-28", "server/discover", null), 400, -32020);
        // tools/call 的 Mcp-Name 缺失或不一致
        assertJsonRpcError(modern(runtime, "tools/call", "\"name\":\"list_mcp_targets\"", null), 400, -32020);
        assertJsonRpcError(modern(runtime, "tools/call", "\"name\":\"list_mcp_targets\"", "other_tool"), 400, -32020);
        // _meta 缺必填字段
        assertJsonRpcError(modern(runtime, "tools/list", noCapabilities, "2026-07-28", "tools/list", null), 400, -32602);
        assertJsonRpcError(modern(runtime, "tools/list", noVersion, "2026-07-28", "tools/list", null), 400, -32602);
        assertJsonRpcError(modern(runtime, "tools/list", noVersion, null, "tools/list", null), 400, -32020);
    }

    @Test
    void modernRequestsWithUnsupportedVersion_shouldListSupportedVersions() throws Exception {
        String future = "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"2027-01-01\","
                + "\"io.modelcontextprotocol/clientInfo\":{\"name\":\"probe\",\"version\":\"0\"},"
                + "\"io.modelcontextprotocol/clientCapabilities\":{}}";

        McpRuntimeService.HttpResponse response = modern(legacyRuntime(), "tools/list", future, "2027-01-01", "tools/list", null);

        assertJsonRpcError(response, 400, -32022);
        JsonNode data = objectMapper.readTree(response.body()).at("/error/data");
        assertEquals("2027-01-01", data.at("/requested").asText());
        assertEquals(4, data.at("/supported").size());
        assertEquals("2026-07-28", data.at("/supported/0").asText());
    }

    @Test
    void modernUnknownMethod_shouldReturn404AndLegacyNotificationsStayAccepted() throws Exception {
        McpRuntimeService runtime = legacyRuntime();

        assertJsonRpcError(modern(runtime, "subscriptions/listen", MODERN_META, "2026-07-28", "subscriptions/listen", null), 404, -32601);
        McpRuntimeService.HttpResponse notification = runtime.handleHttp(
                "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{" + MODERN_META + "}}",
                "2026-07-28", "notifications/cancelled", null);
        assertEquals(202, notification.status());
        assertNull(notification.body());
    }

    @Test
    void modernMcpName_shouldAcceptBase64SentinelEncoding() throws Exception {
        String encoded = "=?base64?" + java.util.Base64.getEncoder()
                .encodeToString("list_mcp_targets".getBytes(java.nio.charset.StandardCharsets.UTF_8)) + "?=";

        McpRuntimeService.HttpResponse response = modern(legacyRuntime(), "tools/call",
                MODERN_META + ",\"name\":\"list_mcp_targets\",\"arguments\":{}", "2026-07-28", "tools/call", encoded);

        assertEquals(200, response.status(), response.body());
        assertEquals("complete", objectMapper.readTree(response.body()).at("/result/resultType").asText());
    }

    @Test
    void everyTool_shouldDeclareAnnotationsAndSideEffectToolsShouldNotBeReadOnly() throws Exception {
        // 装上所有可选服务后的全部工具：基础 10、需求 4、GitLab 1、日志 1、企微 1、记忆 2、对话桥 3、交付物 1、
        // 正式报告 1、业务监测 1、代码交付 1（REQ-c051a911）、仓库提交归属 1（REQ-2c66af44 v2.2）
        McpRuntimeService runtime = new McpRuntimeService(emptyResourceService(), new FakeIntakeService(),
                new FakeGitlabRepositoryService(), null, mock(BusinessLogSearchService.class));
        runtime.setAgentMemoryService(mock(cn.aslight.workhub.service.agent.AgentMemoryService.class));
        runtime.setAgentChatBridgeService(mock(cn.aslight.workhub.service.agent.AgentChatBridgeService.class));
        runtime.setAgentDeliverableService(mock(cn.aslight.workhub.service.agent.AgentDeliverableService.class));
        runtime.setAgentReportToolService(mock(cn.aslight.workhub.service.agent.AgentReportToolService.class));
        runtime.setAgentMonitorToolService(mock(cn.aslight.workhub.service.agent.AgentMonitorToolService.class));
        runtime.setAgentDeliveryService(mock(cn.aslight.workhub.service.agent.AgentDeliveryVerificationService.class));
        runtime.setWecomRobotMessageSender(mock(WecomRobotMessageSender.class));
        runtime.setRepositoryBlameService(mock(cn.aslight.workhub.service.intake.RepositoryBlameService.class));

        JsonNode tools = runtime.handle(objectMapper.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}")).at("/result/tools");
        Map<String, JsonNode> annotations = new java.util.HashMap<>();
        for (JsonNode tool : tools) {
            for (String field : List.of("readOnlyHint", "destructiveHint", "idempotentHint", "openWorldHint")) {
                assertTrue(tool.at("/annotations").path(field).isBoolean(), tool.path("name").asText() + " 缺少注解 " + field);
            }
            annotations.put(tool.path("name").asText(), tool.at("/annotations"));
        }
        // REQ-a365eca5 新增 describe_business_schema
        assertEquals(28, annotations.size());

        // repository_blame（REQ-2c66af44 v2.2）：只读、访问 GitLab；入参 businessLineCode/repository/file 必填，行区间与分支可选
        var blameTool = toolNamed(tools, "repository_blame");
        assertEquals("object", blameTool.at("/inputSchema/type").asText());
        List<String> blameRequired = new java.util.ArrayList<>();
        blameTool.at("/inputSchema/required").forEach(name -> blameRequired.add(name.asText()));
        assertEquals(List.of("businessLineCode", "file", "repository"), blameRequired.stream().sorted().toList());
        assertEquals("integer", blameTool.at("/inputSchema/properties/lineStart/type").asText());
        assertEquals("integer", blameTool.at("/inputSchema/properties/lineEnd/type").asText());
        assertEquals("string", blameTool.at("/inputSchema/properties/ref/type").asText());
        assertAnnotation(annotations, "repository_blame", true, false, true, true);

        List<String> sideEffect = annotations.entrySet().stream()
                .filter(entry -> !entry.getValue().at("/readOnlyHint").asBoolean())
                .map(Map.Entry::getKey).sorted().toList();
        assertEquals(List.of("create_issue", "memory_delete", "memory_save", "run_business_monitor", "send_wecom_robot_markdown",
                "submit_deliverable", "submit_delivery", "submit_report", "sync_gitlab_group_repositories", "update_schedule"), sideEffect);
        assertAnnotation(annotations, "send_wecom_robot_markdown", false, true, false, true);
        assertAnnotation(annotations, "update_schedule", false, true, true, false);
        assertAnnotation(annotations, "memory_save", false, true, true, false);
        assertAnnotation(annotations, "memory_delete", false, true, true, false);
        assertAnnotation(annotations, "sync_gitlab_group_repositories", false, false, true, true);
        assertAnnotation(annotations, "create_issue", false, false, true, false);
        assertAnnotation(annotations, "submit_deliverable", false, false, false, false);
        // 正式产出都是追加写入：不具破坏性，同一轮次重复提交幂等
        assertAnnotation(annotations, "submit_report", false, false, true, false);
        assertAnnotation(annotations, "run_business_monitor", false, false, true, false);
        assertAnnotation(annotations, "submit_delivery", false, false, true, false);
        assertAnnotation(annotations, "run_readonly_query", true, false, true, true);
        assertAnnotation(annotations, "search_business_logs", true, false, true, true);
        assertAnnotation(annotations, "read_server_file", true, false, true, true);
        assertAnnotation(annotations, "read_workhub_guide", true, false, true, false);
        assertAnnotation(annotations, "list_issues", true, false, true, false);
        // 三个读需求工具回退时也只查本地同步表（REQ-47e72fa4 v1.1）：只读、不访问外部系统
        assertAnnotation(annotations, "get_intake_detail", true, false, true, false);
        assertAnnotation(annotations, "search_intakes", true, false, true, false);
        assertAnnotation(annotations, "get_requirement_test_context", true, false, true, false);
    }

    /**
     * 2026-12-25 的故障：report_test_case_results 的入参把 minItems 写成了数组 [1]，上游模型拒收整条请求（AIServer 返回 1210），
     * 带平台工具的轮次全部失败。上面那条用例没有装测试结果、组织关系与组织任务三个服务，这个工具漏在了检查之外。
     * 这里装上全部可选服务，逐个核对入参定义的结构。
     */
    @Test
    void everyToolSchema_shouldBeStructurallyValidWithEveryOptionalServiceInstalled() throws Exception {
        McpRuntimeService runtime = new McpRuntimeService(emptyResourceService(), new FakeIntakeService(),
                new FakeGitlabRepositoryService(), null, mock(BusinessLogSearchService.class));
        runtime.setAgentMemoryService(mock(cn.aslight.workhub.service.agent.AgentMemoryService.class));
        runtime.setAgentChatBridgeService(mock(cn.aslight.workhub.service.agent.AgentChatBridgeService.class));
        runtime.setAgentOrganizationService(mock(cn.aslight.workhub.service.agent.AgentOrganizationService.class));
        runtime.setAgentOrgTasks(mock(cn.aslight.workhub.service.agent.AgentOrgTasks.class));
        runtime.setAgentReportToolService(mock(cn.aslight.workhub.service.agent.AgentReportToolService.class));
        runtime.setAgentTestCaseResultToolService(mock(cn.aslight.workhub.service.agent.AgentTestCaseResultToolService.class));
        runtime.setAgentMonitorToolService(mock(cn.aslight.workhub.service.agent.AgentMonitorToolService.class));
        runtime.setAgentDeliveryService(mock(cn.aslight.workhub.service.agent.AgentDeliveryVerificationService.class));
        runtime.setAgentDeliverableService(mock(cn.aslight.workhub.service.agent.AgentDeliverableService.class));
        runtime.setWecomRobotMessageSender(mock(WecomRobotMessageSender.class));
        runtime.setRepositoryBlameService(mock(cn.aslight.workhub.service.intake.RepositoryBlameService.class));

        JsonNode tools = runtime.handle(objectMapper.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"))
                .at("/result/tools");
        List<String> names = new java.util.ArrayList<>();
        for (JsonNode tool : tools) {
            names.add(tool.path("name").asText());
            assertNull(cn.aslight.workhub.mcp.tool.McpToolSchemas.problem(tool.get("inputSchema"), ""), tool.path("name").asText());
        }
        assertTrue(names.containsAll(List.of("report_test_case_results", "assign_subordinate_task", "report_to_superior",
                "list_org_tasks", "get_agent_organization")), names.toString());

        JsonNode results = toolNamed(tools, "report_test_case_results").at("/inputSchema/properties/results");
        assertEquals("array", results.path("type").asText());
        assertTrue(results.path("minItems").isInt(), "minItems 必须是数字 1；写成数组 [1] 时上游拒收整条请求");
        assertEquals(1, results.path("minItems").asInt());
        assertEquals("integer", results.at("/items/properties/caseId/type").asText());
    }

    @Test
    void repositoryBlameTool_shouldRenderTheResultAsJsonRatherThanNodeProperties() throws Exception {
        McpRuntimeService runtime = legacyRuntime();
        var blameService = mock(cn.aslight.workhub.service.intake.RepositoryBlameService.class);
        runtime.setRepositoryBlameService(blameService);
        // 与真实查询服务一致：返回 Jackson 3 节点，而本类用 Jackson 2 序列化
        var blame = new tools.jackson.databind.ObjectMapper().createObjectNode();
        blame.put("ref", "master");
        blame.put("totalLines", 92);
        blame.putArray("authors").addObject().put("authorName", "cairui");
        when(blameService.blame("BL000001", "scf-saps", "A.java", 1, 92, null)).thenReturn(blame);

        JsonNode call = runtime.handle(objectMapper.readTree("""
                {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"repository_blame","arguments":{"businessLineCode":"BL000001","repository":"scf-saps","file":"A.java","lineStart":1,"lineEnd":92}}}
                """));

        JsonNode result = objectMapper.readTree(call.at("/result/content/0/text").asText());
        assertEquals(92, result.at("/totalLines").asInt(), call.at("/result/content/0/text").asText());
        assertEquals("master", result.at("/ref").asText());
        assertEquals("cairui", result.at("/authors/0/authorName").asText());
        assertFalse(result.has("nodeType"), "不能把 Jackson 节点对象当成普通对象序列化");
        assertFalse(call.at("/result/isError").asBoolean());
    }

    private void assertAnnotation(Map<String, JsonNode> annotations, String name, boolean readOnly,
                                  boolean destructive, boolean idempotent, boolean openWorld) {
        JsonNode annotation = annotations.get(name);
        org.junit.jupiter.api.Assertions.assertNotNull(annotation, name);
        assertEquals(readOnly, annotation.at("/readOnlyHint").asBoolean(), name);
        assertEquals(destructive, annotation.at("/destructiveHint").asBoolean(), name);
        assertEquals(idempotent, annotation.at("/idempotentHint").asBoolean(), name);
        assertEquals(openWorld, annotation.at("/openWorldHint").asBoolean(), name);
    }

    @Test
    void numericAndBooleanParameters_shouldBeTypedAndAcceptNumbersAndNumericStrings() throws Exception {
        // search_intakes 的 limit：传数字和传整数字符串，服务端收到的都是 5
        List<Integer> limits = new java.util.ArrayList<>();
        IntakeService intakeService = new IntakeService(null, null, null, null, null, null, null, null, null, null) {
            @Override
            public List<IntakeSummaryResponse> search(String approvalCode, String requirementName, String keyword, int limit) {
                limits.add(limit);
                return List.of();
            }
        };
        McpRuntimeService runtime = new McpRuntimeService(emptyResourceService(), intakeService, new FakeGitlabRepositoryService());
        cn.aslight.workhub.service.agent.AgentChatBridgeService bridge =
                mock(cn.aslight.workhub.service.agent.AgentChatBridgeService.class);
        runtime.setAgentChatBridgeService(bridge);
        runtime.setAgentMonitorToolService(mock(cn.aslight.workhub.service.agent.AgentMonitorToolService.class));
        JsonNode tools = runtime.handle(objectMapper.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}")).at("/result/tools");

        for (String limit : List.of("5", "\"5\"")) {
            JsonNode response = runtime.handle(objectMapper.readTree(
                    "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"search_intakes\",\"arguments\":{\"keyword\":\"x\",\"limit\":"
                            + limit + "}}}"));
            assertEquals(5, objectMapper.readTree(response.at("/result/content/0/text").asText()).at("/limit").asInt(), limit);
        }
        assertEquals(List.of(5, 5), limits);
        for (String enabled : List.of("true", "\"true\"")) {
            runtime.handle(objectMapper.readTree(
                    "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"update_schedule\",\"arguments\":{\"cron\":\"0 0 9 * * *\",\"enabled\":"
                            + enabled + "}}}"));
        }
        verify(bridge, org.mockito.Mockito.times(2)).updateScheduleForChatTurn("0 0 9 * * *", "true", null);

        assertEquals("integer", toolNamed(tools, "search_intakes").at("/inputSchema/properties/limit/type").asText());
        assertEquals(1, toolNamed(tools, "search_intakes").at("/inputSchema/properties/limit/minimum").asInt());
        assertEquals(50, toolNamed(tools, "search_intakes").at("/inputSchema/properties/limit/maximum").asInt());
        assertEquals("integer", toolNamed(tools, "list_server_directory").at("/inputSchema/properties/maxDepth/type").asText());
        assertEquals("integer", toolNamed(tools, "read_server_file").at("/inputSchema/properties/maxBytes/type").asText());
        assertEquals(262144, toolNamed(tools, "read_server_file").at("/inputSchema/properties/maxBytes/maximum").asInt());
        assertEquals("boolean", toolNamed(tools, "update_schedule").at("/inputSchema/properties/enabled/type").asText());
        assertEquals("integer", toolNamed(tools, "run_business_monitor").at("/inputSchema/properties/configId/type").asText());
        assertEquals(1, toolNamed(tools, "run_business_monitor").at("/inputSchema/properties/configId/minimum").asInt());
        assertEquals("P1", toolNamed(tools, "create_issue").at("/inputSchema/properties/severity/enum/1").asText());
        assertEquals("integer", toolNamed(tools, "get_intake_detail").at("/inputSchema/properties/intakeId/type").asText());
        assertEquals("string", toolNamed(tools, "run_readonly_query").at("/inputSchema/properties/sql/type").asText());
        assertEquals(List.of("targetKey", "profileKey", "logPath", "keyword"),
                objectMapper.convertValue(toolNamed(tools, "search_service_logs").at("/inputSchema/required"),
                        new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {
                        }));

        // list_server_directory 的 maxDepth：数字和字符串两种形式到达服务层后走同一条校验
        Map<String, Object> server = serverTarget("files-test", "BL000006", "TEST", "thctay-saps");
        server.put("allowedLogPaths", List.of("/mnt"));
        McpRuntimeService files = new McpRuntimeService(resourceService(new McpCatalogResponse(
                List.of(Map.of("code", "BL000006", "name", "物流平台")), List.of(), List.of(), List.of(server), Map.of(), Map.of())),
                new FakeIntakeService(), new FakeGitlabRepositoryService());
        for (String depth : List.of("0", "\"0\"")) {
            JsonNode response = files.handle(objectMapper.readTree(
                    "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"list_server_directory\",\"arguments\":"
                            + "{\"targetKey\":\"files-test\",\"profileKey\":\"diagnostic\",\"path\":\"/mnt\",\"maxDepth\":" + depth + "}}}"));
            assertTrue(response.at("/result/isError").asBoolean(), depth);
            assertTrue(response.at("/result/content/0/text").asText().contains("目录深度必须大于 0"), response.toString());
        }
    }

    @Test
    void registry_shouldBeReusedUntilTheCatalogInstanceChanges() throws Exception {
        java.util.concurrent.atomic.AtomicReference<McpCatalogResponse> current =
                new java.util.concurrent.atomic.AtomicReference<>(emptyCatalog());
        McpResourceService resources = new FakeMcpResourceService(null) {
            @Override
            public McpCatalogResponse catalog() {
                return current.get();
            }
        };
        McpRuntimeService runtime = new McpRuntimeService(resources, new FakeIntakeService(), new FakeGitlabRepositoryService());

        // 目录实例没变：多次请求复用同一个注册表，不重建
        runtime.handle(objectMapper.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"));
        var first = runtime.registry();
        runtime.handle(objectMapper.readTree("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}"));
        runtime.handle(objectMapper.readTree("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"get_knowledge_context\",\"arguments\":{\"businessLine\":\"BL000006\"}}}"));
        runtime.toolNames();
        org.junit.jupiter.api.Assertions.assertSame(first, runtime.registry());
        assertEquals(16, runtime.toolNames().size());  // REQ-a365eca5 起含 describe_business_schema

        // 目录实例变了：下一次请求重建
        current.set(emptyCatalog());
        runtime.handle(objectMapper.readTree("{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/list\"}"));
        org.junit.jupiter.api.Assertions.assertNotSame(first, runtime.registry());
    }

    @Test
    void memoryToolsAreInternalOnlyAndReturnStagedReceiptsWithoutIdentityOverrides() throws Exception {
        McpRuntimeService runtime = legacyRuntime();
        var memory = mock(cn.aslight.workhub.service.agent.AgentMemoryService.class);
        runtime.setAgentMemoryService(memory);
        JsonNode tools = runtime.handle(objectMapper.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}"))
                .at("/result/tools");
        for (String name : List.of("memory_save", "memory_delete")) {
            assertTrue(new McpCapabilityCatalog().isInternalOnly(name));
            assertTrue(toolNamed(tools, name).path("description").asText().contains("STAGED"));
            assertFalse(toolNamed(tools, name).at("/inputSchema/additionalProperties").asBoolean(true));
        }
        assertTrue(errorTextOf(callTool(runtime, "memory_save",
                "{\"name\":\"a\",\"content\":\"test\",\"scope\":\"*\"}")).contains("INVALID_ENTRY"));
        assertTrue(errorTextOf(callTool(runtime, "memory_delete",
                "{\"name\":\"a\",\"agentId\":\"b\"}")).contains("INVALID_ENTRY"));
        verifyNoInteractions(memory);
        Map<String, Object> receipt = Map.of("name", "a", "status", "STAGED", "operationId", "op");
        when(memory.saveForChatRun("a", null, null, " test\n")).thenReturn(receipt);
        when(memory.deleteForChatRun("b")).thenReturn(receipt);
        var result = resultOf(callTool(runtime, "memory_save", "{\"name\":\"a\",\"content\":\" test\\n\"}"));
        assertEquals("STAGED", result.path("status").asText());
        assertFalse(result.has("saved"));
        assertEquals("op", resultOf(callTool(runtime, "memory_delete", "{\"name\":\"b\"}")).path("operationId").asText());
        when(memory.deleteForChatRun("z")).thenThrow(new IllegalArgumentException("SCOPE_DENIED"));
        assertTrue(errorTextOf(callTool(runtime, "memory_delete", "{\"name\":\"z\"}")).contains("SCOPE_DENIED"));
    }

    /** REQ-79894896（AC-11）：A2A 任务轮次只看得到、也只调得到服务放行清单里的平台工具，默认一个都不放行；别的轮次不受影响。 */
    @Test
    void a2aTaskTurnsSeeAndCallOnlyTheToolsTheServiceAllows() throws Exception {
        McpRuntimeService runtime = legacyRuntime();
        var tasks = mock(cn.aslight.workhub.service.agent.A2aTasks.class);
        runtime.setA2aTasks(tasks);
        var request = new MockHttpServletRequest();
        var previous = RequestContextHolder.getRequestAttributes();
        try {
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
            // 不带本轮令牌的调用者不受影响。
            List<String> everyone = names(objectMapper.readTree(modern(runtime, "tools/list", null, null).body()).at("/result/tools"));
            assertTrue(everyone.contains("list_mcp_targets"));
            String outside = everyone.stream().filter(name -> !"list_mcp_targets".equals(name)).findFirst().orElseThrow();

            // 任务轮次默认不放行：清单为空，调用任何平台工具都被拒。
            request.setParameter("turn", "a2a-turn");
            when(tasks.toolAllowance("a2a-turn")).thenReturn(Optional.of(Set.of()));
            assertEquals(List.of(), names(objectMapper.readTree(modern(runtime, "tools/list", null, null).body()).at("/result/tools")));
            assertTrue(errorTextOf(callTool(runtime, "list_mcp_targets", "{}")).contains("A2A 任务轮次未放行此工具"));

            // 服务放行了哪个工具，清单里就只有它；清单外的调用仍被拒。
            when(tasks.toolAllowance("a2a-turn")).thenReturn(Optional.of(Set.of("list_mcp_targets")));
            assertEquals(List.of("list_mcp_targets"),
                    names(objectMapper.readTree(modern(runtime, "tools/list", null, null).body()).at("/result/tools")));
            assertTrue(errorTextOf(callTool(runtime, outside, "{}")).contains("A2A 任务轮次未放行此工具"), outside);
        } finally {
            RequestContextHolder.setRequestAttributes(previous);
        }
    }

    @Test
    void organizationTools_areInternalFollowTurnTokensAndAreHiddenInReportConversations() throws Exception {
        McpRuntimeService runtime = legacyRuntime();
        var organization = mock(cn.aslight.workhub.service.agent.AgentOrganizationService.class);
        var tasks = mock(cn.aslight.workhub.service.agent.AgentOrgTasks.class);
        runtime.setAgentOrganizationService(organization);
        runtime.setAgentOrgTasks(tasks);
        var collaboration = mock(CollaborationTools.class);
        attachCollaboration(runtime, collaboration);
        JsonNode tools = runtime.handle(objectMapper.readTree("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}")).at("/result/tools");
        // REQ-2f35ccc2：五个工具都登记为数字员工内部专用，外部调用者的只读清单里没有它们
        var catalog = new McpCapabilityCatalog();
        List<String> organizationTools = List.of("get_agent_organization", "list_subordinate_reports", "list_org_tasks",
                "assign_subordinate_task", "report_to_superior");
        for (String name : organizationTools) {
            assertTrue(catalog.isInternalOnly(name), name);
            assertTrue(runtime.toolNames().contains(name), name);
        }
        // 三个只读工具访问数据库；两个写工具不幂等、不破坏已有内容，风险等级 HIGH
        for (String name : List.of("get_agent_organization", "list_subordinate_reports", "list_org_tasks")) {
            assertAnnotation(Map.of(name, toolNamed(tools, name).at("/annotations")), name, true, false, true, true);
            assertEquals("LOW", catalog.find(name).orElseThrow().defaultRiskLevel(), name);
        }
        for (String name : List.of("assign_subordinate_task", "report_to_superior")) {
            assertAnnotation(Map.of(name, toolNamed(tools, name).at("/annotations")), name, false, false, false, false);
            assertTrue(catalog.isWriteTool(name), name);
            assertEquals("HIGH", catalog.find(name).orElseThrow().defaultRiskLevel(), name);
        }
        assertTrue(catalog.externalReadOnlyToolNames().stream().noneMatch(organizationTools::contains));
        // 入参按真实类型声明
        List<String> required = new java.util.ArrayList<>();
        toolNamed(tools, "assign_subordinate_task").at("/inputSchema/required").forEach(node -> required.add(node.asText()));
        assertEquals(List.of("businessLineCode", "environmentCode", "subordinateAgentId", "task"), required.stream().sorted().toList());
        assertEquals("integer", toolNamed(tools, "assign_subordinate_task").at("/inputSchema/properties/dueMinutes/type").asText());
        assertEquals(5, toolNamed(tools, "assign_subordinate_task").at("/inputSchema/properties/dueMinutes/minimum").asInt());
        assertEquals(1440, toolNamed(tools, "assign_subordinate_task").at("/inputSchema/properties/dueMinutes/maximum").asInt());
        assertEquals("boolean", toolNamed(tools, "assign_subordinate_task").at("/inputSchema/properties/reportBack/type").asText());
        assertEquals(10, toolNamed(tools, "list_subordinate_reports").at("/inputSchema/properties/limit/maximum").asInt());
        assertEquals(50, toolNamed(tools, "list_org_tasks").at("/inputSchema/properties/limit/maximum").asInt());

        // 只认本轮令牌：定位交给服务层，这里不回落到“唯一进行中的轮次”
        when(organization.readForChatTurn()).thenThrow(new IllegalArgumentException("get_agent_organization 工具只能在数字员工的对话轮次中调用"));
        assertTrue(errorTextOf(callTool(runtime, "get_agent_organization", "{}")).contains("只能在数字员工的对话轮次中调用"));
        // 数值与布尔按真实类型到达服务层，也接受文本形式；缺省为 null
        when(tasks.assignForChatTurn(any(), any(), any(), any(), any(), any(), any())).thenReturn(Map.of("taskId", "task-1"));
        String base = "\"subordinateAgentId\":\"agent-2\",\"businessLineCode\":\"BL000012\",\"environmentCode\":\"PROD\",\"task\":\"复查对账差异\"";
        assertEquals("task-1", resultOf(callTool(runtime, "assign_subordinate_task",
                "{" + base + ",\"title\":\"复查\",\"dueMinutes\":30,\"reportBack\":false}")).at("/taskId").asText());
        verify(tasks).assignForChatTurn("agent-2", "BL000012", "PROD", "复查对账差异", "复查", 30, false);
        resultOf(callTool(runtime, "assign_subordinate_task", "{" + base + ",\"dueMinutes\":\"45\",\"reportBack\":\"true\"}"));
        verify(tasks).assignForChatTurn("agent-2", "BL000012", "PROD", "复查对账差异", null, 45, true);
        resultOf(callTool(runtime, "assign_subordinate_task", "{" + base + "}"));
        verify(tasks).assignForChatTurn("agent-2", "BL000012", "PROD", "复查对账差异", null, null, null);
        assertTrue(errorTextOf(callTool(runtime, "assign_subordinate_task", "{\"task\":\"x\"}")).contains("MCP 参数缺少字段：subordinateAgentId"));
        when(tasks.reportForChatTurn("agent-1", "夜间对账有两笔差异", "对账汇报")).thenReturn(Map.of("taskId", "report-1"));
        when(tasks.listForChatTurn("open", 20)).thenReturn(Map.of("count", 0, "items", List.of()));
        assertEquals("report-1", resultOf(callTool(runtime, "report_to_superior",
                "{\"superiorAgentId\":\"agent-1\",\"content\":\"夜间对账有两笔差异\",\"title\":\"对账汇报\"}")).at("/taskId").asText());
        resultOf(callTool(runtime, "list_org_tasks", "{\"status\":\"open\",\"limit\":20}"));
        verify(tasks).listForChatTurn("open", 20);
        resultOf(callTool(runtime, "list_subordinate_reports", "{}"));
        verify(organization).reportsForChatTurn(null, 3);

        // 汇报会话只读：两个写工具不出现在清单里，读工具照常
        var request = new MockHttpServletRequest();
        var previous = RequestContextHolder.getRequestAttributes();
        try {
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
            request.setParameter("turn", "report-turn");
            when(tasks.reportConversation()).thenReturn(true);
            var readOnly = names(objectMapper.readTree(modern(runtime, "tools/list", null, null).body()).at("/result/tools"));
            assertEquals(List.of("get_agent_organization", "list_org_tasks", "list_subordinate_reports"),
                    readOnly.stream().filter(organizationTools::contains).sorted().toList());
            when(tasks.reportConversation()).thenReturn(false);
            assertTrue(names(objectMapper.readTree(modern(runtime, "tools/list", null, null).body()).at("/result/tools"))
                    .containsAll(organizationTools));
            // 受控协作轮次沿用既有规则：清单里没有这些工具，调用即被拒
            request.setParameter("turn", "controlled");
            when(collaboration.restrictedTools("controlled")).thenReturn(Optional.of(Set.of("list_collaboration_inbox")));
            assertEquals(List.of("list_collaboration_inbox"), names(objectMapper.readTree(modern(runtime, "tools/list", null, null).body()).at("/result/tools")));
            assertTrue(errorTextOf(callTool(runtime, "get_agent_organization", "{}")).contains("受控轮次禁止调用此工具"));
            assertTrue(errorTextOf(callTool(runtime, "assign_subordinate_task", "{" + base + "}")).contains("受控轮次禁止调用此工具"));
        } finally {
            RequestContextHolder.setRequestAttributes(previous);
        }
    }

    private static List<String> names(JsonNode tools) {
        return java.util.stream.StreamSupport.stream(tools.spliterator(), false).map(node -> node.path("name").asText()).toList();
    }

    private McpCatalogResponse emptyCatalog() {
        return new McpCatalogResponse(List.of(), List.of(), List.of(), List.of(), Map.of(), Map.of());
    }

    @Test
    void callTiming_internalCallerOnlyMeasuresExecution() {
        McpRuntimeService.CallTiming timing = McpRuntimeService.callTiming(1_000, 0, 0, 1_050, 1_060, false);

        assertEquals(0, timing.authorizeMs());
        assertEquals(0, timing.riskMs());
        assertEquals(50, timing.executeMs());
        assertEquals(10, timing.renderMs());
    }

    @Test
    void callTiming_externalCallerSplitsEveryStage() {
        McpRuntimeService.CallTiming timing = McpRuntimeService.callTiming(1_000, 1_010, 1_035, 1_090, 1_100, false);

        assertEquals(10, timing.authorizeMs());
        assertEquals(25, timing.riskMs());
        assertEquals(55, timing.executeMs());
        assertEquals(10, timing.renderMs());
    }

    @Test
    void callTiming_rejectedBeforeExecutionAndUnmeasuredApprovalExecution() {
        McpRuntimeService.CallTiming denied = McpRuntimeService.callTiming(1_000, 1_010, 1_030, 0, 1_030, false);
        McpRuntimeService.CallTiming approval = McpRuntimeService.callTiming(1_000, 1_010, 1_030, 1_300, 1_302, true);

        assertEquals(10, denied.authorizeMs());
        assertEquals(20, denied.riskMs());
        assertEquals(0, denied.executeMs());
        assertEquals(0, denied.renderMs());
        assertEquals(10, approval.authorizeMs());
        assertEquals(20, approval.riskMs());
        assertEquals(-1, approval.executeMs());
        assertEquals(2, approval.renderMs());
    }

    @Test
    void toolsCall_logsStageTimingResultSizeAndTurnDigestWithoutTheToken() throws Exception {
        McpRuntimeService runtimeService = new McpRuntimeService(
                emptyResourceService(), new FakeIntakeService(), new FakeGitlabRepositoryService());
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(McpRuntimeService.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setParameter("turn", "secret-turn-token-for-test");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            runtimeService.handle(objectMapper.readTree("""
                    {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"list_mcp_targets","arguments":{}}}
                    """));
        } finally {
            RequestContextHolder.resetRequestAttributes();
            logger.detachAppender(appender);
        }

        String line = appender.list.stream().map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .filter(message -> message.startsWith("MCP tool call completed.")).findFirst().orElseThrow();
        assertTrue(line.contains("tool=list_mcp_targets"), line);
        assertTrue(line.contains("callerType=INTERNAL_SERVICE"), line);
        assertTrue(line.matches(".*turnKey=[0-9a-f]{16}.*"), line);
        assertTrue(line.matches(".*resultBytes=[1-9]\\d*.*"), line);
        assertTrue(line.matches(".*authorizeMs=0, riskMs=0, executeMs=\\d+, renderMs=\\d+.*"), line);
        assertFalse(line.contains("secret-turn-token-for-test"));
    }

    @Test
    void toolsCall_logsFailedCallWithZeroResultSize() throws Exception {
        McpRuntimeService runtimeService = new McpRuntimeService(
                emptyResourceService(), new FakeIntakeService(), new FakeGitlabRepositoryService());
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(McpRuntimeService.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            runtimeService.handle(objectMapper.readTree("""
                    {"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"get_business_line_context","arguments":{"businessLine":"不存在的业务线"}}}
                    """));
        } finally {
            logger.detachAppender(appender);
        }

        String line = appender.list.stream().map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                .filter(message -> message.startsWith("MCP tool call failed.")).findFirst().orElseThrow();
        assertTrue(line.contains("tool=get_business_line_context"), line);
        assertTrue(line.matches(".*resultBytes=0, authorizeMs=0, riskMs=0, executeMs=\\d+, renderMs=0.*"), line);
    }

    /** 名称（编码）（REQ-a4dda753）：目标清单里的业务线除了编码，另给一份写给人看的文字。 */
    @Test
    void listTargetsNamesEachBusinessLineAsNameAndCode() throws Exception {
        McpResourceService resourceService = resourceService(new McpCatalogResponse(
                List.of(Map.of("code", "BL000001", "name", "保费分期", "gitlabGroupName", "scf", "involvedSystems", List.of(),
                        "globalSystems", List.of(), "enabled", true),
                        Map.of("code", "BL000002", "name", "账单管理", "gitlabGroupName", "ca-assets", "involvedSystems", List.of(),
                        "globalSystems", List.of(), "enabled", true)),
                List.of(Map.of("code", "prod", "name", "生产环境", "production", true, "enabled", true)),
                List.of(databaseTarget("db-prod", "BL000001"), publicDatabaseTarget("public-db", "禅道")),
                List.of(serverTarget("scf-ssh-prod", "BL000001", "prod", "scf-saps")),
                Map.of(), Map.of()));
        McpRuntimeService runtimeService = new McpRuntimeService(resourceService, new FakeIntakeService(), new FakeGitlabRepositoryService());

        JsonNode result = resultOf(callTool(runtimeService, "list_mcp_targets", "{}"));

        JsonNode db = result.path("databaseTargets").get(0);
        assertEquals("BL000001", db.path("businessLineCode").asText(), "编码照旧");
        assertEquals("保费分期（BL000001）", db.path("businessLineLabel").asText());
        assertEquals("保费分期（BL000001）", db.path("businessLineLabels").get(0).asText());
        JsonNode shared = result.path("databaseTargets").get(1);
        assertEquals("", shared.path("businessLineLabel").asText(), "公共资源没有业务线");
        assertEquals(0, shared.path("businessLineLabels").size());
        assertEquals("保费分期（BL000001）", result.at("/serverTargets/0/businessLineLabel").asText());
    }

    @Test
    void aTargetBoundToSeveralLinesListsEveryLabelInTheSameOrder() throws Exception {
        Map<String, Object> shared = databaseTarget("db-shared", "BL000001");
        shared.put("businessLineCodes", List.of("BL000001", "BL000002", "BL000014"));
        McpResourceService resourceService = resourceService(new McpCatalogResponse(
                List.of(Map.of("code", "BL000001", "name", "保费分期", "gitlabGroupName", "scf", "involvedSystems", List.of(),
                        "globalSystems", List.of(), "enabled", true),
                        Map.of("code", "BL000002", "name", "账单管理", "gitlabGroupName", "ca-assets", "involvedSystems", List.of(),
                        "globalSystems", List.of(), "enabled", true)),
                List.of(Map.of("code", "prod", "name", "生产环境", "production", true, "enabled", true)),
                List.of(shared), List.of(), Map.of(), Map.of()));
        McpRuntimeService runtimeService = new McpRuntimeService(resourceService, new FakeIntakeService(), new FakeGitlabRepositoryService());

        JsonNode target = resultOf(callTool(runtimeService, "list_mcp_targets", "{}")).path("databaseTargets").get(0);

        assertEquals(List.of("保费分期（BL000001）", "账单管理（BL000002）", "BL000014"),
                objectMapper.convertValue(target.path("businessLineLabels"), List.class), "顺序与 businessLineCodes 一致，没有名称的只写编码");
    }
}
