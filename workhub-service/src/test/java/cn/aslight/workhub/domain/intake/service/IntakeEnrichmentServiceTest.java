package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.service.attachment.AttachmentService;
import cn.aslight.workhub.service.attachment.AttachmentTextExtractionService;
import cn.aslight.workhub.model.intake.IntakeAttachmentSummary;
import cn.aslight.workhub.model.intake.IntakeStructuredData;
import cn.aslight.workhub.model.intake.IntakeStructuredField;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.Executor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class IntakeEnrichmentServiceTest {

    @Test
    void directoryFailureMustNotChangeSuccessfulRecognitionToFailed() {
        IntakeMapper mapper = mock(IntakeMapper.class);
        var attachments = mock(AttachmentService.class);
        var extraction = mock(AttachmentTextExtractionService.class);
        var codex = mock(CodexCliStructuredExtractor.class);
        var folders = mock(RequirementFolderService.class);
        var entity = new IntakeRecordEntity();
        entity.setId(7L);
        entity.setRequirementName("已识别需求");
        when(mapper.findById(7L)).thenReturn(entity);
        when(extraction.extractSummaries(any())).thenReturn(
                new AttachmentTextExtractionService.AttachmentExtractionBatch(List.of(), List.of()));
        when(codex.extract(any(), any(), any(), any())).thenReturn(
                new CodexCliStructuredExtractor.CodexCliExtractionResult(false, null, null));
        org.mockito.Mockito.doThrow(new IllegalStateException("模拟磁盘故障"))
                .when(folders).scheduleMaterialExport(7L);
        var service = new IntakeEnrichmentService(mapper,
                mock(cn.aslight.workhub.dao.intake.IntakeStructuredFieldMapper.class),
                attachments, extraction, new IntakeStructuredDataExtractor(),
                new IntakeStructuredFieldNormalizer(), codex, Runnable::run, new ObjectMapper(), folders,
                mock(PlatformTransactionManager.class));

        service.enrichUploadedIntake(7L, "上传", "需求名称：已识别需求");

        verify(folders).scheduleMaterialExport(7L);
        verify(mapper).updateStructuredDataAndEnrichment(eq(7L), any(), any(),
                eq(IntakeEnrichmentStatus.SUCCEEDED), any(), any());
        verify(mapper, org.mockito.Mockito.never()).updateEnrichmentState(eq(7L),
                eq(IntakeEnrichmentStatus.FAILED), any(), any(), any());
    }

    @Test
    void scheduleUploadedEnrichment_shouldTransitPendingRunningAndSucceeded() throws Exception {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        AttachmentTextExtractionService attachmentTextExtractionService = mock(AttachmentTextExtractionService.class);
        IntakeStructuredDataExtractor structuredDataExtractor = mock(IntakeStructuredDataExtractor.class);
        CodexCliStructuredExtractor codexCliStructuredExtractor = mock(CodexCliStructuredExtractor.class);
        Executor executor = Runnable::run;

        RequirementFolderService folders = mock(RequirementFolderService.class);
        IntakeEnrichmentService service = new IntakeEnrichmentService(
                intakeMapper,
                mock(cn.aslight.workhub.dao.intake.IntakeStructuredFieldMapper.class),
                attachmentService,
                attachmentTextExtractionService,
                structuredDataExtractor,
                new IntakeStructuredFieldNormalizer(),
                codexCliStructuredExtractor,
                executor,
                new ObjectMapper(),
                folders,
                mock(PlatformTransactionManager.class)
        );

        IntakeRecordEntity entity = new IntakeRecordEntity();
        entity.setId(7L);
        entity.setApprovalCode("202603240005");
        entity.setSubmittedAt(LocalDateTime.of(2026, 3, 24, 11, 54));
        entity.setRequirementType("研发需求");
        entity.setRequirementDigest("原始需求");
        entity.setRequirementName("原始需求");
        entity.setDemandStatus(null);
        when(intakeMapper.findById(7L)).thenReturn(entity);

        List<AttachmentService.AttachmentFileContext> attachments = List.of(
                new AttachmentService.AttachmentFileContext(1L, "附件", "requirement.docx", "/tmp/requirement.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document")
        );
        when(attachmentService.listIntakeFileContexts(7L)).thenReturn(attachments);

        AttachmentTextExtractionService.AttachmentExtractionBatch extractionBatch =
                new AttachmentTextExtractionService.AttachmentExtractionBatch(
                        List.of(new IntakeAttachmentSummary("requirement.docx", "DOCX", "需求名称：增强后的需求\n预估工时：2d")),
                        List.of()
                );
        when(attachmentTextExtractionService.extractSummaries(attachments)).thenReturn(extractionBatch);

        when(structuredDataExtractor.extract(any())).thenReturn(new IntakeStructuredData(
                "需求审批",
                null,
                null,
                null,
                null,
                null,
                "研发需求",
                null,
                        null,
                "新增分账核验规则并改造接口",
                "里易二轮车换电项目迭代优化（三期）——新增分账核验规则",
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
                List.of(new IntakeStructuredField("需求名称", "增强后的需求")),
                List.of(),
                null
        ));

        when(codexCliStructuredExtractor.extract(eq("企业微信审批"), eq("审批编号：A-001"), eq(attachments), eq(extractionBatch.summaries())))
                .thenReturn(new CodexCliStructuredExtractor.CodexCliExtractionResult(false, null, null));

        service.scheduleUploadedEnrichment(7L, "企业微信审批", "审批编号：A-001");

        InOrder inOrder = inOrder(intakeMapper, folders);
        inOrder.verify(intakeMapper).updateEnrichmentState(eq(7L), eq(IntakeEnrichmentStatus.PENDING), eq(null), eq(null), any(LocalDateTime.class));
        inOrder.verify(intakeMapper).updateEnrichmentState(eq(7L), eq(IntakeEnrichmentStatus.RUNNING), eq(null), eq(null), any(LocalDateTime.class));
        ArgumentCaptor<IntakeRecordEntity> entityCaptor = ArgumentCaptor.forClass(IntakeRecordEntity.class);
        inOrder.verify(intakeMapper).updateFormalFields(entityCaptor.capture());
        inOrder.verify(intakeMapper).updateStructuredDataAndEnrichment(
                eq(7L),
                any(String.class),
                eq("已收录"),
                eq(IntakeEnrichmentStatus.SUCCEEDED),
                eq(null),
                any(LocalDateTime.class)
        );
        inOrder.verify(folders).scheduleMaterialExport(7L);
        assertEquals("feature/liyi_ebike_split_202603240005", entityCaptor.getValue().getDevelopmentBranchName());
        verify(codexCliStructuredExtractor).extract("企业微信审批", "审批编号：A-001", attachments, extractionBatch.summaries());
    }

    @Test
    void scheduleUploadedEnrichment_shouldHoldRequirementWhenApprovalCodeIsNotAdopted() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        AttachmentTextExtractionService extraction = mock(AttachmentTextExtractionService.class);
        CodexCliStructuredExtractor codex = mock(CodexCliStructuredExtractor.class);
        RequirementFolderService folders = mock(RequirementFolderService.class);
        var fields = mock(cn.aslight.workhub.dao.intake.IntakeStructuredFieldMapper.class);
        var service = new IntakeEnrichmentService(intakeMapper, fields, attachmentService, extraction,
                new IntakeStructuredDataExtractor(), new IntakeStructuredFieldNormalizer(), codex, Runnable::run,
                new ObjectMapper(), folders, mock(PlatformTransactionManager.class));

        IntakeRecordEntity entity = new IntakeRecordEntity();
        entity.setId(276L);
        when(intakeMapper.findById(276L)).thenReturn(entity);
        List<AttachmentService.AttachmentFileContext> attachments = List.of(
                new AttachmentService.AttachmentFileContext(500L, "截图", "image.png", "/tmp/image.png", "image/png")
        );
        when(attachmentService.listIntakeFileContexts(276L)).thenReturn(attachments);
        when(extraction.extractSummaries(attachments)).thenReturn(
                new AttachmentTextExtractionService.AttachmentExtractionBatch(List.of(), List.of("附件文本提取超时")));
        String issue = "审批编号识别为「2026110600003」，共 13 位，应为 12 位数字，未采用该编号。按规则推断可能为「202611060003」，"
                + "请对照截图核对后手工填写";
        when(codex.extract(eq("需求录入"), any(), eq(attachments), eq(List.of()))).thenReturn(
                CodexCliStructuredExtractor.CodexCliExtractionResult.succeeded(new IntakeStructuredData(
                        "系统开发",
                        "韩勇的系统开发_3.0",
                        "韩勇",
                        null,
                        null,
                        "2026/11/6 10:29",
                        "研发需求",
                        null,
                        null,
                        "国胜项目迭代",
                        "国胜项目-系统迭代需求1104 (2)",
                        "包含5项变更",
                        "风险管理部",
                        "嘉泰租赁资产保理",
                        "BL000009",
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
                        List.of(
                                new IntakeStructuredField("审批编号", ""),
                                new IntakeStructuredField("需求名称", "国胜项目-系统迭代需求1104 (2)")
                        ),
                        List.of(),
                        null
                ), issue));

        service.scheduleUploadedEnrichment(276L, "需求录入", "业务线：嘉泰租赁资产保理");

        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(intakeMapper).updateStructuredDataAndEnrichment(eq(276L), json.capture(), eq(null),
                eq(IntakeEnrichmentStatus.UNVERIFIED), eq(issue + "；附件文本提取超时"), any(LocalDateTime.class));
        verify(folders, org.mockito.Mockito.never()).scheduleMaterialExport(anyLong());
        ArgumentCaptor<IntakeRecordEntity> saved = ArgumentCaptor.forClass(IntakeRecordEntity.class);
        verify(intakeMapper).updateFormalFields(saved.capture());
        assertEquals(null, saved.getValue().getApprovalCode());
        assertEquals("国胜项目-系统迭代需求1104 (2)", saved.getValue().getRequirementName());
        // 分支名按提交日期生成，不带未被采用的编号。
        assertTrue(saved.getValue().getDevelopmentBranchName().endsWith("_20261106"));
        assertFalse(json.getValue().contains("2026110600003"));
        assertFalse(json.getValue().contains("Codex CLI"));
    }

    @Test
    void scheduleUploadedEnrichment_shouldFailWhenScreenshotYieldsNoApprovalCode() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        AttachmentTextExtractionService extraction = mock(AttachmentTextExtractionService.class);
        CodexCliStructuredExtractor codex = mock(CodexCliStructuredExtractor.class);
        RequirementFolderService folders = mock(RequirementFolderService.class);
        var fields = mock(cn.aslight.workhub.dao.intake.IntakeStructuredFieldMapper.class);
        var service = new IntakeEnrichmentService(intakeMapper, fields, attachmentService, extraction,
                new IntakeStructuredDataExtractor(), new IntakeStructuredFieldNormalizer(), codex, Runnable::run,
                new ObjectMapper(), folders, mock(PlatformTransactionManager.class));

        IntakeRecordEntity entity = new IntakeRecordEntity();
        entity.setId(276L);
        when(intakeMapper.findById(276L)).thenReturn(entity);
        List<AttachmentService.AttachmentFileContext> attachments = List.of(
                new AttachmentService.AttachmentFileContext(500L, "截图", "image.png", "/tmp/image.png", "image/png")
        );
        when(attachmentService.listIntakeFileContexts(276L)).thenReturn(attachments);
        when(extraction.extractSummaries(attachments)).thenReturn(
                new AttachmentTextExtractionService.AttachmentExtractionBatch(List.of(), List.of("附件文本提取超时")));
        when(codex.extract(eq("需求录入"), any(), eq(attachments), eq(List.of()))).thenReturn(
                CodexCliStructuredExtractor.CodexCliExtractionResult.failed(ApprovalCodeRule.MISSING_CODE_FAILURE));

        service.scheduleUploadedEnrichment(276L, "需求录入", "业务线：嘉泰租赁资产保理");

        // 识别按失败处理；失败原因排在错误摘要最前面，不被附件告警挤掉。
        verify(intakeMapper).updateStructuredDataAndEnrichment(eq(276L), any(), eq(null),
                eq(IntakeEnrichmentStatus.FAILED), eq(ApprovalCodeRule.MISSING_CODE_FAILURE + "；附件文本提取超时"),
                any(LocalDateTime.class));
        verify(folders, org.mockito.Mockito.never()).scheduleMaterialExport(anyLong());
        ArgumentCaptor<IntakeRecordEntity> saved = ArgumentCaptor.forClass(IntakeRecordEntity.class);
        verify(intakeMapper).updateFormalFields(saved.capture());
        assertEquals(null, saved.getValue().getApprovalCode());
    }

    @Test
    void scheduleUploadedEnrichment_shouldMarkFailedWhenCodexFailsEvenIfAttachmentParserProducedData() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        AttachmentTextExtractionService attachmentTextExtractionService = mock(AttachmentTextExtractionService.class);
        IntakeStructuredDataExtractor structuredDataExtractor = mock(IntakeStructuredDataExtractor.class);
        CodexCliStructuredExtractor codexCliStructuredExtractor = mock(CodexCliStructuredExtractor.class);
        Executor executor = Runnable::run;

        IntakeEnrichmentService service = new IntakeEnrichmentService(
                intakeMapper,
                attachmentService,
                attachmentTextExtractionService,
                structuredDataExtractor,
                codexCliStructuredExtractor,
                executor,
                new ObjectMapper(),
                mock(PlatformTransactionManager.class)
        );

        IntakeRecordEntity entity = new IntakeRecordEntity();
        entity.setId(10L);
        entity.setStructuredDataJson(null);
        entity.setDemandStatus(null);
        when(intakeMapper.findById(10L)).thenReturn(entity);

        List<AttachmentService.AttachmentFileContext> attachments = List.of(
                new AttachmentService.AttachmentFileContext(1L, "附件", "requirement.docx", "/tmp/requirement.docx", "application/vnd.openxmlformats-officedocument.wordprocessingml.document")
        );
        when(attachmentService.listIntakeFileContexts(10L)).thenReturn(attachments);

        AttachmentTextExtractionService.AttachmentExtractionBatch extractionBatch =
                new AttachmentTextExtractionService.AttachmentExtractionBatch(
                        List.of(new IntakeAttachmentSummary("requirement.docx", "DOCX", "申请人：顾佳青\n需求描述：趣学呗变更平台主体账户信息")),
                        List.of()
                );
        when(attachmentTextExtractionService.extractSummaries(attachments)).thenReturn(extractionBatch);
        when(structuredDataExtractor.extract(any())).thenReturn(new IntakeStructuredData(
                "需求审批",
                null,
                "顾佳青",
                null,
                null,
                null,
                "研发需求",
                null,
                null,
                "趣学呗主体账户变更",
                null,
                "趣学呗需要调整平台收款账户。",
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
                List.of(new IntakeStructuredField("申请人", "顾佳青")),
                List.of(),
                null
        ));
        when(codexCliStructuredExtractor.extract(eq("需求录入"), eq("需求截图：image.png"), eq(attachments), eq(extractionBatch.summaries())))
                .thenReturn(new CodexCliStructuredExtractor.CodexCliExtractionResult(true, null, "Codex CLI 执行失败"));

        service.scheduleUploadedEnrichment(10L, "需求录入", "需求截图：image.png");

        verify(intakeMapper).updateFormalFields(any(IntakeRecordEntity.class));
        verify(intakeMapper).updateStructuredDataAndEnrichment(
                eq(10L),
                any(String.class),
                eq(null),
                eq(IntakeEnrichmentStatus.FAILED),
                eq("Codex CLI 执行失败"),
                any(LocalDateTime.class)
        );
    }

    @Test
    void scheduleUploadedEnrichment_shouldMarkFailedWhenCodexFailsAndNoMeaningfulDataProduced() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        AttachmentTextExtractionService attachmentTextExtractionService = mock(AttachmentTextExtractionService.class);
        IntakeStructuredDataExtractor structuredDataExtractor = mock(IntakeStructuredDataExtractor.class);
        CodexCliStructuredExtractor codexCliStructuredExtractor = mock(CodexCliStructuredExtractor.class);
        Executor executor = Runnable::run;

        IntakeEnrichmentService service = new IntakeEnrichmentService(
                intakeMapper,
                attachmentService,
                attachmentTextExtractionService,
                structuredDataExtractor,
                codexCliStructuredExtractor,
                executor,
                new ObjectMapper(),
                mock(PlatformTransactionManager.class)
        );

        IntakeRecordEntity entity = new IntakeRecordEntity();
        entity.setId(9L);
        entity.setStructuredDataJson(null);
        entity.setDemandStatus(null);
        when(intakeMapper.findById(9L)).thenReturn(entity);
        when(attachmentService.listIntakeFileContexts(9L)).thenReturn(List.of());
        when(attachmentTextExtractionService.extractSummaries(List.of()))
                .thenReturn(new AttachmentTextExtractionService.AttachmentExtractionBatch(List.of(), List.of()));
        when(structuredDataExtractor.extract(any())).thenReturn(null);
        when(codexCliStructuredExtractor.extract(eq("需求截图录入"), eq("需求截图：test.png"), eq(List.of()), eq(List.of())))
                .thenReturn(new CodexCliStructuredExtractor.CodexCliExtractionResult(true, null, "Codex CLI 解析超时"));

        service.scheduleUploadedEnrichment(9L, "需求截图录入", "需求截图：test.png");

        verify(intakeMapper).updateFormalFields(any(IntakeRecordEntity.class));
        verify(intakeMapper).updateStructuredDataAndEnrichment(
                eq(9L),
                any(String.class),
                eq(null),
                eq(IntakeEnrichmentStatus.FAILED),
                eq("Codex CLI 解析超时"),
                any(LocalDateTime.class)
        );
    }
}
