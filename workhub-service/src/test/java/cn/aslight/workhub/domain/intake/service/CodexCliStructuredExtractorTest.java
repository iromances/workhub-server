package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.config.AiProperties;
import cn.aslight.workhub.service.ai.AiGatewayClient;
import cn.aslight.workhub.service.ai.AiGatewayRequest;
import cn.aslight.workhub.service.ai.AiGatewayResult;
import cn.aslight.workhub.service.attachment.AttachmentService;
import cn.aslight.workhub.model.intake.IntakeAttachmentSummary;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.intake.IntakeStructuredData;
import cn.aslight.workhub.model.intake.IntakeStructuredField;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CodexCliStructuredExtractorTest {

    @Test
    @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named = "workhub.rp.sample", matches = ".+")
    void realRpAndDocxSummariesShouldReachAiPrompt() throws Exception {
        byte[] rp = java.nio.file.Files.readAllBytes(Path.of(System.getProperty("workhub.rp.sample")));
        byte[] docx;
        try (var document = new org.apache.poi.xwpf.usermodel.XWPFDocument();
             var output = new java.io.ByteArrayOutputStream()) {
            document.createParagraph().createRun().setText("需求名称：提前买断与回购优化");
            document.write(output);
            docx = output.toByteArray();
        }
        var attachments = List.of(
                new AttachmentService.AttachmentFileContext(1L, "附件", "原型.rp", null, "application/octet-stream", rp, (long) rp.length, null),
                new AttachmentService.AttachmentFileContext(2L, "附件", "需求.docx", null, "application/octet-stream", docx, (long) docx.length, null));
        var batch = new cn.aslight.workhub.service.attachment.AttachmentTextExtractionService().extractSummaries(attachments);
        assertEquals(2, batch.summaries().size());
        var extractor = new CodexCliStructuredExtractor(new RecordingAiGatewayClient(), new ObjectMapper());
        var invocation = extractor.buildInvocation("需求录入", "", attachments, batch.summaries());
        assertTrue(joinedVariables(invocation.variables()).contains("回购限制"));
        assertTrue(joinedVariables(invocation.variables()).contains("逾期账单未还总额"));
        assertTrue(joinedVariables(invocation.variables()).contains("需求名称：提前买断与回购优化"));
        assertTrue(batch.warnings().getFirst().contains("图片、交互及部分备注未识别"));
    }

    @Test
    void buildInvocation_shouldAddImageAsInputAndTextSummaryIntoPrompt() {
        RecordingAiGatewayClient aiGatewayClient = new RecordingAiGatewayClient();
        CodexCliStructuredExtractor extractor = new CodexCliStructuredExtractor(
                aiGatewayClient,
                new ObjectMapper()
        );
        List<AttachmentService.AttachmentFileContext> attachments = List.of(
                new AttachmentService.AttachmentFileContext(1L, "截图", "approval.png", "/tmp/workhub-test/approval.png", "image/png"),
                new AttachmentService.AttachmentFileContext(2L, "附件", "requirement.docx", "/tmp/workhub-test/requirement.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document")
        );
        List<IntakeAttachmentSummary> summaries = List.of(
                new IntakeAttachmentSummary("requirement.docx", "DOCX", "需求名称：绑卡需求\n预估工时：2d")
        );

        CodexCliStructuredExtractor.CodexCliInvocation invocation = extractor.buildInvocation(
                "企业微信审批",
                "审批编号：202603250009",
                attachments,
                summaries
        );

        assertTrue(invocation.imagePaths().contains("/tmp/workhub-test/approval.png"));
        assertTrue(invocation.addDirs().contains("/tmp/workhub-test"));
        assertTrue(joinedVariables(invocation.variables()).contains("非图片附件文本摘要"));
        assertTrue(joinedVariables(invocation.variables()).contains("requirement.docx"));
        assertTrue(joinedVariables(invocation.variables()).contains("需求名称：绑卡需求"));

        CodexCliStructuredExtractor.CodexCliExtractionResult result = extractor.extract(
                "企业微信审批",
                "审批编号：202603250009",
                attachments,
                summaries
        );

        assertTrue(result.attempted());
        assertEquals("intake.structured.extract", aiGatewayClient.capturedRequest.useCaseCode());
    }

    @Test
    void verifiedOperationsAsksOnlyForTheMissingName() {
        var gateway = new RecordingAiGatewayClient();
        var json = new ObjectMapper();
        var extractor = new CodexCliStructuredExtractor(gateway, json);
        extractor.extract("企业微信审批", "需求描述：导出已归档清单", List.of(), List.of(), true);
        var schema = json.readTree(gateway.capturedRequest.outputSchema());
        assertEquals(1, schema.path("properties").size());
        assertTrue(schema.path("properties").has("requirementName"));
        assertFalse(schema.path("additionalProperties").asBoolean());
        assertEquals("requirementName", schema.path("required").get(0).asString());
        var response = new CodexCliStructuredExtractor(new FixedOutputAiGatewayClient(
                "{\"requirementName\":\"导出已归档清单\"}"), json)
                .extract("企业微信审批", "需求描述：导出已归档清单", List.of(), List.of(), true);
        assertEquals("导出已归档清单", response.structuredData().requirementName());
    }

    @Test
    void extract_shouldFailClearlyWhenStructuredExtractionUseCaseIsMissing() {
        AiGatewayClient aiGatewayClient = mock(AiGatewayClient.class);
        when(aiGatewayClient.isConfigured("intake.structured.extract")).thenReturn(false);
        CodexCliStructuredExtractor extractor = new CodexCliStructuredExtractor(
                aiGatewayClient,
                new ObjectMapper()
        );

        CodexCliStructuredExtractor.CodexCliExtractionResult result = extractor.extract(
                "需求录入",
                "需求名称：测试需求",
                List.of(),
                List.of()
        );

        assertTrue(result.attempted());
        assertEquals("AI 场景未配置或已停用: intake.structured.extract", result.failureSummary());
    }

    @Test
    void buildCommand_shouldCarryConfiguredReasoningEffort() {
        AiProperties properties = new AiProperties();
        properties.getCodexCli().setEnabled(true);

        CodexCliClient client = new CodexCliClient(properties);
        List<String> command = client.buildCommand(
                new CodexCliClient.CodexCliRequest(
                        "intake.structured.extract",
                        Path.of("/tmp"),
                        List.of(),
                        List.of(),
                        "/tmp/schema.json",
                        "Return JSON"
                ),
                Path.of("/tmp/schema.json"),
                Path.of("/tmp/output.json"),
                new CodexCliClient.CodexCliExecutionOptions("codex", "gpt-5.5", "low", 600, true, true)
        );

        assertTrue(command.contains("-c"));
        assertTrue(command.contains("model_reasoning_effort=\"low\""));
        assertFalse(command.contains("Return JSON"));
    }

    @Test
    void buildCommand_shouldUseGatewaySceneConfigDirectly() {
        AiProperties properties = new AiProperties();
        CodexCliClient client = new CodexCliClient(properties);
        List<String> command = client.buildCommand(
                new CodexCliClient.CodexCliRequest(
                        "intake.structured.extract",
                        Path.of("/tmp"),
                        List.of(),
                        List.of(),
                        "/tmp/schema.json",
                        "Return JSON"
                ),
                Path.of("/tmp/schema.json"),
                Path.of("/tmp/output.json"),
                new CodexCliClient.CodexCliExecutionOptions("codex", "gpt-5.5", "xhigh", 600, true, true)
        );

        assertTrue(command.contains("gpt-5.5"));
        assertFalse(command.contains("gpt-5.3-codex"));
        assertTrue(command.contains("model_reasoning_effort=\"xhigh\""));
        assertFalse(command.contains("model_reasoning_effort=\"low\""));
    }

    @Test
    void buildCommand_shouldRejectMissingProviderCommandInsteadOfFallingBack() {
        CodexCliClient client = new CodexCliClient(new AiProperties());
        CodexCliClient.CodexCliRequest request = new CodexCliClient.CodexCliRequest(
                "intake.structured.extract",
                Path.of("/tmp"),
                List.of(),
                List.of(),
                "/tmp/schema.json",
                "Return JSON"
        );

        IllegalStateException exception = assertThrows(
                IllegalStateException.class,
                () -> client.buildCommand(
                        request,
                        Path.of("/tmp/schema.json"),
                        Path.of("/tmp/output.json"),
                        new CodexCliClient.CodexCliExecutionOptions(null, "gpt-5.5", "xhigh", 600, true, true)
                )
        );

        assertTrue(exception.getMessage().contains("CLI 命令"));
    }

    @Test
    void buildSqlDraftPrompt_shouldRequireReadonlySqlAndQuestionsForUnknownSchema() {
        RecordingAiGatewayClient aiGatewayClient = new RecordingAiGatewayClient();
        CodexCliSqlDraftGenerator generator = new CodexCliSqlDraftGenerator(
                aiGatewayClient,
                new ObjectMapper()
        );
        IntakeRecordEntity entity = new IntakeRecordEntity();
        entity.setId(1L);
        entity.setSourceType("需求截图附件录入");
        entity.setSourceChannel("需求录入");
        entity.setSenderName("ops-user");
        entity.setReceivedAt(LocalDateTime.of(2026, 4, 2, 10, 0));
        entity.setRawContent("导出 4 月支付失败订单");
        IntakeStructuredData structuredData = new IntakeStructuredData(
                "需求审批",
                "支付失败订单导出",
                "运维同学",
                null,
                "OPS-001",
                "2026/4/2 10:00",
                "数据提取/运维",
                null,
                null,
                "支付失败订单导出",
                "需要导出 4 月支付失败订单",
                null,
                "资产业务",
                "人工执行",
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                null,
                "资产业务",
                List.of(),
                List.of(new IntakeAttachmentSummary("说明.docx", "DOCX", "筛选条件：支付失败，时间为 4 月")),
                null
        );

        CodexCliSqlDraftGenerator.SqlDraftInvocation invocation = generator.buildInvocation(
                entity,
                structuredData,
                List.of(new AttachmentService.AttachmentFileContext(1L, "截图", "demand.png", "/tmp/workhub-sql/demand.png", "image/png"))
        );

        String renderedPrompt = cn.aslight.workhub.service.ai.TestPromptTemplates.render(
                "intake.sql-draft.generate", invocation.variables());
        assertTrue(renderedPrompt.contains("只能生成只读 SELECT 查询"));
        assertTrue(renderedPrompt.contains("questions"));
        assertTrue(renderedPrompt.contains("支付失败订单导出"));
        assertTrue(renderedPrompt.contains("筛选条件：支付失败"));
        assertTrue(invocation.imagePaths().contains("/tmp/workhub-sql/demand.png"));
        assertTrue(invocation.addDirs().contains("/tmp/workhub-sql"));

        CodexCliSqlDraftGenerator.SqlDraftGenerationResult result = generator.generate(
                entity,
                structuredData,
                List.of(new AttachmentService.AttachmentFileContext(1L, "截图", "demand.png", "/tmp/workhub-sql/demand.png", "image/png"))
        );

        assertTrue(result.succeeded());
        assertEquals("intake.sql-draft.generate", aiGatewayClient.capturedRequest.useCaseCode());
    }

    @Test
    void extract_shouldKeepApprovalCodeThatFollowsTheRule() {
        CodexCliStructuredExtractor extractor = extractorReturning("202611060003", "2026/11/6 10:29", "feature/guosheng_202611060003");

        CodexCliStructuredExtractor.CodexCliExtractionResult result = extractor.extract("需求录入", "业务线：嘉泰租赁资产保理", List.of(), List.of());

        assertEquals("202611060003", result.structuredData().approvalCode());
        assertEquals(null, result.approvalCodeIssue());
        assertEquals("feature/guosheng_202611060003", result.structuredData().developmentBranchName());
        assertEquals("202611060003", fieldValue(result, "审批编号"));
    }

    @Test
    void extract_shouldDropApprovalCodeReadWithAnExtraZero() {
        CodexCliStructuredExtractor extractor = extractorReturning("2026110600003", "2026/11/6 10:29", "feature/guosheng_2026110600003");

        CodexCliStructuredExtractor.CodexCliExtractionResult result = extractor.extract("需求录入", "业务线：嘉泰租赁资产保理", List.of(), List.of());

        assertEquals(null, result.structuredData().approvalCode());
        assertEquals("", fieldValue(result, "审批编号"));
        assertEquals("", fieldValue(result, "推荐研发分支"));
        assertEquals(null, result.structuredData().developmentBranchName());
        assertEquals("国胜项目-系统迭代需求1104", result.structuredData().requirementName());
        assertEquals("审批编号识别为「2026110600003」，共 13 位，应为 12 位数字，未采用该编号。按规则推断可能为「202611060003」，"
                + "请对照截图核对后手工填写", result.approvalCodeIssue());
        assertFalse(result.approvalCodeIssue().contains("Codex CLI"));
    }

    @Test
    void extract_shouldDropApprovalCodeThatDisagreesWithSubmittedTime() {
        CodexCliStructuredExtractor extractor = extractorReturning("202611070003", "2026/11/6 10:29", null);

        CodexCliStructuredExtractor.CodexCliExtractionResult result = extractor.extract("需求录入", "业务线：嘉泰租赁资产保理", List.of(), List.of());

        assertEquals(null, result.structuredData().approvalCode());
        assertEquals("审批编号识别为「202611070003」，前 8 位与提交时间「2026/11/6」不一致，未采用该编号。"
                + "请对照截图核对后手工填写审批编号", result.approvalCodeIssue());
    }

    @Test
    void extract_shouldOnlyCheckLengthWhenSubmittedTimeIsMissing() {
        CodexCliStructuredExtractor extractor = extractorReturning("2026110600003", null, null);

        CodexCliStructuredExtractor.CodexCliExtractionResult result = extractor.extract("需求录入", "业务线：嘉泰租赁资产保理", List.of(), List.of());

        assertEquals(null, result.structuredData().approvalCode());
        assertEquals("审批编号识别为「2026110600003」，共 13 位，应为 12 位数字，未采用该编号。请对照截图核对后手工填写审批编号",
                result.approvalCodeIssue());
    }

    @Test
    void extract_shouldNotFailWhenThereIsNoScreenshotAndNoApprovalCode() {
        CodexCliStructuredExtractor extractor = extractorReturning(null, "2026/11/6 10:29", null);

        CodexCliStructuredExtractor.CodexCliExtractionResult result = extractor.extract("需求录入", "业务线：嘉泰租赁资产保理", List.of(), List.of());

        assertEquals(null, result.structuredData().approvalCode());
        assertEquals(null, result.approvalCodeIssue());
        assertEquals(null, result.failureSummary());
    }

    @Test
    void extract_shouldFailWhenScreenshotYieldsNoApprovalCode() {
        CodexCliStructuredExtractor extractor = extractorReturning(null, "2026/11/6 10:29", "feature/guosheng_20261106");
        List<AttachmentService.AttachmentFileContext> screenshot = List.of(
                new AttachmentService.AttachmentFileContext(1L, "截图", "image.png", "/tmp/workhub-test/image.png", "image/png"));

        CodexCliStructuredExtractor.CodexCliExtractionResult result = extractor.extract(
                "需求录入", "业务线：嘉泰租赁资产保理", screenshot, List.of());

        assertEquals(ApprovalCodeRule.MISSING_CODE_FAILURE, result.failureSummary());
        assertEquals(null, result.approvalCodeIssue());
        // 没读出编号时这次识别的结果整体不采用，与其他识别失败一致。
        assertEquals(null, result.structuredData());
    }

    private static CodexCliStructuredExtractor extractorReturning(String approvalCode, String submittedTime, String branchName) {
        java.util.Map<String, Object> output = new java.util.LinkedHashMap<>();
        output.put("category", "系统开发");
        output.put("approvalCode", approvalCode);
        output.put("submittedTime", submittedTime);
        output.put("requirementType", "研发需求");
        output.put("developmentBranchName", branchName);
        output.put("requirementName", "国胜项目-系统迭代需求1104");
        output.put("fields", java.util.Arrays.asList(
                new IntakeStructuredField("审批编号", approvalCode == null ? "" : approvalCode),
                new IntakeStructuredField("提交时间", submittedTime == null ? "" : submittedTime),
                new IntakeStructuredField("需求名称", "国胜项目-系统迭代需求1104"),
                new IntakeStructuredField("推荐研发分支", branchName == null ? "" : branchName)));
        return new CodexCliStructuredExtractor(
                new FixedOutputAiGatewayClient(new ObjectMapper().writeValueAsString(output)), new ObjectMapper());
    }

    private static String fieldValue(CodexCliStructuredExtractor.CodexCliExtractionResult result, String label) {
        return result.structuredData().fields().stream()
                .filter(field -> label.equals(field.label()))
                .map(IntakeStructuredField::value)
                .findFirst()
                .orElse(null);
    }

    private static String joinedVariables(java.util.Map<String, Object> variables) {
        StringBuilder joined = new StringBuilder();
        for (Object value : variables.values()) {
            joined.append(String.valueOf(value)).append('\n');
        }
        return joined.toString();
    }

    private static class RecordingAiGatewayClient implements AiGatewayClient {

        private AiGatewayRequest capturedRequest;

        @Override
        public boolean isConfigured(String useCaseCode) {
            return true;
        }

        @Override
        public AiGatewayResult execute(AiGatewayRequest request) {
            return executeStructured(request);
        }

        @Override
        public AiGatewayResult executeStructured(AiGatewayRequest request) {
            this.capturedRequest = request;
            if ("intake.structured.extract".equals(request.useCaseCode())) {
                return AiGatewayResult.succeeded("""
                        {
                          "category": "需求审批",
                          "fields": []
                        }
                        """, "test-provider", "test-model", 1L);
            }
            if ("intake.sql-draft.generate".equals(request.useCaseCode())) {
                return AiGatewayResult.succeeded("""
                        {
                          "dialect": "MySQL",
                          "sql": "SELECT 1",
                          "explanation": "查询示例",
                          "parameters": [],
                          "assumptions": [],
                          "questions": [],
                          "riskWarnings": []
                        }
                        """, "test-provider", "test-model", 1L);
            }
            return AiGatewayResult.failed("unexpected useCaseCode", null, null, 1L);
        }

        @Override
        public AiGatewayResult probe(Long providerId, String model) {
            return AiGatewayResult.failed("not supported", null, model, 1L);
        }
    }

    /** 模型输出由测试给定的网关。 */
    private static class FixedOutputAiGatewayClient implements AiGatewayClient {

        private final String output;

        private FixedOutputAiGatewayClient(String output) {
            this.output = output;
        }

        @Override
        public boolean isConfigured(String useCaseCode) {
            return true;
        }

        @Override
        public AiGatewayResult execute(AiGatewayRequest request) {
            return executeStructured(request);
        }

        @Override
        public AiGatewayResult executeStructured(AiGatewayRequest request) {
            return AiGatewayResult.succeeded(output, "test-provider", "test-model", 1L);
        }

        @Override
        public AiGatewayResult probe(Long providerId, String model) {
            return AiGatewayResult.failed("not supported", null, model, 1L);
        }
    }
}
