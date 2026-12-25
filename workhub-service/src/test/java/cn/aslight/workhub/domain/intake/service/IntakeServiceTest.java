package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.intake.IntakeHistoryMapper;
import cn.aslight.workhub.dao.intake.IntakeWorkItemRelationMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.intake.IntakeBusinessLineUpdateRequest;
import cn.aslight.workhub.model.intake.IntakeDevelopmentBranchRequest;
import cn.aslight.workhub.model.intake.IntakeHistoryEntity;
import cn.aslight.workhub.model.intake.IntakePauseRequest;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.intake.IntakeRequirementTypeUpdateRequest;
import cn.aslight.workhub.model.intake.IntakeSqlDraft;
import cn.aslight.workhub.model.intake.IntakeStageActionRequest;
import cn.aslight.workhub.model.intake.IntakeUploadRequest;
import cn.aslight.workhub.model.intake.IntakeZentaoLinkRequest;
import cn.aslight.workhub.model.intake.IntakeSummaryResponse;
import cn.aslight.workhub.model.intake.WecomApproval;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.service.attachment.AttachmentService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;
import org.springframework.mock.web.MockMultipartFile;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class IntakeServiceTest {

    @Test
    void approvalKeepsOnlyDisplayNoticesAlongsideRealFiles() {
        IntakeMapper mapper = mock(IntakeMapper.class);
        AttachmentService files = mock(AttachmentService.class);
        ObjectMapper json = new ObjectMapper();
        IntakeService service = new IntakeService(mapper, mock(IntakeHistoryMapper.class), files,
                new IntakeStructuredDataExtractor(), mock(IntakeEnrichmentService.class),
                mock(CodexCliSqlDraftGenerator.class), json);
        when(mapper.insert(any())).thenAnswer(call -> {
            IntakeRecordEntity row = call.getArgument(0);
            row.setId(323L);
            when(mapper.findById(323L)).thenReturn(row);
            return 1;
        });
        var notices = List.of(
                new WecomApproval.AttachmentNotice(2, "归档.zip", WecomApprovalContent.OVERSIZED_NOTE),
                new WecomApproval.AttachmentNotice(3, "归档.zip", WecomApprovalContent.OVERSIZED_NOTE));
        var summary = new WecomApproval.Summary("202612170001", "DEVELOPMENT", "研发需求", 1766200000L,
                2, "张三", false);
        var preview = new WecomApproval.Preview(summary, "研发部", List.of(), List.of(), List.of(),
                List.of("清单.xlsx", "归档.zip", "归档.zip"), "fingerprint", notices);
        var source = new WecomApprovalService.Source("WECOM:demo:202612170001", preview, List.of(
                new WecomApprovalParser.Media("private-1", "清单.xlsx"),
                new WecomApprovalParser.Media("private-2", "归档.zip"),
                new WecomApprovalParser.Media("private-3", "归档.zip")));
        var request = new WecomApproval.Import(summary.approvalCode(), preview.fingerprint(), "BL_TEST",
                "owner", null, null);
        var file = new WecomApprovalClient.Download("清单.xlsx", "application/octet-stream", new byte[]{1});
        var detail = service.saveApproval(request, "admin", source, List.of(file));

        verify(files).saveIntakeAttachment(any(), any(), any(), any());
        verify(files).saveIntakeAttachment(323L, file.filename(), file.contentType(), file.bytes());
        assertEquals(notices, detail.attachmentNotices());
        var stored = mapper.findById(323L);
        assertEquals(json.writeValueAsString(notices), stored.getWecomAttachmentNoticesJson());
        stored.setRawContent("企微附件：无关的展示文字");
        stored.setStructuredDataJson("{\"attachmentSummaries\":[]}");
        assertEquals(notices, service.detail(323L).attachmentNotices());
    }

    @Test
    void oldAndMalformedNoticesDoNotCreateFakeAttachmentsOrBlockDetails() {
        IntakeMapper mapper = mock(IntakeMapper.class);
        IntakeService service = identityService(mapper, mock(IntakeHistoryMapper.class));
        var row = importedIntake("企微审批导入", "张三", "研发部", null, "企微附件：仅有原文.zip");
        when(mapper.findById(323L)).thenReturn(row);
        assertEquals(List.of(), service.detail(323L).attachmentNotices());

        for (String invalid : List.of("invalid", "[null]", "[{}]")) {
            row.setWecomAttachmentNoticesJson(invalid);
            var detail = service.detail(323L);
            assertEquals(List.of(), detail.attachmentNotices());
            assertTrue(detail.attachments().isEmpty());
        }
    }

    @Test
    void initialUploadDefersExportWhileAppendedAndReplacedMaterialsScheduleExport() {
        IntakeMapper mapper = mock(IntakeMapper.class);
        AttachmentService attachments = mock(AttachmentService.class);
        RequirementFolderService folders = mock(RequirementFolderService.class);
        IntakeEnrichmentService enrichment = mock(IntakeEnrichmentService.class);
        IntakeService service = new IntakeService(
                mapper,
                mock(IntakeHistoryMapper.class),
                mock(IntakeWorkItemRelationMapper.class),
                mock(cn.aslight.workhub.dao.intake.IntakeTodoMapper.class),
                mock(cn.aslight.workhub.dao.intake.IntakeStructuredFieldMapper.class),
                null,
                attachments,
                new IntakeStructuredDataExtractor(),
                new IntakeStructuredFieldNormalizer(),
                enrichment,
                mock(CodexCliSqlDraftGenerator.class),
                null,
                new ObjectMapper(),
                folders
        );
        doAnswer(invocation -> {
            IntakeRecordEntity entity = invocation.getArgument(0);
            entity.setId(1001L);
            when(mapper.findById(1001L)).thenReturn(entity);
            return 1;
        }).when(mapper).insert(any(IntakeRecordEntity.class));
        IntakeUploadRequest request = new IntakeUploadRequest();
        request.setSenderName("张三");
        request.setDevelopmentOwnerUserName("lisi");
        request.setRawContent("需求名称：材料导出测试");
        var file = new MockMultipartFile("attachments", "需求.txt", "text/plain", new byte[]{1, 2});
        var material = new cn.aslight.workhub.model.attachment.AttachmentResponse(
                11L, "附件", "需求.txt", "text/plain", "/download", false, LocalDateTime.now());
        when(attachments.replaceIntakeMaterial(1001L, 11L, file))
                .thenReturn(new AttachmentService.AttachmentReplaceResult(material, material));

        service.createUploaded(request, List.of(), List.of(file));
        verify(folders, never()).scheduleMaterialExport(any());
        service.appendAttachments(1001L, List.of(), List.of(file), "admin");
        service.replaceAttachment(1001L, 11L, file, "admin");

        var order = org.mockito.Mockito.inOrder(attachments, folders, enrichment);
        order.verify(attachments).saveIntakeFiles(1001L, List.of(), List.of(file));
        order.verify(enrichment).scheduleUploadedEnrichment(eq(1001L), any(), any());
        order.verify(attachments).appendIntakeFiles(1001L, List.of(), List.of(file));
        order.verify(folders).scheduleMaterialExport(1001L);
        order.verify(attachments).replaceIntakeMaterial(1001L, 11L, file);
        order.verify(folders).scheduleMaterialExport(1001L);
        verify(folders, org.mockito.Mockito.times(2)).scheduleMaterialExport(1001L);
    }

    @Test
    void createUploaded_shouldDefaultPriorityToMedium() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeEnrichmentService intakeEnrichmentService = mock(IntakeEnrichmentService.class);
        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                attachmentService,
                new IntakeStructuredDataExtractor(),
                intakeEnrichmentService,
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );
        ArgumentCaptor<IntakeRecordEntity> entityCaptor = ArgumentCaptor.forClass(IntakeRecordEntity.class);
        doAnswer(invocation -> {
            IntakeRecordEntity entity = invocation.getArgument(0);
            entity.setId(1001L);
            when(intakeMapper.findById(1001L)).thenReturn(entity);
            return 1;
        }).when(intakeMapper).insert(any(IntakeRecordEntity.class));
        when(attachmentService.listIntakeAttachments(1001L)).thenReturn(List.of());
        when(intakeHistoryMapper.findRecentByIntakeId(1001L, 20)).thenReturn(List.of());
        IntakeUploadRequest request = new IntakeUploadRequest();
        request.setSenderName("张三");
        request.setDevelopmentOwnerUserName("lisi");
        request.setRawContent("需求类型：研发需求\n需求名称：默认优先级测试");

        service.createUploaded(request, List.of(), List.of());

        verify(intakeMapper).insert(entityCaptor.capture());
        assertEquals("中", entityCaptor.getValue().getPriority());
    }

    @Test
    void pauseDemand_shouldRecordPreviousStatusReasonPauseDateAndHistory() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                mock(AttachmentService.class),
                new IntakeStructuredDataExtractor(),
                mock(IntakeEnrichmentService.class),
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity entity = new IntakeRecordEntity();
        entity.setId(901L);
        entity.setDemandStatus("测试中");
        entity.setEnrichmentStatus("SUCCEEDED");
        entity.setStructuredDataJson("""
                {"requirementType":"研发需求","requirementName":"暂停入口测试","fields":[],"attachmentSummaries":[]}
                """);
        when(intakeMapper.findById(901L)).thenReturn(entity);

        IntakePauseRequest request = new IntakePauseRequest();
        request.setReason("等待外部联调环境");
        request.setPauseDate(LocalDate.of(2026, 6, 4));

        service.pauseDemand(901L, request, "admin");

        verify(intakeMapper).pauseDemand(901L, "测试中", "等待外部联调环境", LocalDate.of(2026, 6, 4));
        ArgumentCaptor<IntakeHistoryEntity> historyCaptor = ArgumentCaptor.forClass(IntakeHistoryEntity.class);
        verify(intakeHistoryMapper).insert(historyCaptor.capture());
        assertEquals("暂停需求", historyCaptor.getValue().getActionSummary());
        assertTrue(historyCaptor.getValue().getDetailText().contains("需求状态：测试中 -> 已暂停"));
        assertTrue(historyCaptor.getValue().getDetailText().contains("暂停日期：- -> 2026-06-04"));
        assertTrue(historyCaptor.getValue().getDetailText().contains("暂停原因：- -> 等待外部联调环境"));
    }

    @Test
    void resumeDemand_shouldRestorePreviousStatusAndRecordHistory() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                mock(AttachmentService.class),
                new IntakeStructuredDataExtractor(),
                mock(IntakeEnrichmentService.class),
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity entity = new IntakeRecordEntity();
        entity.setId(902L);
        entity.setDemandStatus("已暂停");
        entity.setPausePreviousDemandStatus("待验收");
        entity.setPauseReason("等待验收排期");
        entity.setPauseDate(LocalDate.of(2026, 6, 3));
        entity.setEnrichmentStatus("SUCCEEDED");
        entity.setStructuredDataJson("""
                {"requirementType":"研发需求","requirementName":"恢复入口测试","fields":[],"attachmentSummaries":[]}
                """);
        when(intakeMapper.findById(902L)).thenReturn(entity);

        service.resumeDemand(902L, "admin");

        verify(intakeMapper).restorePausedDemand(902L, "待验收");
        ArgumentCaptor<IntakeHistoryEntity> historyCaptor = ArgumentCaptor.forClass(IntakeHistoryEntity.class);
        verify(intakeHistoryMapper).insert(historyCaptor.capture());
        assertEquals("恢复需求", historyCaptor.getValue().getActionSummary());
        assertTrue(historyCaptor.getValue().getDetailText().contains("需求状态：已暂停 -> 待验收"));
        assertTrue(historyCaptor.getValue().getDetailText().contains("暂停前状态：待验收"));
    }

    @Test
    void page_shouldUseFormalQueryFieldsAndKeepOtherPresentationFallbacks() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeStructuredDataExtractor intakeStructuredDataExtractor = new IntakeStructuredDataExtractor();
        IntakeEnrichmentService intakeEnrichmentService = mock(IntakeEnrichmentService.class);

        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                attachmentService,
                intakeStructuredDataExtractor,
                intakeEnrichmentService,
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity populated = new IntakeRecordEntity();
        populated.setId(101L);
        populated.setSourceType("需求截图附件录入");
        populated.setSourceChannel("需求截图录入");
        populated.setSenderName("zhoutuo");
        populated.setReceivedAt(LocalDateTime.of(2026, 3, 31, 10, 0));
        populated.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"周拓的系统开发2.0","proposerName":"周拓","approvalCode":"202603250009","submittedTime":"2026/3/25 16:17","requirementType":"研发需求","requirementDigest":"沃橙绑卡至嘉泰保理","requirementName":"沃橙项目增加客户绑卡至嘉泰保理的需求0325","requirementSummary":"为避免单一支付通道暂停风险，需要补充嘉泰保理易宝商户号绑卡方案。","department":"供应链业务部","businessLine":"供应链科技","remark":"涉及沃诚项目额度释放，最高优先级。","estimatedEffort":"2d","plannedDueDate":"2026/3/31","plannedDevelopmentStartDate":"2026/04/01","actualEffort":"无","actualCompletedTime":"无","acceptanceTime":"无","projectHint":"供应链科技","fields":[],"attachmentSummaries":[]}
                """);
        populated.setDemandStatus("已收录");
        populated.setEnrichmentStatus("SUCCEEDED");
        populated.setIntakeStatus("待整理");
        populated.setActiveTodoCount(2L);
        populated.setApprovalCode("202603250009");
        populated.setProposerName("周拓");
        populated.setRequirementType("研发需求");
        populated.setRequirementName("沃橙项目增加客户绑卡至嘉泰保理的需求0325");
        populated.setRequirementDigest("沃橙绑卡至嘉泰保理");

        IntakeRecordEntity blank = new IntakeRecordEntity();
        blank.setId(102L);
        blank.setSourceType("人工录入");
        blank.setSourceChannel("人工录入");
        blank.setSenderName("admin");
        blank.setReceivedAt(LocalDateTime.of(2026, 3, 31, 11, 0));
        blank.setStructuredDataJson(null);
        blank.setRawContent("""
                提出人：张三
                审批编号：LEGACY-001
                提交时间：2026/3/31 11:00
                所在部门：产品部
                需求名称：历史数据补解析
                预估工时：1d
                """);
        blank.setDemandStatus(null);
        blank.setEnrichmentStatus("PENDING");
        blank.setIntakeStatus("待整理");

        when(intakeMapper.count(any())).thenReturn(2L);
        when(intakeMapper.findPage(any())).thenReturn(List.of(populated, blank));

        List<IntakeSummaryResponse> result = service.page(null, null, null, null, null, null, null, null, null, null, 1, 10).items();

        assertEquals(2, result.size());
        assertEquals("202603250009", result.get(0).approvalCode());
        assertEquals("供应链业务部", result.get(0).department());
        assertEquals("沃橙项目增加客户绑卡至嘉泰保理的需求0325", result.get(0).requirementName());
        assertEquals("周拓", result.get(0).proposerName());
        assertEquals("2026/3/25 16:17", result.get(0).submittedTime());
        assertEquals("研发需求", result.get(0).requirementType());
        assertEquals("沃橙绑卡至嘉泰保理", result.get(0).requirementDigest());
        assertEquals("2026/04/01", result.get(0).plannedDevelopmentStartDate());
        assertEquals("已收录", result.get(0).demandStatus());
        assertEquals(2L, result.get(0).activeTodoCount());
        assertEquals("SUCCEEDED", result.get(0).enrichmentStatus());

        assertNull(result.get(1).approvalCode());
        assertNull(result.get(1).requirementName());
        assertNull(result.get(1).proposerName());
        assertEquals("2026/3/31 11:00", result.get(1).submittedTime());
        assertNull(result.get(1).requirementType());
        assertNull(result.get(1).demandStatus());
        assertEquals("PENDING", result.get(1).enrichmentStatus());
    }

    @Test
    void page_shouldKeepOperationsPresentationFields() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeStructuredDataExtractor intakeStructuredDataExtractor = new IntakeStructuredDataExtractor();
        IntakeEnrichmentService intakeEnrichmentService = mock(IntakeEnrichmentService.class);

        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                attachmentService,
                intakeStructuredDataExtractor,
                intakeEnrichmentService,
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity operations = new IntakeRecordEntity();
        operations.setId(103L);
        operations.setSourceType("需求截图附件录入");
        operations.setSourceChannel("需求录入");
        operations.setSenderName("ops-user");
        operations.setReceivedAt(LocalDateTime.of(2026, 4, 2, 10, 0));
        operations.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"数据修复申请","proposerName":"运维同学","approvalCode":"OPS-004","submittedTime":"2026/4/2 10:00","requirementType":"数据提取/运维","requirementDigest":"批量修复历史还款数据","requirementName":"批量修复历史还款数据","requirementSummary":"描述","department":"运营支持部","businessLine":"资产业务","remark":"紧急处理","estimatedEffort":"4h","plannedDueDate":"2026/04/02","developmentStartedDate":"2026/04/02","actualEffort":"5h","testingStartedDate":null,"actualCompletedTime":"2026/04/03","acceptanceTime":"2026/04/03","releasedTime":"2026/04/03","projectHint":"资产业务","fields":[],"attachmentSummaries":[]}
                """);
        operations.setDemandStatus("已完成");
        operations.setRequirementType("数据提取/运维");
        operations.setEstimatedEffort("4h");
        operations.setDevelopmentEstimatedEffort("4h");
        operations.setEnrichmentStatus("SUCCEEDED");
        operations.setIntakeStatus("待整理");

        when(intakeMapper.count(any())).thenReturn(1L);
        when(intakeMapper.findPage(any())).thenReturn(List.of(operations));

        List<IntakeSummaryResponse> result = service.page(null, null, null, null, null, null, null, null, null, null, 1, 10).items();

        assertEquals(1, result.size());
        IntakeSummaryResponse item = result.getFirst();
        assertEquals("数据提取/运维", item.requirementType());
        assertEquals("4h", item.totalEstimatedEffort());
        assertEquals("4h", item.developmentEstimatedEffort());
        assertNull(item.testingEstimatedEffort());
        assertEquals("2026/04/02", item.developmentStartedDate());
        assertEquals("5h", item.actualEffort());
        assertNull(item.testingStartedDate());
    }

    @Test
    void page_shouldUseStoredDemandStatusAndPreserveEnrichmentFailureDisplay() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                attachmentService,
                new IntakeStructuredDataExtractor(),
                mock(IntakeEnrichmentService.class),
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity entity = new IntakeRecordEntity();
        entity.setId(103L);
        entity.setSourceType("需求截图附件录入");
        entity.setSourceChannel("需求录入");
        entity.setSenderName("admin");
        entity.setReceivedAt(LocalDateTime.of(2026, 4, 28, 15, 30));
        entity.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":null,"proposerName":"顾佳青","approvalCode":null,"submittedTime":null,"requirementType":"研发需求","requirementDigest":"趣学呗主体账户变更","requirementName":null,"requirementSummary":"趣学呗需要调整平台收款账户。","department":null,"businessLine":null,"remark":null,"estimatedEffort":null,"plannedDueDate":null,"actualEffort":null,"actualCompletedTime":null,"acceptanceTime":null,"projectHint":null,"fields":[],"attachmentSummaries":[]}
                """);
        entity.setDemandStatus("已收录");
        entity.setEnrichmentStatus("SUCCEEDED");
        entity.setEnrichmentErrorSummary("Codex CLI 执行失败");
        entity.setIntakeStatus("待整理");
        when(intakeMapper.count(any())).thenReturn(1L);
        when(intakeMapper.findPage(any())).thenReturn(List.of(entity));

        List<IntakeSummaryResponse> result = service.page(null, null, null, null, null, null, null, null, null, null, 1, 10).items();

        assertEquals(1, result.size());
        assertEquals("已收录", result.get(0).demandStatus());
        assertEquals("FAILED", result.get(0).enrichmentStatus());
    }

    @Test
    void delete_shouldMarkIntakeRecordDeleted() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeStructuredDataExtractor intakeStructuredDataExtractor = new IntakeStructuredDataExtractor();
        IntakeEnrichmentService intakeEnrichmentService = mock(IntakeEnrichmentService.class);

        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                attachmentService,
                intakeStructuredDataExtractor,
                intakeEnrichmentService,
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity entity = new IntakeRecordEntity();
        entity.setId(301L);
        when(intakeMapper.findById(301L)).thenReturn(entity);

        service.delete(301L, "admin");

        verify(intakeMapper).markDeleted(eq(301L), any(), eq("admin"));
        verify(intakeHistoryMapper, never()).insert(any());
    }

    @Test
    void retryEnrichment_shouldRecordHistoryAndScheduleAsyncRetryForFailedIntake() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeEnrichmentService intakeEnrichmentService = mock(IntakeEnrichmentService.class);
        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                attachmentService,
                new IntakeStructuredDataExtractor(),
                intakeEnrichmentService,
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity failed = new IntakeRecordEntity();
        failed.setId(501L);
        failed.setSourceType("需求截图附件录入");
        failed.setSourceChannel("需求录入");
        failed.setSenderName("admin");
        failed.setReceivedAt(LocalDateTime.of(2026, 5, 5, 10, 0));
        failed.setRawContent("审批编号：RETRY-001");
        failed.setEnrichmentStatus("FAILED");
        failed.setEnrichmentErrorSummary("Codex CLI 执行失败");
        failed.setIntakeStatus("待整理");

        when(intakeMapper.findById(501L)).thenReturn(failed);
        when(attachmentService.listIntakeAttachments(501L)).thenReturn(List.of());
        when(intakeHistoryMapper.findRecentByIntakeId(501L, 20)).thenReturn(List.of());

        service.retryEnrichment(501L, "admin");

        ArgumentCaptor<IntakeHistoryEntity> historyCaptor = ArgumentCaptor.forClass(IntakeHistoryEntity.class);
        verify(intakeHistoryMapper).insert(historyCaptor.capture());
        assertEquals("重试需求识别", historyCaptor.getValue().getActionSummary());
        assertTrue(historyCaptor.getValue().getDetailText().contains("Codex CLI 执行失败"));
        verify(intakeEnrichmentService).scheduleUploadedEnrichment(501L, "需求录入", "审批编号：RETRY-001");
    }

    @Test
    void retryEnrichment_shouldRejectRunningIntake() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeEnrichmentService intakeEnrichmentService = mock(IntakeEnrichmentService.class);
        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                attachmentService,
                new IntakeStructuredDataExtractor(),
                intakeEnrichmentService,
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity running = new IntakeRecordEntity();
        running.setId(502L);
        running.setSourceType("需求截图附件录入");
        running.setSourceChannel("需求录入");
        running.setSenderName("admin");
        running.setReceivedAt(LocalDateTime.of(2026, 5, 5, 10, 0));
        running.setEnrichmentStatus("RUNNING");
        running.setIntakeStatus("待整理");
        when(intakeMapper.findById(502L)).thenReturn(running);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> service.retryEnrichment(502L, "admin"));

        assertEquals("当前需求不是识别失败或待人工核对状态，不能重新识别", error.getMessage());
        verify(intakeHistoryMapper, never()).insert(any());
        verify(intakeEnrichmentService, never()).scheduleUploadedEnrichment(any(), any(), any());
    }

    @Test
    void retryEnrichment_shouldAllowIntakeHeldForManualApprovalCodeCheck() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeEnrichmentService intakeEnrichmentService = mock(IntakeEnrichmentService.class);
        IntakeService service = approvalCodeService(intakeMapper, mock(IntakeHistoryMapper.class),
                mock(AttachmentService.class), mock(cn.aslight.workhub.dao.intake.IntakeStructuredFieldMapper.class),
                intakeEnrichmentService, mock(RequirementFolderService.class));
        IntakeRecordEntity held = new IntakeRecordEntity();
        held.setId(503L);
        held.setSourceType("需求截图附件录入");
        held.setSourceChannel("需求录入");
        held.setRawContent("业务线：嘉泰租赁资产保理");
        held.setEnrichmentStatus(IntakeEnrichmentStatus.UNVERIFIED);
        held.setEnrichmentErrorSummary("审批编号识别为「2026110600003」，共 13 位，应为 12 位数字");
        when(intakeMapper.findById(503L)).thenReturn(held);

        service.retryEnrichment(503L, "admin");

        verify(intakeEnrichmentService).scheduleUploadedEnrichment(503L, "需求录入", "业务线：嘉泰租赁资产保理");
    }

    @Test
    void updateApprovalCode_shouldCompleteRecognitionAndRegenerateBranchName() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper historyMapper = mock(IntakeHistoryMapper.class);
        var fieldsMapper = mock(cn.aslight.workhub.dao.intake.IntakeStructuredFieldMapper.class);
        RequirementFolderService folders = mock(RequirementFolderService.class);
        IntakeService service = approvalCodeService(intakeMapper, historyMapper, mock(AttachmentService.class), fieldsMapper,
                mock(IntakeEnrichmentService.class), folders);
        IntakeRecordEntity held = recognizedIntake(276L, null, null, "支付渠道对接");
        held.setEnrichmentStatus(IntakeEnrichmentStatus.UNVERIFIED);
        held.setEnrichmentErrorSummary("审批编号识别为「2026110600003」，共 13 位，应为 12 位数字");
        when(intakeMapper.findById(276L)).thenReturn(held);
        when(fieldsMapper.findByIntakeId(276L)).thenReturn(List.of(
                structuredField("审批编号", null), structuredField("需求名称", "支付渠道对接")));
        var request = new cn.aslight.workhub.model.intake.IntakeApprovalCodeUpdateRequest();
        request.setApprovalCode(" 202611060003 ");

        service.updateApprovalCode(276L, request, "admin");

        ArgumentCaptor<IntakeRecordEntity> saved = ArgumentCaptor.forClass(IntakeRecordEntity.class);
        verify(intakeMapper).updateFormalFields(saved.capture());
        assertEquals("202611060003", saved.getValue().getApprovalCode());
        assertEquals("feature/integration_payment_202611060003", saved.getValue().getDevelopmentBranchName());
        verify(intakeMapper).updateStructuredData(eq(276L), org.mockito.ArgumentMatchers.contains("202611060003"));
        verify(intakeMapper).updateEnrichmentState(eq(276L), eq(IntakeEnrichmentStatus.SUCCEEDED), eq("已收录"), isNull(),
                any(LocalDateTime.class));
        verify(fieldsMapper).deleteByIntakeId(276L);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<cn.aslight.workhub.model.intake.IntakeStructuredFieldEntity>> storedFields = ArgumentCaptor.forClass(List.class);
        verify(fieldsMapper).upsertBatch(storedFields.capture());
        assertEquals("202611060003", storedFields.getValue().stream()
                .filter(field -> "审批编号".equals(field.getFieldLabel()))
                .map(cn.aslight.workhub.model.intake.IntakeStructuredFieldEntity::getFieldValue)
                .findFirst().orElse(null));
        verify(folders).scheduleMaterialExport(276L);
        ArgumentCaptor<IntakeHistoryEntity> history = ArgumentCaptor.forClass(IntakeHistoryEntity.class);
        verify(historyMapper).insert(history.capture());
        assertEquals("修正审批编号", history.getValue().getActionSummary());
        assertEquals("审批编号：- -> 202611060003\n研发分支：feature/integration_payment_20261106 -> feature/integration_payment_202611060003"
                + "\n识别状态：待人工核对 -> 已完成", history.getValue().getDetailText());
    }

    @Test
    void updateApprovalCode_shouldKeepStatusWhenScreenshotYieldedNoApprovalCode() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeService service = approvalCodeService(intakeMapper, mock(IntakeHistoryMapper.class), mock(AttachmentService.class),
                mock(cn.aslight.workhub.dao.intake.IntakeStructuredFieldMapper.class),
                mock(IntakeEnrichmentService.class), mock(RequirementFolderService.class));
        IntakeRecordEntity failed = recognizedIntake(276L, null, null, "支付渠道对接");
        failed.setEnrichmentStatus(IntakeEnrichmentStatus.FAILED);
        failed.setEnrichmentErrorSummary(ApprovalCodeRule.MISSING_CODE_FAILURE + "；附件文本提取超时");
        when(intakeMapper.findById(276L)).thenReturn(failed);

        service.updateApprovalCode(276L, approvalCodeRequest("202611060003"), "admin");

        // 编号照常保存；识别失败的需求要先重试识别，手工补上编号不改变识别状态。
        verify(intakeMapper).updateFormalFields(any());
        verify(intakeMapper, never()).updateEnrichmentState(any(), any(), any(), any(), any());
    }

    @Test
    void updateApprovalCode_shouldKeepStatusWhenRecognitionFailed() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeService service = approvalCodeService(intakeMapper, mock(IntakeHistoryMapper.class), mock(AttachmentService.class),
                mock(cn.aslight.workhub.dao.intake.IntakeStructuredFieldMapper.class),
                mock(IntakeEnrichmentService.class), mock(RequirementFolderService.class));
        IntakeRecordEntity failed = recognizedIntake(276L, null, null, "支付渠道对接");
        failed.setEnrichmentStatus(IntakeEnrichmentStatus.FAILED);
        failed.setEnrichmentErrorSummary("Codex CLI 执行失败");
        when(intakeMapper.findById(276L)).thenReturn(failed);

        service.updateApprovalCode(276L, approvalCodeRequest("202611060003"), "admin");

        verify(intakeMapper, never()).updateEnrichmentState(any(), any(), any(), any(), any());
    }

    @Test
    void updateApprovalCode_shouldRegenerateBranchNameThatWasGeneratedFromOldCode() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper historyMapper = mock(IntakeHistoryMapper.class);
        IntakeService service = approvalCodeService(intakeMapper, historyMapper, mock(AttachmentService.class),
                mock(cn.aslight.workhub.dao.intake.IntakeStructuredFieldMapper.class),
                mock(IntakeEnrichmentService.class), mock(RequirementFolderService.class));
        when(intakeMapper.findById(276L)).thenReturn(
                recognizedIntake(276L, "2026110600003", "feature/integration_payment_2026110600003", "支付渠道对接"));

        service.updateApprovalCode(276L, approvalCodeRequest("202611060003"), "admin");

        ArgumentCaptor<IntakeRecordEntity> saved = ArgumentCaptor.forClass(IntakeRecordEntity.class);
        verify(intakeMapper).updateFormalFields(saved.capture());
        assertEquals("202611060003", saved.getValue().getApprovalCode());
        assertEquals("feature/integration_payment_202611060003", saved.getValue().getDevelopmentBranchName());
        // 识别本来就是成功的，不改识别状态，也不重新导出材料。
        verify(intakeMapper, never()).updateEnrichmentState(any(), any(), any(), any(), any());
        ArgumentCaptor<IntakeHistoryEntity> history = ArgumentCaptor.forClass(IntakeHistoryEntity.class);
        verify(historyMapper).insert(history.capture());
        assertEquals("审批编号：2026110600003 -> 202611060003"
                + "\n研发分支：feature/integration_payment_2026110600003 -> feature/integration_payment_202611060003",
                history.getValue().getDetailText());
    }

    @Test
    void updateApprovalCode_shouldKeepManuallyEditedBranchName() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeService service = approvalCodeService(intakeMapper, mock(IntakeHistoryMapper.class), mock(AttachmentService.class),
                mock(cn.aslight.workhub.dao.intake.IntakeStructuredFieldMapper.class),
                mock(IntakeEnrichmentService.class), mock(RequirementFolderService.class));
        when(intakeMapper.findById(276L)).thenReturn(
                recognizedIntake(276L, "202611060003", "feature/release_11_custom", "支付渠道对接"));

        service.updateApprovalCode(276L, approvalCodeRequest("202611060009"), "admin");

        ArgumentCaptor<IntakeRecordEntity> saved = ArgumentCaptor.forClass(IntakeRecordEntity.class);
        verify(intakeMapper).updateFormalFields(saved.capture());
        assertEquals("202611060009", saved.getValue().getApprovalCode());
        assertEquals("feature/release_11_custom", saved.getValue().getDevelopmentBranchName());
    }

    @Test
    void updateApprovalCode_shouldAddApprovalCodeFieldWhenModelDidNotReturnOne() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        var fieldsMapper = mock(cn.aslight.workhub.dao.intake.IntakeStructuredFieldMapper.class);
        IntakeService service = approvalCodeService(intakeMapper, mock(IntakeHistoryMapper.class), mock(AttachmentService.class),
                fieldsMapper, mock(IntakeEnrichmentService.class), mock(RequirementFolderService.class));
        when(intakeMapper.findById(276L)).thenReturn(recognizedIntake(276L, null, null, "支付渠道对接"));
        when(fieldsMapper.findByIntakeId(276L)).thenReturn(List.of(structuredField("需求名称", "支付渠道对接")));

        service.updateApprovalCode(276L, approvalCodeRequest("202611060003"), "admin");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<cn.aslight.workhub.model.intake.IntakeStructuredFieldEntity>> storedFields = ArgumentCaptor.forClass(List.class);
        verify(fieldsMapper).upsertBatch(storedFields.capture());
        assertEquals(2, storedFields.getValue().size());
        assertEquals("202611060003", storedFields.getValue().get(1).getFieldValue());
        assertEquals("审批编号", storedFields.getValue().get(1).getFieldLabel());
    }

    @Test
    void updateApprovalCode_shouldClearCodeAndAllowOtherFormats() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeService service = approvalCodeService(intakeMapper, mock(IntakeHistoryMapper.class), mock(AttachmentService.class),
                mock(cn.aslight.workhub.dao.intake.IntakeStructuredFieldMapper.class),
                mock(IntakeEnrichmentService.class), mock(RequirementFolderService.class));
        when(intakeMapper.findById(276L)).thenReturn(recognizedIntake(276L, "202611060003", null, "支付渠道对接"));

        // 两次修改落在同一个实体上，第一次的结果要在第二次之前断言。
        service.updateApprovalCode(276L, approvalCodeRequest("  "), "admin");
        ArgumentCaptor<IntakeRecordEntity> cleared = ArgumentCaptor.forClass(IntakeRecordEntity.class);
        verify(intakeMapper).updateFormalFields(cleared.capture());
        assertNull(cleared.getValue().getApprovalCode());

        service.updateApprovalCode(276L, approvalCodeRequest("THJTBL2026-(GSZG)-ZG-01"), "admin");
        ArgumentCaptor<IntakeRecordEntity> reformatted = ArgumentCaptor.forClass(IntakeRecordEntity.class);
        verify(intakeMapper, org.mockito.Mockito.times(2)).updateFormalFields(reformatted.capture());
        assertEquals("THJTBL2026-(GSZG)-ZG-01", reformatted.getValue().getApprovalCode());
    }

    @Test
    void updateApprovalCode_shouldRejectLineBreaksAndOverlongInput() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeService service = approvalCodeService(intakeMapper, mock(IntakeHistoryMapper.class), mock(AttachmentService.class),
                mock(cn.aslight.workhub.dao.intake.IntakeStructuredFieldMapper.class),
                mock(IntakeEnrichmentService.class), mock(RequirementFolderService.class));
        when(intakeMapper.findById(276L)).thenReturn(recognizedIntake(276L, "202611060003", null, "支付渠道对接"));

        assertEquals("审批编号不能超过 64 个字符",
                assertThrows(IllegalArgumentException.class,
                        () -> service.updateApprovalCode(276L, approvalCodeRequest("9".repeat(65)), "admin")).getMessage());
        assertEquals("审批编号不能包含空白字符或换行",
                assertThrows(IllegalArgumentException.class,
                        () -> service.updateApprovalCode(276L, approvalCodeRequest("20261106\n0003"), "admin")).getMessage());
        assertEquals("审批编号不能包含空白字符或换行",
                assertThrows(IllegalArgumentException.class,
                        () -> service.updateApprovalCode(276L, approvalCodeRequest("2026 1106 0003"), "admin")).getMessage());
        verify(intakeMapper, never()).updateFormalFields(any());
    }

    @Test
    void updateApprovalCode_shouldNotWriteAnythingWhenCodeIsUnchanged() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper historyMapper = mock(IntakeHistoryMapper.class);
        IntakeService service = approvalCodeService(intakeMapper, historyMapper, mock(AttachmentService.class),
                mock(cn.aslight.workhub.dao.intake.IntakeStructuredFieldMapper.class),
                mock(IntakeEnrichmentService.class), mock(RequirementFolderService.class));
        when(intakeMapper.findById(276L)).thenReturn(recognizedIntake(276L, "202611060003", null, "支付渠道对接"));

        service.updateApprovalCode(276L, approvalCodeRequest("202611060003"), "admin");

        verify(intakeMapper, never()).updateFormalFields(any());
        verify(intakeMapper, never()).updateStructuredData(any(), any());
        verify(historyMapper, never()).insert(any());
    }

    private static IntakeService approvalCodeService(IntakeMapper intakeMapper,
                                                     IntakeHistoryMapper historyMapper,
                                                     AttachmentService attachmentService,
                                                     cn.aslight.workhub.dao.intake.IntakeStructuredFieldMapper fieldsMapper,
                                                     IntakeEnrichmentService enrichment,
                                                     RequirementFolderService folders) {
        return new IntakeService(
                intakeMapper,
                historyMapper,
                mock(IntakeWorkItemRelationMapper.class),
                mock(cn.aslight.workhub.dao.intake.IntakeTodoMapper.class),
                fieldsMapper,
                null,
                attachmentService,
                new IntakeStructuredDataExtractor(),
                new IntakeStructuredFieldNormalizer(),
                enrichment,
                mock(CodexCliSqlDraftGenerator.class),
                null,
                new ObjectMapper(),
                folders
        );
    }

    private static IntakeRecordEntity recognizedIntake(Long id, String approvalCode, String developmentBranchName, String requirementName) {
        IntakeRecordEntity entity = new IntakeRecordEntity();
        entity.setId(id);
        entity.setSourceType("需求截图附件录入");
        entity.setSourceChannel("需求录入");
        entity.setSenderName("admin");
        entity.setApprovalCode(approvalCode);
        entity.setSubmittedAt(LocalDateTime.of(2026, 11, 6, 10, 29));
        entity.setRequirementType("研发需求");
        entity.setRequirementName(requirementName);
        entity.setDevelopmentBranchName(developmentBranchName);
        entity.setEnrichmentStatus(IntakeEnrichmentStatus.SUCCEEDED);
        entity.setIntakeStatus("待整理");
        return entity;
    }

    private static cn.aslight.workhub.model.intake.IntakeStructuredFieldEntity structuredField(String label, String value) {
        cn.aslight.workhub.model.intake.IntakeStructuredFieldEntity field = new cn.aslight.workhub.model.intake.IntakeStructuredFieldEntity();
        field.setIntakeId(276L);
        field.setFieldLabel(label);
        field.setFieldValue(value);
        field.setNormalizedKey("审批编号".equals(label) ? "approval_code" : null);
        return field;
    }

    private static cn.aslight.workhub.model.intake.IntakeApprovalCodeUpdateRequest approvalCodeRequest(String approvalCode) {
        var request = new cn.aslight.workhub.model.intake.IntakeApprovalCodeUpdateRequest();
        request.setApprovalCode(approvalCode);
        return request;
    }

    @Test
    void advanceStage_shouldRejectManualEvaluationStageAction() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeStructuredDataExtractor intakeStructuredDataExtractor = new IntakeStructuredDataExtractor();
        IntakeEnrichmentService intakeEnrichmentService = mock(IntakeEnrichmentService.class);

        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                attachmentService,
                intakeStructuredDataExtractor,
                intakeEnrichmentService,
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity before = new IntakeRecordEntity();
        before.setId(201L);
        before.setSenderName("zhoutuo");
        before.setReceivedAt(LocalDateTime.of(2026, 4, 1, 10, 0));
        before.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"周拓的系统开发2.0","proposerName":"周拓","approvalCode":"202603250009","submittedTime":"2026/3/25 16:17","requirementType":"研发需求","requirementDigest":"沃橙绑卡","requirementName":"沃橙绑卡需求","requirementSummary":"描述","department":"供应链业务部","businessLine":"供应链科技","remark":"高优","estimatedEffort":null,"plannedDueDate":null,"developmentStartedDate":null,"actualEffort":null,"testingStartedDate":null,"actualCompletedTime":null,"acceptanceTime":null,"releasedTime":null,"projectHint":"供应链科技","fields":[],"attachmentSummaries":[]}
                """);
        before.setDemandStatus("待评估");

        when(intakeMapper.findById(201L)).thenReturn(before);

        IntakeStageActionRequest request = new IntakeStageActionRequest();
        request.setAction("COMPLETE_EVALUATION");
        request.setPlannedDueDate("2026/04/05");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> service.advanceStage(201L, request, "admin"));

        assertEquals("待评估需求必须通过研发任务评估确认推进到待排期", error.getMessage());
        verify(intakeMapper, never()).updateManagementFields(any(), any(), any(), any());
        verify(intakeHistoryMapper, never()).insert(any());
    }

    @Test
    void advanceStage_shouldRejectInvalidEffortText() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                attachmentService,
                new IntakeStructuredDataExtractor(),
                mock(IntakeEnrichmentService.class),
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity before = new IntakeRecordEntity();
        before.setId(204L);
        before.setSenderName("ops-user");
        before.setReceivedAt(LocalDateTime.of(2026, 4, 1, 10, 0));
        before.setStructuredDataJson("""
                {"category":"需求审批","approvalCode":"REQ-204","requirementType":"研发需求","requirementName":"研发需求","estimatedEffort":null,"plannedDueDate":null,"fields":[],"attachmentSummaries":[]}
                """);
        before.setDemandStatus("待评估");
        when(intakeMapper.findById(204L)).thenReturn(before);

        IntakeStageActionRequest request = new IntakeStageActionRequest();
        request.setAction("COMPLETE_EVALUATION");
        request.setPlannedDueDate("2026/04/05");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> service.advanceStage(204L, request, "admin"));

        assertEquals("待评估需求必须通过研发任务评估确认推进到待排期", error.getMessage());
        verify(intakeMapper, never()).updateManagementFields(any(), any(), any(), any());
        verify(intakeHistoryMapper, never()).insert(any());
    }

    @Test
    void advanceStage_shouldMoveOperationsDemandFromRecordedToPendingProcessing() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                attachmentService,
                new IntakeStructuredDataExtractor(),
                mock(IntakeEnrichmentService.class),
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity before = new IntakeRecordEntity();
        before.setId(205L);
        before.setSenderName("ops-user");
        before.setReceivedAt(LocalDateTime.of(2026, 4, 1, 10, 0));
        before.setStructuredDataJson("""
                {"category":"需求审批","approvalCode":"REQ-205","requirementType":"数据提取/运维","requirementName":"导数需求","fields":[],"attachmentSummaries":[]}
                """);
        before.setDemandStatus("已收录");

        IntakeRecordEntity after = new IntakeRecordEntity();
        after.setId(205L);
        after.setSenderName("ops-user");
        after.setReceivedAt(LocalDateTime.of(2026, 4, 1, 10, 0));
        after.setStructuredDataJson(before.getStructuredDataJson());
        after.setDemandStatus("待处理");

        when(intakeMapper.findById(205L)).thenReturn(before, after);
        when(attachmentService.listIntakeAttachments(205L)).thenReturn(List.of());
        when(intakeHistoryMapper.findRecentByIntakeId(205L, 20)).thenReturn(List.of());

        IntakeStageActionRequest request = new IntakeStageActionRequest();
        request.setAction("CONFIRM_RECORDED");

        service.advanceStage(205L, request, "admin");

        verify(intakeMapper).updateManagementFields(eq(205L), any(), any(), eq("待处理"));
        ArgumentCaptor<IntakeHistoryEntity> historyCaptor = ArgumentCaptor.forClass(IntakeHistoryEntity.class);
        verify(intakeHistoryMapper).insert(historyCaptor.capture());
        assertEquals("确认收录", historyCaptor.getValue().getActionSummary());
    }

    @Test
    void advanceStage_shouldSkipAiClarificationWhenDisabled() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeClarificationAnalysisService clarificationAnalysisService = mock(IntakeClarificationAnalysisService.class);
        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                mock(IntakeWorkItemRelationMapper.class),
                attachmentService,
                new IntakeStructuredDataExtractor(),
                mock(IntakeEnrichmentService.class),
                mock(CodexCliSqlDraftGenerator.class),
                clarificationAnalysisService,
                new ObjectMapper()
        );

        IntakeRecordEntity before = new IntakeRecordEntity();
        before.setId(207L);
        before.setSenderName("product-user");
        before.setReceivedAt(LocalDateTime.of(2026, 4, 1, 10, 0));
        before.setStructuredDataJson("""
                {"category":"需求审批","approvalCode":"REQ-207","requirementType":"研发需求","requirementName":"研发澄清需求","fields":[],"attachmentSummaries":[]}
                """);
        before.setDemandStatus("已收录");

        IntakeRecordEntity after = new IntakeRecordEntity();
        after.setId(207L);
        after.setSenderName("product-user");
        after.setReceivedAt(LocalDateTime.of(2026, 4, 1, 10, 0));
        after.setStructuredDataJson(before.getStructuredDataJson());
        after.setDemandStatus("待澄清");

        when(intakeMapper.findById(207L)).thenReturn(before, after);
        when(attachmentService.listIntakeAttachments(207L)).thenReturn(List.of());
        when(intakeHistoryMapper.findRecentByIntakeId(207L, 20)).thenReturn(List.of());

        IntakeStageActionRequest request = new IntakeStageActionRequest();
        request.setAction("START_CLARIFICATION");
        request.setAiClarificationEnabled(false);

        service.advanceStage(207L, request, "admin");

        verify(intakeMapper).updateManagementFields(eq(207L), any(), any(), eq("待澄清"));
        verify(clarificationAnalysisService, never()).analyze(eq(207L), eq("admin"));
    }

    @Test
    void advanceStage_shouldMoveOperationsDemandFromProcessingToPendingAcceptance() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                attachmentService,
                new IntakeStructuredDataExtractor(),
                mock(IntakeEnrichmentService.class),
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity before = new IntakeRecordEntity();
        before.setId(206L);
        before.setSenderName("ops-user");
        before.setReceivedAt(LocalDateTime.of(2026, 4, 1, 10, 0));
        before.setStructuredDataJson("""
                {"category":"需求审批","approvalCode":"REQ-206","requirementType":"数据提取/运维","requirementName":"导数需求","actualEffort":null,"actualCompletedTime":null,"fields":[],"attachmentSummaries":[]}
                """);
        before.setDemandStatus("处理中");

        IntakeRecordEntity after = new IntakeRecordEntity();
        after.setId(206L);
        after.setSenderName("ops-user");
        after.setReceivedAt(LocalDateTime.of(2026, 4, 1, 10, 0));
        after.setStructuredDataJson("""
                {"category":"需求审批","approvalCode":"REQ-206","requirementType":"数据提取/运维","requirementName":"导数需求","actualEffort":"3h","actualCompletedTime":"2026/04/03","releasedTime":"2026/04/03","fields":[],"attachmentSummaries":[]}
                """);
        after.setDemandStatus("待验收");

        when(intakeMapper.findById(206L)).thenReturn(before, after);
        when(attachmentService.listIntakeAttachments(206L)).thenReturn(List.of());
        when(intakeHistoryMapper.findRecentByIntakeId(206L, 20)).thenReturn(List.of());

        IntakeStageActionRequest request = new IntakeStageActionRequest();
        request.setAction("SUBMIT_ACCEPTANCE");
        request.setActualEffort("3h");
        request.setActualCompletedTime("2026/04/03");

        service.advanceStage(206L, request, "admin");

        ArgumentCaptor<String> structuredJsonCaptor = ArgumentCaptor.forClass(String.class);
        verify(intakeMapper).updateManagementFields(eq(206L), structuredJsonCaptor.capture(), any(), eq("待验收"));
        assertTrue(structuredJsonCaptor.getValue().contains("\"actualEffort\":\"3h\""));
        assertTrue(structuredJsonCaptor.getValue().contains("\"actualCompletedTime\":\"2026/04/03\""));
        assertTrue(structuredJsonCaptor.getValue().contains("\"releasedTime\":\"2026/04/03\""));
    }

    @Test
    void advanceStage_shouldConfirmDesignWithoutDevelopmentOwnerInJson() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeStructuredDataExtractor intakeStructuredDataExtractor = new IntakeStructuredDataExtractor();
        IntakeEnrichmentService intakeEnrichmentService = mock(IntakeEnrichmentService.class);

        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                attachmentService,
                intakeStructuredDataExtractor,
                intakeEnrichmentService,
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity before = new IntakeRecordEntity();
        before.setId(211L);
        before.setSenderName("zhoutuo");
        before.setReceivedAt(LocalDateTime.of(2026, 4, 1, 10, 0));
        before.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"周拓的系统开发2.0","proposerName":"周拓","approvalCode":"202603250009","submittedTime":"2026/3/25 16:17","requirementType":"研发需求","requirementDigest":"沃橙绑卡","requirementName":"沃橙绑卡需求","requirementSummary":"描述","department":"供应链业务部","businessLine":"供应链科技","remark":"高优","estimatedEffort":"2d","plannedDueDate":"2026/04/05","developmentStartedDate":null,"actualEffort":null,"testingStartedDate":null,"actualCompletedTime":null,"acceptanceTime":null,"releasedTime":null,"projectHint":"供应链科技","fields":[],"attachmentSummaries":[]}
                """);
        before.setDemandStatus("待设计");

        IntakeRecordEntity after = new IntakeRecordEntity();
        after.setId(211L);
        after.setSenderName("zhoutuo");
        after.setReceivedAt(LocalDateTime.of(2026, 4, 1, 10, 0));
        after.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"周拓的系统开发2.0","proposerName":"周拓","approvalCode":"202603250009","submittedTime":"2026/3/25 16:17","requirementType":"研发需求","requirementDigest":"沃橙绑卡","requirementName":"沃橙绑卡需求","requirementSummary":"描述","department":"供应链业务部","businessLine":"供应链科技","remark":"高优","estimatedEffort":"2d","plannedDueDate":"2026/04/05","developmentStartedDate":"2026/04/06","actualEffort":null,"testingStartedDate":null,"actualCompletedTime":null,"acceptanceTime":null,"releasedTime":null,"projectHint":"供应链科技","fields":[],"attachmentSummaries":[]}
                """);
        after.setDemandStatus("开发中");

        when(intakeMapper.findById(211L)).thenReturn(before, after);
        when(attachmentService.listIntakeAttachments(211L)).thenReturn(List.of());
        when(intakeHistoryMapper.findRecentByIntakeId(211L, 20)).thenReturn(List.of());

        IntakeStageActionRequest request = new IntakeStageActionRequest();
        request.setAction("CONFIRM_DESIGN");
        request.setOccurredAt("2026/04/06");

        service.advanceStage(211L, request, "admin");

        ArgumentCaptor<String> structuredJsonCaptor = ArgumentCaptor.forClass(String.class);
        verify(intakeMapper).updateManagementFields(eq(211L), structuredJsonCaptor.capture(), any(), eq("开发中"));
        assertTrue(structuredJsonCaptor.getValue().contains("\"developmentOwnerUserName\":null"));
        assertTrue(structuredJsonCaptor.getValue().contains("\"developmentStartedDate\":\"2026/04/06\""));
        ArgumentCaptor<IntakeHistoryEntity> historyCaptor = ArgumentCaptor.forClass(IntakeHistoryEntity.class);
        verify(intakeHistoryMapper).insert(historyCaptor.capture());
        assertTrue(!historyCaptor.getValue().getDetailText().contains("研发人员："));
    }

    @Test
    void advanceStage_shouldSkipAiDevelopmentWhenDesignConfirmOptedOut() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        IntakeAiDevelopmentService aiDevelopment = mock(IntakeAiDevelopmentService.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                mock(IntakeWorkItemRelationMapper.class),
                mock(cn.aslight.workhub.dao.intake.IntakeTodoMapper.class),
                mock(cn.aslight.workhub.dao.intake.IntakeStructuredFieldMapper.class),
                null,
                attachmentService,
                new IntakeStructuredDataExtractor(),
                new IntakeStructuredFieldNormalizer(),
                mock(IntakeEnrichmentService.class),
                mock(CodexCliSqlDraftGenerator.class),
                mock(IntakeClarificationAnalysisService.class),
                new ObjectMapper(),
                null,
                null,
                aiDevelopment
        );

        when(intakeMapper.findById(213L)).thenReturn(designConfirmFixture(213L, "待设计"), designConfirmFixture(213L, "开发中"));
        when(attachmentService.listIntakeAttachments(213L)).thenReturn(List.of());
        when(intakeHistoryMapper.findRecentByIntakeId(213L, 20)).thenReturn(List.of());

        IntakeStageActionRequest request = new IntakeStageActionRequest();
        request.setAction("CONFIRM_DESIGN");
        request.setOccurredAt("2026/04/06");
        request.setAiDevelopmentEnabled(false);

        service.advanceStage(213L, request, "admin");

        verifyNoInteractions(aiDevelopment);
        ArgumentCaptor<IntakeHistoryEntity> historyCaptor = ArgumentCaptor.forClass(IntakeHistoryEntity.class);
        verify(intakeHistoryMapper).insert(historyCaptor.capture());
        assertTrue(historyCaptor.getValue().getDetailText().contains("AI 自动开发：未启用（人工开发）"));
    }

    @Test
    void advanceStage_shouldValidateAndTriggerAiDevelopmentByDefaultOnDesignConfirm() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        IntakeAiDevelopmentService aiDevelopment = mock(IntakeAiDevelopmentService.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                mock(IntakeWorkItemRelationMapper.class),
                mock(cn.aslight.workhub.dao.intake.IntakeTodoMapper.class),
                mock(cn.aslight.workhub.dao.intake.IntakeStructuredFieldMapper.class),
                null,
                attachmentService,
                new IntakeStructuredDataExtractor(),
                new IntakeStructuredFieldNormalizer(),
                mock(IntakeEnrichmentService.class),
                mock(CodexCliSqlDraftGenerator.class),
                mock(IntakeClarificationAnalysisService.class),
                new ObjectMapper(),
                null,
                null,
                aiDevelopment
        );

        when(intakeMapper.findById(214L)).thenReturn(designConfirmFixture(214L, "待设计"), designConfirmFixture(214L, "开发中"));
        when(attachmentService.listIntakeAttachments(214L)).thenReturn(List.of());
        when(intakeHistoryMapper.findRecentByIntakeId(214L, 20)).thenReturn(List.of());

        IntakeStageActionRequest request = new IntakeStageActionRequest();
        request.setAction("CONFIRM_DESIGN");
        request.setOccurredAt("2026/04/06");

        service.advanceStage(214L, request, "admin");

        verify(aiDevelopment).validateBeforeDesignConfirmed(214L, "admin");
        verify(aiDevelopment).triggerAfterDesignConfirmed(214L, "admin");
        ArgumentCaptor<IntakeHistoryEntity> historyCaptor = ArgumentCaptor.forClass(IntakeHistoryEntity.class);
        verify(intakeHistoryMapper).insert(historyCaptor.capture());
        assertTrue(historyCaptor.getValue().getDetailText().contains("AI 自动开发：启用"));
    }

    private IntakeRecordEntity designConfirmFixture(Long id, String demandStatus) {
        IntakeRecordEntity entity = new IntakeRecordEntity();
        entity.setId(id);
        entity.setSenderName("zhoutuo");
        entity.setReceivedAt(LocalDateTime.of(2026, 4, 1, 10, 0));
        entity.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"周拓的系统开发2.0","proposerName":"周拓","approvalCode":"202603250009","submittedTime":"2026/3/25 16:17","requirementType":"研发需求","requirementDigest":"沃橙绑卡","requirementName":"沃橙绑卡需求","requirementSummary":"描述","department":"供应链业务部","businessLine":"供应链科技","remark":"高优","estimatedEffort":"2d","plannedDueDate":"2026/04/05","developmentStartedDate":null,"actualEffort":null,"testingStartedDate":null,"actualCompletedTime":null,"acceptanceTime":null,"releasedTime":null,"projectHint":"供应链科技","fields":[],"attachmentSummaries":[]}
                """);
        entity.setDemandStatus(demandStatus);
        return entity;
    }

    @Test
    void advanceStage_shouldSaveScheduleDatesWhenConfirmScheduling() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                attachmentService,
                new IntakeStructuredDataExtractor(),
                mock(IntakeEnrichmentService.class),
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity before = new IntakeRecordEntity();
        before.setId(212L);
        before.setSenderName("product-user");
        before.setReceivedAt(LocalDateTime.of(2026, 4, 1, 10, 0));
        before.setStructuredDataJson("""
                {"category":"需求审批","approvalCode":"REQ-212","requirementType":"研发需求","requirementName":"排期需求","plannedDevelopmentStartDate":null,"plannedTestingStartDate":null,"plannedReleaseDate":null,"fields":[],"attachmentSummaries":[]}
                """);
        before.setDemandStatus("待排期");

        IntakeRecordEntity after = new IntakeRecordEntity();
        after.setId(212L);
        after.setSenderName("product-user");
        after.setReceivedAt(LocalDateTime.of(2026, 4, 1, 10, 0));
        after.setStructuredDataJson("""
                {"category":"需求审批","approvalCode":"REQ-212","requirementType":"研发需求","requirementName":"排期需求","plannedDevelopmentStartDate":"2026/04/08","plannedTestingStartDate":"2026/04/09","plannedReleaseDate":"2026/04/12","fields":[],"attachmentSummaries":[]}
                """);
        after.setDemandStatus("待设计");

        when(intakeMapper.findById(212L)).thenReturn(before, after);
        when(attachmentService.listIntakeAttachments(212L)).thenReturn(List.of());
        when(intakeHistoryMapper.findRecentByIntakeId(212L, 20)).thenReturn(List.of());

        IntakeStageActionRequest request = new IntakeStageActionRequest();
        request.setAction("CONFIRM_SCHEDULING");
        request.setPlannedDevelopmentStartDate("2026-04-08");
        request.setPlannedTestingStartDate("2026-04-09");
        request.setPlannedReleaseDate("2026/04/12");

        service.advanceStage(212L, request, "admin");

        ArgumentCaptor<String> structuredJsonCaptor = ArgumentCaptor.forClass(String.class);
        verify(intakeMapper).updateManagementFields(eq(212L), structuredJsonCaptor.capture(), any(), eq("待设计"));
        assertTrue(structuredJsonCaptor.getValue().contains("\"plannedDevelopmentStartDate\":\"2026/04/08\""));
        assertTrue(structuredJsonCaptor.getValue().contains("\"plannedTestingStartDate\":\"2026/04/09\""));
        assertTrue(structuredJsonCaptor.getValue().contains("\"plannedReleaseDate\":\"2026/04/12\""));
        ArgumentCaptor<IntakeHistoryEntity> historyCaptor = ArgumentCaptor.forClass(IntakeHistoryEntity.class);
        verify(intakeHistoryMapper).insert(historyCaptor.capture());
        assertTrue(historyCaptor.getValue().getDetailText().contains("预估开发日期：- -> 2026/04/08"));
        assertTrue(historyCaptor.getValue().getDetailText().contains("预估提测日期：- -> 2026/04/09"));
        assertTrue(historyCaptor.getValue().getDetailText().contains("预估上线日期：- -> 2026/04/12"));
    }

    @Test
    void advanceStage_shouldAllowOptionalScheduleDatesWhenConfirmScheduling() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                attachmentService,
                new IntakeStructuredDataExtractor(),
                mock(IntakeEnrichmentService.class),
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity before = new IntakeRecordEntity();
        before.setId(213L);
        before.setStructuredDataJson("""
                {"category":"需求审批","approvalCode":"REQ-213","requirementType":"研发需求","requirementName":"排期需求","fields":[],"attachmentSummaries":[]}
                """);
        before.setDemandStatus("待排期");

        IntakeRecordEntity after = new IntakeRecordEntity();
        after.setId(213L);
        after.setStructuredDataJson("""
                {"category":"需求审批","approvalCode":"REQ-213","requirementType":"研发需求","requirementName":"排期需求","plannedTestingStartDate":"2026/04/09","plannedReleaseDate":null,"fields":[],"attachmentSummaries":[]}
                """);
        after.setDemandStatus("待设计");

        when(intakeMapper.findById(213L)).thenReturn(before, after);
        when(attachmentService.listIntakeAttachments(213L)).thenReturn(List.of());
        when(intakeHistoryMapper.findRecentByIntakeId(213L, 20)).thenReturn(List.of());

        IntakeStageActionRequest request = new IntakeStageActionRequest();
        request.setAction("CONFIRM_SCHEDULING");
        request.setPlannedTestingStartDate("2026/04/09");

        service.advanceStage(213L, request, "admin");

        ArgumentCaptor<String> structuredJsonCaptor = ArgumentCaptor.forClass(String.class);
        verify(intakeMapper).updateManagementFields(eq(213L), structuredJsonCaptor.capture(), any(), eq("待设计"));
        assertTrue(structuredJsonCaptor.getValue().contains("\"plannedTestingStartDate\":\"2026/04/09\""));
        assertTrue(structuredJsonCaptor.getValue().contains("\"plannedReleaseDate\":null"));
    }

    @Test
    void advanceStage_shouldRejectReleaseDateBeforeTestingDateWhenConfirmScheduling() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeService service = new IntakeService(
                intakeMapper,
                mock(IntakeHistoryMapper.class),
                mock(AttachmentService.class),
                new IntakeStructuredDataExtractor(),
                mock(IntakeEnrichmentService.class),
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity before = new IntakeRecordEntity();
        before.setId(214L);
        before.setStructuredDataJson("""
                {"category":"需求审批","approvalCode":"REQ-214","requirementType":"研发需求","requirementName":"排期需求","fields":[],"attachmentSummaries":[]}
                """);
        before.setDemandStatus("待排期");
        when(intakeMapper.findById(214L)).thenReturn(before);

        IntakeStageActionRequest request = new IntakeStageActionRequest();
        request.setAction("CONFIRM_SCHEDULING");
        request.setPlannedTestingStartDate("2026/04/09");
        request.setPlannedReleaseDate("2026/04/08");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> service.advanceStage(214L, request, "admin"));

        assertEquals("预估上线日期不能早于预估提测日期", error.getMessage());
    }

    @Test
    void advanceStage_shouldConfirmAcceptanceAndMoveToPendingRelease() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeStructuredDataExtractor intakeStructuredDataExtractor = new IntakeStructuredDataExtractor();
        IntakeEnrichmentService intakeEnrichmentService = mock(IntakeEnrichmentService.class);

        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                attachmentService,
                intakeStructuredDataExtractor,
                intakeEnrichmentService,
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity before = new IntakeRecordEntity();
        before.setId(202L);
        before.setSenderName("product-user");
        before.setReceivedAt(LocalDateTime.of(2026, 4, 2, 10, 0));
        before.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"接口上线验收","proposerName":"产品同学","approvalCode":"REQ-001","submittedTime":"2026/4/2 10:00","requirementType":"研发需求","requirementDigest":"接口上线验收","requirementName":"接口上线验收","requirementSummary":"描述","department":"产品部","businessLine":"资产业务","remark":"普通","estimatedEffort":"4h","plannedDueDate":"2026/04/02","developmentStartedDate":"2026/04/02","actualEffort":"5h","testingStartedDate":"2026/04/03","actualCompletedTime":"2026/04/04","acceptanceTime":null,"releasedTime":null,"projectHint":"资产业务","fields":[],"attachmentSummaries":[]}
                """);
        before.setDemandStatus("待验收");

        IntakeRecordEntity after = new IntakeRecordEntity();
        after.setId(202L);
        after.setSenderName("product-user");
        after.setReceivedAt(LocalDateTime.of(2026, 4, 2, 10, 0));
        after.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"接口上线验收","proposerName":"产品同学","approvalCode":"REQ-001","submittedTime":"2026/4/2 10:00","requirementType":"研发需求","requirementDigest":"接口上线验收","requirementName":"接口上线验收","requirementSummary":"描述","department":"产品部","businessLine":"资产业务","remark":"普通","estimatedEffort":"4h","plannedDueDate":"2026/04/02","developmentStartedDate":"2026/04/02","actualEffort":"5h","testingStartedDate":"2026/04/03","actualCompletedTime":"2026/04/04","acceptanceTime":"2026/04/06","releasedTime":null,"projectHint":"资产业务","fields":[],"attachmentSummaries":[]}
                """);
        after.setDemandStatus("待上线");

        when(intakeMapper.findById(202L)).thenReturn(before, after);
        when(attachmentService.listIntakeAttachments(202L)).thenReturn(List.of());
        when(intakeHistoryMapper.findRecentByIntakeId(202L, 20)).thenReturn(List.of());

        IntakeStageActionRequest request = new IntakeStageActionRequest();
        request.setAction("CONFIRM_ACCEPTANCE");
        request.setAcceptanceTime("2026/04/06");
        request.setOccurredAt("2026/04/06");

        service.advanceStage(202L, request, "admin");

        ArgumentCaptor<String> structuredJsonCaptor = ArgumentCaptor.forClass(String.class);
        verify(intakeMapper).updateManagementFields(eq(202L), structuredJsonCaptor.capture(), any(), eq("待上线"));
        assertTrue(structuredJsonCaptor.getValue().contains("\"acceptanceTime\":\"2026/04/06\""));
        verify(intakeHistoryMapper).insert(any());
        verify(intakeHistoryMapper).findRecentByIntakeId(202L, 20);
    }

    @Test
    void advanceStage_shouldSubmitTestingAndRecordActualTestingDate() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeStructuredDataExtractor intakeStructuredDataExtractor = new IntakeStructuredDataExtractor();
        IntakeEnrichmentService intakeEnrichmentService = mock(IntakeEnrichmentService.class);

        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                attachmentService,
                intakeStructuredDataExtractor,
                intakeEnrichmentService,
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity before = new IntakeRecordEntity();
        before.setId(213L);
        before.setSenderName("tester");
        before.setReceivedAt(LocalDateTime.of(2026, 4, 8, 10, 0));
        before.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"开发完成提交测试","proposerName":"产品同学","approvalCode":"REQ-213","submittedTime":"2026/4/8 10:00","requirementType":"研发需求","requirementDigest":"提交测试","requirementName":"提交测试需求","requirementSummary":"描述","department":"产品部","businessLine":"资产业务","remark":"普通","plannedDueDate":"2026/04/08","developmentStartedDate":"2026/04/08","actualEffort":null,"testingStartedDate":null,"actualCompletedTime":null,"acceptanceTime":null,"releasedTime":null,"projectHint":"资产业务","fields":[],"attachmentSummaries":[]}
                """);
        before.setDemandStatus("开发中");

        IntakeRecordEntity after = new IntakeRecordEntity();
        after.setId(213L);
        after.setSenderName("tester");
        after.setReceivedAt(LocalDateTime.of(2026, 4, 8, 10, 0));
        after.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"开发完成提交测试","proposerName":"产品同学","approvalCode":"REQ-213","submittedTime":"2026/4/8 10:00","requirementType":"研发需求","requirementDigest":"提交测试","requirementName":"提交测试需求","requirementSummary":"描述","department":"产品部","businessLine":"资产业务","remark":"普通","plannedDueDate":"2026/04/08","developmentStartedDate":"2026/04/08","actualEffort":"4h","testingStartedDate":"2026/04/09","actualCompletedTime":"2026/04/09","acceptanceTime":null,"releasedTime":null,"projectHint":"资产业务","fields":[],"attachmentSummaries":[]}
                """);
        after.setDemandStatus("测试中");

        when(intakeMapper.findById(213L)).thenReturn(before, after);
        when(attachmentService.listIntakeAttachments(213L)).thenReturn(List.of());
        when(intakeHistoryMapper.findRecentByIntakeId(213L, 20)).thenReturn(List.of());

        IntakeStageActionRequest request = new IntakeStageActionRequest();
        request.setAction("SUBMIT_TESTING");
        request.setActualEffort("4h");
        request.setActualCompletedTime("2026/04/09");
        request.setOccurredAt("2026/04/09");

        service.advanceStage(213L, request, "admin");

        ArgumentCaptor<String> structuredJsonCaptor = ArgumentCaptor.forClass(String.class);
        verify(intakeMapper).updateManagementFields(eq(213L), structuredJsonCaptor.capture(), any(), eq("测试中"));
        assertTrue(structuredJsonCaptor.getValue().contains("\"testingStartedDate\":\"2026/04/09\""));
        ArgumentCaptor<IntakeHistoryEntity> historyCaptor = ArgumentCaptor.forClass(IntakeHistoryEntity.class);
        verify(intakeHistoryMapper).insert(historyCaptor.capture());
        assertEquals("提交测试", historyCaptor.getValue().getActionSummary());
        assertTrue(historyCaptor.getValue().getDetailText().contains("实际提测日期：- -> 2026/04/09"));
    }

    @Test
    void advanceStage_shouldPassTestingAndMoveToPendingAcceptance() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeStructuredDataExtractor intakeStructuredDataExtractor = new IntakeStructuredDataExtractor();
        IntakeEnrichmentService intakeEnrichmentService = mock(IntakeEnrichmentService.class);

        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                attachmentService,
                intakeStructuredDataExtractor,
                intakeEnrichmentService,
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity before = new IntakeRecordEntity();
        before.setId(212L);
        before.setSenderName("tester");
        before.setReceivedAt(LocalDateTime.of(2026, 4, 8, 10, 0));
        before.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"测试完成提交验收","proposerName":"产品同学","approvalCode":"REQ-212","submittedTime":"2026/4/8 10:00","requirementType":"研发需求","requirementDigest":"提交验收","requirementName":"提交验收需求","requirementSummary":"描述","department":"产品部","businessLine":"资产业务","remark":"普通","estimatedEffort":"4h","plannedDueDate":"2026/04/08","developmentStartedDate":"2026/04/08","actualEffort":"4h","testingStartedDate":"2026/04/09","actualCompletedTime":"2026/04/09","acceptanceTime":null,"releasedTime":null,"projectHint":"资产业务","fields":[],"attachmentSummaries":[]}
                """);
        before.setDemandStatus("测试中");

        IntakeRecordEntity after = new IntakeRecordEntity();
        after.setId(212L);
        after.setSenderName("tester");
        after.setReceivedAt(LocalDateTime.of(2026, 4, 8, 10, 0));
        after.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"测试完成提交验收","proposerName":"产品同学","approvalCode":"REQ-212","submittedTime":"2026/4/8 10:00","requirementType":"研发需求","requirementDigest":"提交验收","requirementName":"提交验收需求","requirementSummary":"描述","department":"产品部","businessLine":"资产业务","remark":"普通","estimatedEffort":"4h","plannedDueDate":"2026/04/08","developmentStartedDate":"2026/04/08","actualEffort":"4h","testingStartedDate":"2026/04/09","actualCompletedTime":"2026/04/09","scheduledAcceptanceDate":"2026/04/11","actualTestingEffort":"2h","actualTestingCompletedDate":"2026/04/10","acceptanceTime":null,"releasedTime":null,"projectHint":"资产业务","fields":[],"attachmentSummaries":[]}
                """);
        after.setDemandStatus("待验收");

        when(intakeMapper.findById(212L)).thenReturn(before, after);
        when(attachmentService.listIntakeAttachments(212L)).thenReturn(List.of());
        when(intakeHistoryMapper.findRecentByIntakeId(212L, 20)).thenReturn(List.of());

        IntakeStageActionRequest request = new IntakeStageActionRequest();
        request.setAction("PASS_TESTING");
        request.setScheduledAcceptanceDate("2026/04/11");
        request.setActualTestingEffort("2h");
        request.setActualTestingCompletedDate("2026/04/10");

        service.advanceStage(212L, request, "admin");

        ArgumentCaptor<String> structuredJsonCaptor = ArgumentCaptor.forClass(String.class);
        verify(intakeMapper).updateManagementFields(eq(212L), structuredJsonCaptor.capture(), any(), eq("待验收"));
        assertTrue(structuredJsonCaptor.getValue().contains("\"testingStartedDate\":\"2026/04/09\""));
        assertTrue(structuredJsonCaptor.getValue().contains("\"scheduledAcceptanceDate\":\"2026/04/11\""));
        assertTrue(structuredJsonCaptor.getValue().contains("\"actualTestingEffort\":\"2h\""));
        assertTrue(structuredJsonCaptor.getValue().contains("\"actualTestingCompletedDate\":\"2026/04/10\""));
        ArgumentCaptor<IntakeHistoryEntity> historyCaptor = ArgumentCaptor.forClass(IntakeHistoryEntity.class);
        verify(intakeHistoryMapper).insert(historyCaptor.capture());
        assertEquals("测试通过", historyCaptor.getValue().getActionSummary());
        assertTrue(historyCaptor.getValue().getDetailText().contains("需求状态：测试中 -> 待验收"));
    }

    @Test
    void advanceStage_shouldConfirmReleaseAndRecordReleaseDate() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeStructuredDataExtractor intakeStructuredDataExtractor = new IntakeStructuredDataExtractor();
        IntakeEnrichmentService intakeEnrichmentService = mock(IntakeEnrichmentService.class);

        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                attachmentService,
                intakeStructuredDataExtractor,
                intakeEnrichmentService,
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity before = new IntakeRecordEntity();
        before.setId(214L);
        before.setSenderName("release-user");
        before.setReceivedAt(LocalDateTime.of(2026, 4, 10, 10, 0));
        before.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"确认上线测试","proposerName":"产品同学","approvalCode":"REQ-214","submittedTime":"2026/4/10 10:00","requirementType":"研发需求","requirementDigest":"确认上线","requirementName":"确认上线测试","requirementSummary":"描述","department":"产品部","businessLine":"资产业务","remark":"普通","plannedDueDate":"2026/04/10","developmentStartedDate":"2026/04/08","actualEffort":"4h","testingStartedDate":"2026/04/09","actualCompletedTime":"2026/04/09","acceptanceTime":null,"releasedTime":null,"projectHint":"资产业务","fields":[],"attachmentSummaries":[]}
                """);
        before.setDemandStatus("待上线");

        IntakeRecordEntity after = new IntakeRecordEntity();
        after.setId(214L);
        after.setSenderName("release-user");
        after.setReceivedAt(LocalDateTime.of(2026, 4, 10, 10, 0));
        after.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"确认上线测试","proposerName":"产品同学","approvalCode":"REQ-214","submittedTime":"2026/4/10 10:00","requirementType":"研发需求","requirementDigest":"确认上线","requirementName":"确认上线测试","requirementSummary":"描述","department":"产品部","businessLine":"资产业务","remark":"普通","plannedDueDate":"2026/04/10","developmentStartedDate":"2026/04/08","actualEffort":"4h","testingStartedDate":"2026/04/09","actualCompletedTime":"2026/04/09","acceptanceTime":null,"releasedTime":"2026/04/11","projectHint":"资产业务","fields":[],"attachmentSummaries":[]}
                """);
        after.setDemandStatus("已完成");

        when(intakeMapper.findById(214L)).thenReturn(before, after);
        when(attachmentService.listIntakeAttachments(214L)).thenReturn(List.of());
        when(intakeHistoryMapper.findRecentByIntakeId(214L, 20)).thenReturn(List.of());

        IntakeStageActionRequest request = new IntakeStageActionRequest();
        request.setAction("CONFIRM_RELEASE");
        request.setOccurredAt("2026/04/11");

        service.advanceStage(214L, request, "admin");

        ArgumentCaptor<String> structuredJsonCaptor = ArgumentCaptor.forClass(String.class);
        verify(intakeMapper).updateManagementFields(eq(214L), structuredJsonCaptor.capture(), any(), eq("已完成"));
        assertTrue(structuredJsonCaptor.getValue().contains("\"releasedTime\":\"2026/04/11\""));
        ArgumentCaptor<IntakeHistoryEntity> historyCaptor = ArgumentCaptor.forClass(IntakeHistoryEntity.class);
        verify(intakeHistoryMapper).insert(historyCaptor.capture());
        assertEquals("确认上线", historyCaptor.getValue().getActionSummary());
        assertTrue(historyCaptor.getValue().getDetailText().contains("实际上线日期：- -> 2026/04/11"));
    }

    @Test
    void advanceStage_shouldCloseDemandWithReason() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeStructuredDataExtractor intakeStructuredDataExtractor = new IntakeStructuredDataExtractor();
        IntakeEnrichmentService intakeEnrichmentService = mock(IntakeEnrichmentService.class);

        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                attachmentService,
                intakeStructuredDataExtractor,
                intakeEnrichmentService,
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity before = new IntakeRecordEntity();
        before.setId(203L);
        before.setSenderName("product-user");
        before.setReceivedAt(LocalDateTime.of(2026, 4, 3, 10, 0));
        before.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"接口改造申请","proposerName":"产品同学","approvalCode":"REQ-203","submittedTime":"2026/4/3 10:00","requirementType":"研发需求","requirementDigest":"接口改造","requirementName":"接口改造申请","requirementSummary":"描述","department":"产品部","businessLine":"资产业务","remark":"普通","estimatedEffort":"4h","plannedDueDate":"2026/04/08","developmentStartedDate":null,"actualEffort":null,"testingStartedDate":null,"actualCompletedTime":null,"acceptanceTime":null,"releasedTime":null,"projectHint":"资产业务","fields":[],"attachmentSummaries":[]}
                """);
        before.setDemandStatus("待排期");

        IntakeRecordEntity after = new IntakeRecordEntity();
        after.setId(203L);
        after.setSenderName("product-user");
        after.setReceivedAt(LocalDateTime.of(2026, 4, 3, 10, 0));
        after.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"接口改造申请","proposerName":"产品同学","approvalCode":"REQ-203","submittedTime":"2026/4/3 10:00","requirementType":"研发需求","requirementDigest":"接口改造","requirementName":"接口改造申请","requirementSummary":"描述","department":"产品部","businessLine":"资产业务","remark":"普通","estimatedEffort":"4h","plannedDueDate":"2026/04/08","developmentStartedDate":null,"actualEffort":null,"testingStartedDate":null,"actualCompletedTime":null,"acceptanceTime":null,"releasedTime":null,"closedTime":"2026/04/04","closeReason":"业务取消","projectHint":"资产业务","fields":[],"attachmentSummaries":[]}
                """);
        after.setDemandStatus("终止关闭");

        when(intakeMapper.findById(203L)).thenReturn(before, after);
        when(attachmentService.listIntakeAttachments(203L)).thenReturn(List.of());
        when(intakeHistoryMapper.findRecentByIntakeId(203L, 20)).thenReturn(List.of());

        IntakeStageActionRequest request = new IntakeStageActionRequest();
        request.setAction("CLOSE_REQUIREMENT");
        request.setCloseReason("业务取消");
        request.setOccurredAt("2026/04/04");

        service.advanceStage(203L, request, "admin");

        ArgumentCaptor<String> structuredJsonCaptor = ArgumentCaptor.forClass(String.class);
        verify(intakeMapper).updateManagementFields(eq(203L), structuredJsonCaptor.capture(), any(), eq("终止关闭"));
        assertTrue(structuredJsonCaptor.getValue().contains("\"closedTime\":\"2026/04/04\""));
        assertTrue(structuredJsonCaptor.getValue().contains("\"closeReason\":\"业务取消\""));
        ArgumentCaptor<IntakeHistoryEntity> historyCaptor = ArgumentCaptor.forClass(IntakeHistoryEntity.class);
        verify(intakeHistoryMapper).insert(historyCaptor.capture());
        assertEquals("关闭需求", historyCaptor.getValue().getActionSummary());
        assertTrue(historyCaptor.getValue().getDetailText().contains("关闭原因：- -> 业务取消"));
    }

    @Test
    void detail_shouldNormalizeLegacyRequirementTypeGenerateBranchAndBackfillProposer() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeStructuredDataExtractor intakeStructuredDataExtractor = new IntakeStructuredDataExtractor();
        IntakeEnrichmentService intakeEnrichmentService = mock(IntakeEnrichmentService.class);

        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                attachmentService,
                intakeStructuredDataExtractor,
                intakeEnrichmentService,
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity entity = new IntakeRecordEntity();
        entity.setId(301L);
        entity.setSenderName("admin");
        entity.setReceivedAt(LocalDateTime.of(2026, 4, 1, 10, 0));
        entity.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"范怡的系统开发2.0","proposerName":null,"approvalCode":"202603240005","submittedTime":"2026/3/24 11:54","requirementType":"研发","requirementDigest":"新增分账核验规则并改造接口","requirementName":"里易二轮车换电项目迭代优化（三期）——新增分账核验规则","requirementSummary":"描述","department":"产品部","businessLine":"设备运营","remark":"高优","estimatedEffort":null,"plannedDueDate":null,"developmentStartedDate":null,"actualEffort":null,"testingStartedDate":null,"actualCompletedTime":null,"acceptanceTime":null,"releasedTime":null,"projectHint":"设备运营","fields":[],"attachmentSummaries":[]}
                """);
        entity.setDemandStatus("已收录");
        entity.setEnrichmentStatus("SUCCEEDED");
        entity.setIntakeStatus("待整理");

        when(intakeMapper.findById(301L)).thenReturn(entity);
        when(attachmentService.listIntakeAttachments(301L)).thenReturn(List.of());
        when(intakeHistoryMapper.findRecentByIntakeId(301L, 20)).thenReturn(List.of());

        var detail = service.detail(301L);

        assertEquals("范怡", detail.structuredData().proposerName());
        assertEquals("研发需求", detail.structuredData().requirementType());
        assertEquals("feature/liyi_ebike_split_202603240005", detail.structuredData().developmentBranchName());
    }

    @Test
    void detail_shouldMergePartialFormalFieldsWithLegacyAiPayload() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                attachmentService,
                new IntakeStructuredDataExtractor(),
                mock(IntakeEnrichmentService.class),
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity entity = new IntakeRecordEntity();
        entity.setId(302L);
        entity.setBusinessLine("账单管理");
        entity.setRequirementDigest("需求描述：趣学呗平台因为账户已经被封控");
        entity.setStructuredDataJson("""
                {"category":"需求审批","requirementName":"易单通、趣学呗业财凭证修改","requirementDigest":"线上还款凭证推送调整","businessLine":"数智金融","fields":[{"label":"需求名称","value":"易单通、趣学呗业财凭证修改"}],"attachmentSummaries":[]}
                """);
        entity.setEnrichmentStatus("SUCCEEDED");
        entity.setIntakeStatus("待整理");
        when(intakeMapper.findById(302L)).thenReturn(entity);
        when(attachmentService.listIntakeAttachments(302L)).thenReturn(List.of());
        when(intakeHistoryMapper.findRecentByIntakeId(302L, 20)).thenReturn(List.of());

        var detail = service.detail(302L);

        assertEquals("账单管理", detail.structuredData().businessLine());
        assertEquals("易单通、趣学呗业财凭证修改", detail.structuredData().requirementName());
        assertEquals("线上还款凭证推送调整", detail.structuredData().requirementDigest());
        assertEquals(1, detail.structuredData().fields().size());
    }

    @Test
    void updateZentaoLink_shouldPersistUrlAndRecordHistory() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeStructuredDataExtractor intakeStructuredDataExtractor = new IntakeStructuredDataExtractor();
        IntakeEnrichmentService intakeEnrichmentService = mock(IntakeEnrichmentService.class);

        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                attachmentService,
                intakeStructuredDataExtractor,
                intakeEnrichmentService,
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity before = new IntakeRecordEntity();
        before.setId(401L);
        before.setSenderName("admin");
        before.setReceivedAt(LocalDateTime.of(2026, 4, 1, 10, 0));
        before.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"周拓的系统开发2.0","proposerName":"周拓","approvalCode":"202603250009","submittedTime":"2026/3/25 16:17","requirementType":"研发需求","developmentBranchName":"feature/req-202603250009","zentaoUrl":null,"requirementDigest":"沃橙绑卡","requirementName":"沃橙绑卡需求","requirementSummary":"描述","department":"供应链业务部","businessLine":"供应链科技","remark":"高优","estimatedEffort":"2d","plannedDueDate":"2026/04/05","developmentStartedDate":null,"actualEffort":null,"testingStartedDate":null,"actualCompletedTime":null,"acceptanceTime":null,"releasedTime":null,"projectHint":"供应链科技","fields":[],"attachmentSummaries":[]}
                """);
        before.setDemandStatus("待排期");
        before.setEnrichmentStatus("SUCCEEDED");
        before.setIntakeStatus("待整理");

        IntakeRecordEntity after = new IntakeRecordEntity();
        after.setId(401L);
        after.setSenderName("admin");
        after.setReceivedAt(LocalDateTime.of(2026, 4, 1, 10, 0));
        after.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"周拓的系统开发2.0","proposerName":"周拓","approvalCode":"202603250009","submittedTime":"2026/3/25 16:17","requirementType":"研发需求","developmentBranchName":"feature/req-202603250009","zentaoUrl":"https://zentao.example.com/story-view-123.html","requirementDigest":"沃橙绑卡","requirementName":"沃橙绑卡需求","requirementSummary":"描述","department":"供应链业务部","businessLine":"供应链科技","remark":"高优","estimatedEffort":"2d","plannedDueDate":"2026/04/05","developmentStartedDate":null,"actualEffort":null,"testingStartedDate":null,"actualCompletedTime":null,"acceptanceTime":null,"releasedTime":null,"projectHint":"供应链科技","fields":[],"attachmentSummaries":[]}
                """);
        after.setDemandStatus("待排期");
        after.setEnrichmentStatus("SUCCEEDED");
        after.setIntakeStatus("待整理");

        when(intakeMapper.findById(401L)).thenReturn(before, after);
        when(attachmentService.listIntakeAttachments(401L)).thenReturn(List.of());
        when(intakeHistoryMapper.findRecentByIntakeId(401L, 20)).thenReturn(List.of());

        IntakeZentaoLinkRequest request = new IntakeZentaoLinkRequest();
        request.setZentaoUrl("https://zentao.example.com/story-view-123.html");

        var detail = service.updateZentaoLink(401L, request, "admin");

        ArgumentCaptor<String> structuredJsonCaptor = ArgumentCaptor.forClass(String.class);
        verify(intakeMapper).updateStructuredData(eq(401L), structuredJsonCaptor.capture());
        assertTrue(structuredJsonCaptor.getValue().contains("\"zentaoUrl\":\"https://zentao.example.com/story-view-123.html\""));
        assertTrue(structuredJsonCaptor.getValue().contains("\"developmentBranchName\":\"feature/req-202603250009\""));
        verify(intakeHistoryMapper).insert(any());
        assertEquals("https://zentao.example.com/story-view-123.html", detail.structuredData().zentaoUrl());
        assertEquals("feature/req-202603250009", detail.structuredData().developmentBranchName());
    }

    @Test
    void updateBusinessLine_shouldPersistBusinessLineForCompletedHistoricalDemand() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        BusinessLineMapper businessLineMapper = mock(BusinessLineMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeStructuredDataExtractor intakeStructuredDataExtractor = new IntakeStructuredDataExtractor();
        IntakeEnrichmentService intakeEnrichmentService = mock(IntakeEnrichmentService.class);

        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                mock(IntakeWorkItemRelationMapper.class),
                businessLineMapper,
                attachmentService,
                intakeStructuredDataExtractor,
                intakeEnrichmentService,
                mock(CodexCliSqlDraftGenerator.class),
                null,
                new ObjectMapper()
        );

        BusinessLineEntity targetBusinessLine = new BusinessLineEntity();
        targetBusinessLine.setBusinessLineCode("BL000009");
        targetBusinessLine.setBusinessLineName("资产业务");
        targetBusinessLine.setEnabled(true);
        when(businessLineMapper.findByName("资产业务")).thenReturn(targetBusinessLine);

        IntakeRecordEntity before = new IntakeRecordEntity();
        before.setId(403L);
        before.setSenderName("admin");
        before.setReceivedAt(LocalDateTime.of(2026, 4, 1, 10, 0));
        before.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"周拓的系统开发2.0","proposerName":"周拓","approvalCode":"202603250009","submittedTime":"2026/3/25 16:17","requirementType":"研发需求","developmentBranchName":"feature/req-202603250009","zentaoUrl":"https://zentao.example.com/story-view-123.html","requirementDigest":"沃橙绑卡","requirementName":"沃橙绑卡需求","requirementSummary":"描述","department":"供应链业务部","businessLine":"供应链科技","remark":"高优","estimatedEffort":"2d","plannedDueDate":"2026/04/05","developmentStartedDate":null,"actualEffort":null,"testingStartedDate":null,"actualCompletedTime":null,"scheduledAcceptanceDate":"2026/04/07","actualTestingEffort":"3h","actualTestingCompletedDate":"2026/04/08","acceptanceTime":"2026/04/08","releasedTime":"2026/04/09","projectHint":"供应链科技","fields":[{"label":"审批编号","value":"202603250009"}],"attachmentSummaries":[]}
                """);
        before.setDemandStatus("已完成");
        before.setEnrichmentStatus("SUCCEEDED");
        before.setIntakeStatus("待整理");

        IntakeRecordEntity after = new IntakeRecordEntity();
        after.setId(403L);
        after.setSenderName("admin");
        after.setReceivedAt(LocalDateTime.of(2026, 4, 1, 10, 0));
        after.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"周拓的系统开发2.0","proposerName":"周拓","approvalCode":"202603250009","submittedTime":"2026/3/25 16:17","requirementType":"研发需求","developmentBranchName":"feature/req-202603250009","zentaoUrl":"https://zentao.example.com/story-view-123.html","requirementDigest":"沃橙绑卡","requirementName":"沃橙绑卡需求","requirementSummary":"描述","department":"供应链业务部","businessLine":"资产业务","remark":"高优","estimatedEffort":"2d","plannedDueDate":"2026/04/05","developmentStartedDate":null,"actualEffort":null,"testingStartedDate":null,"actualCompletedTime":null,"scheduledAcceptanceDate":"2026/04/07","actualTestingEffort":"3h","actualTestingCompletedDate":"2026/04/08","acceptanceTime":"2026/04/08","releasedTime":"2026/04/09","projectHint":"资产业务","fields":[{"label":"审批编号","value":"202603250009"}],"attachmentSummaries":[]}
                """);
        after.setDemandStatus("已完成");
        after.setEnrichmentStatus("SUCCEEDED");
        after.setIntakeStatus("待整理");

        when(intakeMapper.findById(403L)).thenReturn(before, after);
        when(attachmentService.listIntakeAttachments(403L)).thenReturn(List.of());
        when(intakeHistoryMapper.findRecentByIntakeId(403L, 20)).thenReturn(List.of());

        IntakeBusinessLineUpdateRequest request = new IntakeBusinessLineUpdateRequest();
        request.setBusinessLine("资产业务");

        var detail = service.updateBusinessLine(403L, request, "admin");

        ArgumentCaptor<String> structuredJsonCaptor = ArgumentCaptor.forClass(String.class);
        verify(intakeMapper).updateStructuredData(eq(403L), structuredJsonCaptor.capture());
        assertTrue(structuredJsonCaptor.getValue().contains("\"businessLine\":\"资产业务\""));
        assertTrue(structuredJsonCaptor.getValue().contains("\"projectHint\":\"资产业务\""));
        assertTrue(structuredJsonCaptor.getValue().contains("\"zentaoUrl\":\"https://zentao.example.com/story-view-123.html\""));
        assertTrue(structuredJsonCaptor.getValue().contains("\"scheduledAcceptanceDate\":\"2026/04/07\""));
        assertTrue(structuredJsonCaptor.getValue().contains("\"actualTestingEffort\":\"3h\""));
        assertTrue(structuredJsonCaptor.getValue().contains("\"actualTestingCompletedDate\":\"2026/04/08\""));
        assertTrue(structuredJsonCaptor.getValue().contains("\"fields\":[{\"label\":\"审批编号\",\"value\":\"202603250009\"}]"));
        ArgumentCaptor<IntakeHistoryEntity> historyCaptor = ArgumentCaptor.forClass(IntakeHistoryEntity.class);
        verify(intakeHistoryMapper).insert(historyCaptor.capture());
        assertEquals("修改业务线", historyCaptor.getValue().getActionSummary());
        // 名称（编码）（REQ-a4dda753）：改后的业务线有编码就带上；改前的旧数据没有编码，只写名称
        assertTrue(historyCaptor.getValue().getDetailText().contains("业务线：供应链科技 -> 资产业务（BL000009）"));
        assertEquals("资产业务", detail.structuredData().businessLine());
        assertEquals("资产业务", detail.structuredData().projectHint());
    }

    @Test
    void updateBusinessLine_shouldRejectDisabledBusinessLine() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        BusinessLineMapper businessLineMapper = mock(BusinessLineMapper.class);
        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                mock(IntakeWorkItemRelationMapper.class),
                businessLineMapper,
                mock(AttachmentService.class),
                new IntakeStructuredDataExtractor(),
                mock(IntakeEnrichmentService.class),
                mock(CodexCliSqlDraftGenerator.class),
                null,
                new ObjectMapper()
        );

        IntakeRecordEntity entity = new IntakeRecordEntity();
        entity.setId(404L);
        entity.setStructuredDataJson("""
                {"requirementType":"研发需求","businessLine":"供应链科技","projectHint":"供应链科技","fields":[],"attachmentSummaries":[]}
                """);
        when(intakeMapper.findById(404L)).thenReturn(entity);

        BusinessLineEntity disabled = new BusinessLineEntity();
        disabled.setBusinessLineName("资产业务");
        disabled.setEnabled(false);
        when(businessLineMapper.findByName("资产业务")).thenReturn(disabled);

        IntakeBusinessLineUpdateRequest request = new IntakeBusinessLineUpdateRequest();
        request.setBusinessLine("资产业务");

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.updateBusinessLine(404L, request, "admin"));
        assertEquals("业务线不存在或未启用：资产业务", ex.getMessage());
        verify(intakeMapper, never()).updateStructuredData(eq(404L), any());
        verify(intakeHistoryMapper, never()).insert(any());
    }

    @Test
    void updateRequirementType_shouldPersistTypeClearBranchAndRecordHistory() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeStructuredDataExtractor intakeStructuredDataExtractor = new IntakeStructuredDataExtractor();
        IntakeEnrichmentService intakeEnrichmentService = mock(IntakeEnrichmentService.class);

        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                attachmentService,
                intakeStructuredDataExtractor,
                intakeEnrichmentService,
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity before = new IntakeRecordEntity();
        before.setId(405L);
        before.setSenderName("admin");
        before.setReceivedAt(LocalDateTime.of(2026, 4, 1, 10, 0));
        before.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"周拓的系统开发2.0","proposerName":"周拓","approvalCode":"202603250009","submittedTime":"2026/3/25 16:17","requirementType":"研发需求","developmentBranchName":"feature/req-202603250009","requirementDigest":"沃橙绑卡","requirementName":"沃橙绑卡需求","requirementSummary":"描述","department":"供应链业务部","businessLine":"供应链科技","remark":"高优","estimatedEffort":"2d","plannedDueDate":"2026/04/05","projectHint":"供应链科技","fields":[],"attachmentSummaries":[]}
                """);
        before.setDemandStatus("待排期");
        before.setEnrichmentStatus("SUCCEEDED");
        before.setIntakeStatus("待整理");

        IntakeRecordEntity after = new IntakeRecordEntity();
        after.setId(405L);
        after.setSenderName("admin");
        after.setReceivedAt(LocalDateTime.of(2026, 4, 1, 10, 0));
        after.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"周拓的系统开发2.0","proposerName":"周拓","approvalCode":"202603250009","submittedTime":"2026/3/25 16:17","requirementType":"数据提取/运维","developmentBranchName":null,"requirementDigest":"沃橙绑卡","requirementName":"沃橙绑卡需求","requirementSummary":"描述","department":"供应链业务部","businessLine":"供应链科技","remark":"高优","estimatedEffort":"2d","plannedDueDate":"2026/04/05","projectHint":"供应链科技","fields":[],"attachmentSummaries":[]}
                """);
        after.setDemandStatus("待排期");
        after.setEnrichmentStatus("SUCCEEDED");
        after.setIntakeStatus("待整理");

        when(intakeMapper.findById(405L)).thenReturn(before, after);
        when(attachmentService.listIntakeAttachments(405L)).thenReturn(List.of());
        when(intakeHistoryMapper.findRecentByIntakeId(405L, 20)).thenReturn(List.of());

        IntakeRequirementTypeUpdateRequest request = new IntakeRequirementTypeUpdateRequest();
        request.setRequirementType("数据提取/运维");

        var detail = service.updateRequirementType(405L, request, "admin");

        ArgumentCaptor<IntakeRecordEntity> formalEntityCaptor = ArgumentCaptor.forClass(IntakeRecordEntity.class);
        verify(intakeMapper).updateFormalFields(formalEntityCaptor.capture());
        assertEquals("数据提取/运维", formalEntityCaptor.getValue().getRequirementType());
        assertNull(formalEntityCaptor.getValue().getDevelopmentBranchName());

        ArgumentCaptor<String> structuredJsonCaptor = ArgumentCaptor.forClass(String.class);
        verify(intakeMapper).updateStructuredData(eq(405L), structuredJsonCaptor.capture());
        assertTrue(structuredJsonCaptor.getValue().contains("\"requirementType\":\"数据提取/运维\""));
        assertTrue(structuredJsonCaptor.getValue().contains("\"developmentBranchName\":null"));

        ArgumentCaptor<IntakeHistoryEntity> historyCaptor = ArgumentCaptor.forClass(IntakeHistoryEntity.class);
        verify(intakeHistoryMapper).insert(historyCaptor.capture());
        assertEquals("修改需求类型", historyCaptor.getValue().getActionSummary());
        assertEquals("需求类型：研发需求 -> 数据提取/运维\n研发分支名：feature/req-202603250009 -> -",
                historyCaptor.getValue().getDetailText());
        assertEquals("admin", historyCaptor.getValue().getOperatorUserName());

        assertEquals("数据提取/运维", detail.structuredData().requirementType());
        assertNull(detail.structuredData().developmentBranchName());
    }

    @Test
    void updateRequirementType_shouldGenerateBranchWhenSwitchingToDevelopment() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeStructuredDataExtractor intakeStructuredDataExtractor = new IntakeStructuredDataExtractor();
        IntakeEnrichmentService intakeEnrichmentService = mock(IntakeEnrichmentService.class);

        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                attachmentService,
                intakeStructuredDataExtractor,
                intakeEnrichmentService,
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity before = new IntakeRecordEntity();
        before.setId(406L);
        before.setSenderName("admin");
        before.setReceivedAt(LocalDateTime.of(2026, 4, 1, 10, 0));
        before.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"运维同学的批量数据修复申请","proposerName":"运维同学","approvalCode":"202610280001","submittedTime":"2026/10/28 09:28","requirementType":"数据提取/运维","developmentBranchName":null,"requirementDigest":"批量修复历史还款数据","requirementName":"批量修复历史还款数据","requirementSummary":"描述","department":"运营支持部","businessLine":"资产业务","projectHint":"资产业务","fields":[],"attachmentSummaries":[]}
                """);
        before.setDemandStatus("已收录");
        before.setEnrichmentStatus("SUCCEEDED");
        before.setIntakeStatus("待整理");

        when(intakeMapper.findById(406L)).thenReturn(before, before);
        when(attachmentService.listIntakeAttachments(406L)).thenReturn(List.of());
        when(intakeHistoryMapper.findRecentByIntakeId(406L, 20)).thenReturn(List.of());

        IntakeRequirementTypeUpdateRequest request = new IntakeRequirementTypeUpdateRequest();
        request.setRequirementType("研发需求");

        var detail = service.updateRequirementType(406L, request, "admin");

        assertEquals("研发需求", detail.structuredData().requirementType());
        assertEquals("feature/repayment_data_fix_202610280001", detail.structuredData().developmentBranchName());

        ArgumentCaptor<String> structuredJsonCaptor = ArgumentCaptor.forClass(String.class);
        verify(intakeMapper).updateStructuredData(eq(406L), structuredJsonCaptor.capture());
        assertTrue(structuredJsonCaptor.getValue().contains("\"requirementType\":\"研发需求\""));
        assertTrue(structuredJsonCaptor.getValue().contains("\"developmentBranchName\":\"feature/repayment_data_fix_202610280001\""));

        ArgumentCaptor<IntakeHistoryEntity> historyCaptor = ArgumentCaptor.forClass(IntakeHistoryEntity.class);
        verify(intakeHistoryMapper).insert(historyCaptor.capture());
        assertEquals("需求类型：数据提取/运维 -> 研发需求\n研发分支名：- -> feature/repayment_data_fix_202610280001",
                historyCaptor.getValue().getDetailText());
    }

    @Test
    void updateRequirementType_shouldShortCircuitWhenTypeUnchanged() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);

        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                attachmentService,
                new IntakeStructuredDataExtractor(),
                mock(IntakeEnrichmentService.class),
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity entity = new IntakeRecordEntity();
        entity.setId(407L);
        entity.setSenderName("admin");
        entity.setReceivedAt(LocalDateTime.of(2026, 4, 1, 10, 0));
        entity.setStructuredDataJson("""
                {"requirementType":"研发需求","fields":[],"attachmentSummaries":[]}
                """);
        entity.setDemandStatus("已收录");
        entity.setEnrichmentStatus("SUCCEEDED");
        entity.setIntakeStatus("待整理");
        when(intakeMapper.findById(407L)).thenReturn(entity);
        when(attachmentService.listIntakeAttachments(407L)).thenReturn(List.of());
        when(intakeHistoryMapper.findRecentByIntakeId(407L, 20)).thenReturn(List.of());

        IntakeRequirementTypeUpdateRequest request = new IntakeRequirementTypeUpdateRequest();
        request.setRequirementType("研发需求");

        var detail = service.updateRequirementType(407L, request, "admin");

        assertEquals("研发需求", detail.structuredData().requirementType());
        verify(intakeMapper, never()).updateFormalFields(any());
        verify(intakeMapper, never()).updateStructuredData(any(), any());
        verify(intakeHistoryMapper, never()).insert(any());
    }

    @Test
    void updateRequirementType_shouldRejectInvalidOrBlankType() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);

        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                attachmentService,
                new IntakeStructuredDataExtractor(),
                mock(IntakeEnrichmentService.class),
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity entity = new IntakeRecordEntity();
        entity.setId(408L);
        entity.setStructuredDataJson("""
                {"requirementType":"研发需求","fields":[],"attachmentSummaries":[]}
                """);
        when(intakeMapper.findById(408L)).thenReturn(entity);

        IntakeRequirementTypeUpdateRequest invalidRequest = new IntakeRequirementTypeUpdateRequest();
        invalidRequest.setRequirementType("测试需求");
        IllegalArgumentException invalidEx = assertThrows(IllegalArgumentException.class,
                () -> service.updateRequirementType(408L, invalidRequest, "admin"));
        assertEquals("需求类型仅支持研发需求、数据提取/运维", invalidEx.getMessage());

        IntakeRequirementTypeUpdateRequest blankRequest = new IntakeRequirementTypeUpdateRequest();
        IllegalArgumentException blankEx = assertThrows(IllegalArgumentException.class,
                () -> service.updateRequirementType(408L, blankRequest, "admin"));
        assertEquals("需求类型不能为空", blankEx.getMessage());

        verify(intakeMapper, never()).updateStructuredData(any(), any());
        verify(intakeHistoryMapper, never()).insert(any());
    }

    @Test
    void updateDevelopmentBranch_shouldPersistBranchAndRecordHistory() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeStructuredDataExtractor intakeStructuredDataExtractor = new IntakeStructuredDataExtractor();
        IntakeEnrichmentService intakeEnrichmentService = mock(IntakeEnrichmentService.class);

        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                attachmentService,
                intakeStructuredDataExtractor,
                intakeEnrichmentService,
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity before = new IntakeRecordEntity();
        before.setId(402L);
        before.setSenderName("admin");
        before.setReceivedAt(LocalDateTime.of(2026, 4, 1, 10, 0));
        before.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"周拓的系统开发2.0","proposerName":"周拓","approvalCode":"202603250009","submittedTime":"2026/3/25 16:17","requirementType":"研发需求","developmentBranchName":"feature/req-202603250009","zentaoUrl":"https://zentao.example.com/story-view-123.html","requirementDigest":"沃橙绑卡","requirementName":"沃橙绑卡需求","requirementSummary":"描述","department":"供应链业务部","businessLine":"供应链科技","remark":"高优","estimatedEffort":"2d","plannedDueDate":"2026/04/05","developmentStartedDate":null,"actualEffort":null,"testingStartedDate":null,"actualCompletedTime":null,"acceptanceTime":null,"releasedTime":null,"projectHint":"供应链科技","fields":[],"attachmentSummaries":[]}
                """);
        before.setDemandStatus("待排期");
        before.setEnrichmentStatus("SUCCEEDED");
        before.setIntakeStatus("待整理");

        IntakeRecordEntity after = new IntakeRecordEntity();
        after.setId(402L);
        after.setSenderName("admin");
        after.setReceivedAt(LocalDateTime.of(2026, 4, 1, 10, 0));
        after.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"周拓的系统开发2.0","proposerName":"周拓","approvalCode":"202603250009","submittedTime":"2026/3/25 16:17","requirementType":"研发需求","developmentBranchName":"feature/custom_branch_202603250009","zentaoUrl":"https://zentao.example.com/story-view-123.html","requirementDigest":"沃橙绑卡","requirementName":"沃橙绑卡需求","requirementSummary":"描述","department":"供应链业务部","businessLine":"供应链科技","remark":"高优","estimatedEffort":"2d","plannedDueDate":"2026/04/05","developmentStartedDate":null,"actualEffort":null,"testingStartedDate":null,"actualCompletedTime":null,"acceptanceTime":null,"releasedTime":null,"projectHint":"供应链科技","fields":[],"attachmentSummaries":[]}
                """);
        after.setDemandStatus("待排期");
        after.setEnrichmentStatus("SUCCEEDED");
        after.setIntakeStatus("待整理");

        when(intakeMapper.findById(402L)).thenReturn(before, after);
        when(attachmentService.listIntakeAttachments(402L)).thenReturn(List.of());
        when(intakeHistoryMapper.findRecentByIntakeId(402L, 20)).thenReturn(List.of());

        IntakeDevelopmentBranchRequest request = new IntakeDevelopmentBranchRequest();
        request.setDevelopmentBranchName("feature/custom_branch_20260325");

        var detail = service.updateDevelopmentBranch(402L, request, "admin");

        ArgumentCaptor<String> structuredJsonCaptor = ArgumentCaptor.forClass(String.class);
        verify(intakeMapper).updateStructuredData(eq(402L), structuredJsonCaptor.capture());
        assertTrue(structuredJsonCaptor.getValue().contains("\"developmentBranchName\":\"feature/custom_branch_202603250009\""));
        assertTrue(structuredJsonCaptor.getValue().contains("\"zentaoUrl\":\"https://zentao.example.com/story-view-123.html\""));
        ArgumentCaptor<IntakeHistoryEntity> historyCaptor = ArgumentCaptor.forClass(IntakeHistoryEntity.class);
        verify(intakeHistoryMapper).insert(historyCaptor.capture());
        assertTrue(historyCaptor.getValue().getDetailText().contains("研发分支：feature/req-202603250009 -> feature/custom_branch_202603250009"));
        assertEquals("feature/custom_branch_202603250009", detail.structuredData().developmentBranchName());
        assertEquals("https://zentao.example.com/story-view-123.html", detail.structuredData().zentaoUrl());
    }

    @Test
    void advanceStage_shouldSaveDeliveryFilesForOperationsDemandCompletion() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeStructuredDataExtractor intakeStructuredDataExtractor = new IntakeStructuredDataExtractor();
        IntakeEnrichmentService intakeEnrichmentService = mock(IntakeEnrichmentService.class);

        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                attachmentService,
                intakeStructuredDataExtractor,
                intakeEnrichmentService,
                mock(CodexCliSqlDraftGenerator.class),
                new ObjectMapper()
        );

        IntakeRecordEntity before = new IntakeRecordEntity();
        before.setId(501L);
        before.setSenderName("ops-user");
        before.setReceivedAt(LocalDateTime.of(2026, 4, 2, 10, 0));
        before.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"数据修复申请","proposerName":"运维同学","approvalCode":"OPS-002","submittedTime":"2026/4/2 10:00","requirementType":"数据提取/运维","requirementDigest":"批量修复历史还款数据","requirementName":"批量修复历史还款数据","requirementSummary":"描述","department":"运营支持部","businessLine":"资产业务","remark":"紧急处理","estimatedEffort":"4h","plannedDueDate":"2026/04/02","developmentStartedDate":"2026/04/02","actualEffort":null,"testingStartedDate":null,"actualCompletedTime":null,"acceptanceTime":null,"releasedTime":null,"projectHint":"资产业务","fields":[],"attachmentSummaries":[]}
                """);
        before.setDemandStatus("待验收");

        IntakeRecordEntity after = new IntakeRecordEntity();
        after.setId(501L);
        after.setSenderName("ops-user");
        after.setReceivedAt(LocalDateTime.of(2026, 4, 2, 10, 0));
        after.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"数据修复申请","proposerName":"运维同学","approvalCode":"OPS-002","submittedTime":"2026/4/2 10:00","requirementType":"数据提取/运维","requirementDigest":"批量修复历史还款数据","requirementName":"批量修复历史还款数据","requirementSummary":"描述","department":"运营支持部","businessLine":"资产业务","remark":"紧急处理","estimatedEffort":"4h","plannedDueDate":"2026/04/02","developmentStartedDate":"2026/04/02","actualEffort":"5h","testingStartedDate":null,"actualCompletedTime":"2026/04/03","acceptanceTime":"2026/04/03","releasedTime":"2026/04/03","projectHint":"资产业务","fields":[],"attachmentSummaries":[]}
                """);
        after.setDemandStatus("已完成");

        when(intakeMapper.findById(501L)).thenReturn(before, after);
        when(attachmentService.listIntakeAttachments(501L)).thenReturn(List.of());
        when(intakeHistoryMapper.findRecentByIntakeId(501L, 20)).thenReturn(List.of());

        IntakeStageActionRequest request = new IntakeStageActionRequest();
        request.setAction("CONFIRM_ACCEPTANCE");
        request.setAcceptanceTime("2026/04/03");
        request.setOccurredAt("2026/04/03");

        MockMultipartFile dataFile = new MockMultipartFile(
                "dataFiles",
                "delivery-result.xlsx",
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                "demo".getBytes()
        );

        service.advanceStage(501L, request, List.of(dataFile), "admin");

        verify(attachmentService).saveIntakeDeliveryFiles(eq(501L), any());
        ArgumentCaptor<IntakeHistoryEntity> historyCaptor = ArgumentCaptor.forClass(IntakeHistoryEntity.class);
        verify(intakeHistoryMapper).insert(historyCaptor.capture());
        assertTrue(historyCaptor.getValue().getDetailText().contains("上传数据文件：delivery-result.xlsx"));
    }

    @Test
    void generateSqlDraft_shouldPersistDraftIntoStructuredDataAndHistory() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper intakeHistoryMapper = mock(IntakeHistoryMapper.class);
        AttachmentService attachmentService = mock(AttachmentService.class);
        IntakeStructuredDataExtractor intakeStructuredDataExtractor = new IntakeStructuredDataExtractor();
        IntakeEnrichmentService intakeEnrichmentService = mock(IntakeEnrichmentService.class);
        CodexCliSqlDraftGenerator sqlDraftGenerator = mock(CodexCliSqlDraftGenerator.class);

        IntakeService service = new IntakeService(
                intakeMapper,
                intakeHistoryMapper,
                attachmentService,
                intakeStructuredDataExtractor,
                intakeEnrichmentService,
                sqlDraftGenerator,
                new ObjectMapper()
        );

        IntakeRecordEntity before = new IntakeRecordEntity();
        before.setId(601L);
        before.setSourceType("需求截图附件录入");
        before.setSourceChannel("需求录入");
        before.setSenderName("ops-user");
        before.setReceivedAt(LocalDateTime.of(2026, 4, 2, 10, 0));
        before.setRawContent("导出 2026 年 4 月支付失败订单");
        before.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"支付失败订单导出","proposerName":"运维同学","approvalCode":"OPS-003","submittedTime":"2026/4/2 10:00","requirementType":"数据提取/运维","requirementDigest":"导出支付失败订单","requirementName":"支付失败订单导出","requirementSummary":"需要导出 2026 年 4 月支付失败订单。","department":"运营支持部","businessLine":"资产业务","remark":"人工执行 SQL","estimatedEffort":null,"plannedDueDate":null,"developmentStartedDate":null,"actualEffort":null,"testingStartedDate":null,"actualCompletedTime":null,"acceptanceTime":null,"releasedTime":null,"projectHint":"资产业务","fields":[],"attachmentSummaries":[]}
                """);
        before.setDemandStatus("已收录");

        IntakeSqlDraft draft = new IntakeSqlDraft(
                "MySQL",
                "SELECT * FROM pay_order WHERE status = :status;",
                "导出支付失败订单",
                List.of(":status=FAIL"),
                List.of("推断订单表为 pay_order"),
                List.of("请确认真实订单表名"),
                List.of("人工执行前确认生产库和导出范围"),
                "2026-04-02T10:01:00",
                "Codex CLI"
        );
        IntakeRecordEntity after = new IntakeRecordEntity();
        after.setId(601L);
        after.setSourceType(before.getSourceType());
        after.setSourceChannel(before.getSourceChannel());
        after.setSenderName(before.getSenderName());
        after.setReceivedAt(before.getReceivedAt());
        after.setRawContent(before.getRawContent());
        after.setStructuredDataJson("""
                {"category":"需求审批","approvalTitle":"支付失败订单导出","proposerName":"运维同学","approvalCode":"OPS-003","submittedTime":"2026/4/2 10:00","requirementType":"数据提取/运维","requirementDigest":"导出支付失败订单","requirementName":"支付失败订单导出","requirementSummary":"需要导出 2026 年 4 月支付失败订单。","department":"运营支持部","businessLine":"资产业务","remark":"人工执行 SQL","estimatedEffort":null,"plannedDueDate":null,"developmentStartedDate":null,"actualEffort":null,"testingStartedDate":null,"actualCompletedTime":null,"acceptanceTime":null,"releasedTime":null,"projectHint":"资产业务","fields":[],"attachmentSummaries":[],"sqlDraft":{"dialect":"MySQL","sql":"SELECT * FROM pay_order WHERE status = :status;","explanation":"导出支付失败订单","parameters":[":status=FAIL"],"assumptions":["推断订单表为 pay_order"],"questions":["请确认真实订单表名"],"riskWarnings":["人工执行前确认生产库和导出范围"],"generatedAt":"2026-04-02T10:01:00","generator":"Codex CLI"}}
                """);
        after.setDemandStatus("已收录");

        when(intakeMapper.findById(601L)).thenReturn(before, after);
        when(attachmentService.listIntakeFileContexts(601L)).thenReturn(List.of());
        when(attachmentService.listIntakeAttachments(601L)).thenReturn(List.of());
        when(intakeHistoryMapper.findRecentByIntakeId(601L, 20)).thenReturn(List.of());
        when(sqlDraftGenerator.generate(eq(before), any(), eq(List.of())))
                .thenReturn(CodexCliSqlDraftGenerator.SqlDraftGenerationResult.succeeded(draft));

        var detail = service.generateSqlDraft(601L, "admin");

        ArgumentCaptor<String> structuredJsonCaptor = ArgumentCaptor.forClass(String.class);
        verify(intakeMapper).updateStructuredData(eq(601L), structuredJsonCaptor.capture());
        assertTrue(structuredJsonCaptor.getValue().contains("\"sqlDraft\""));
        assertTrue(structuredJsonCaptor.getValue().contains("SELECT * FROM pay_order"));
        ArgumentCaptor<IntakeHistoryEntity> historyCaptor = ArgumentCaptor.forClass(IntakeHistoryEntity.class);
        verify(intakeHistoryMapper).insert(historyCaptor.capture());
        assertEquals("生成 SQL 草稿", historyCaptor.getValue().getActionSummary());
        assertEquals("SELECT * FROM pay_order WHERE status = :status;", detail.structuredData().sqlDraft().sql());
    }

    // ---------- REQ-c90e9b73：审批单同步对账后回填提出人、所在部门 ----------

    /** 收录时写下的样子：两列、JSON（含 fields 两项）、原文两行都是待核实。 */
    private static final String IDENTITY_JSON = """
            {"approvalCode":"202612170001","proposerName":"待核实","department":"待核实",
             "requirementName":"中恒项目融资租赁合同编号修正",
             "fields":[{"label":"审批编号","value":"202612170001"},
                       {"label":"提出人","value":"待核实"},
                       {"label":"所在部门","value":"待核实"}]}""";
    private static final String IDENTITY_RAW = "审批编号：202612170001\n提出人：待核实\n所在部门：待核实\n需求描述：改编号\n";

    @Test
    void backfillApprovalIdentity_replacesThePlaceholdersEverywhereAndRecordsHistory() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper historyMapper = mock(IntakeHistoryMapper.class);
        IntakeService service = identityService(intakeMapper, historyMapper);
        when(intakeMapper.findById(323L)).thenReturn(importedIntake("企微审批导入", "待核实", "待核实", IDENTITY_JSON, IDENTITY_RAW));

        assertTrue(service.backfillApprovalIdentity(323L, " 张三 ", "研发部"));

        verify(intakeMapper).updateApprovalIdentity(323L, "张三", "研发部");
        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(intakeMapper).updateStructuredData(eq(323L), json.capture());
        var payload = new ObjectMapper().readTree(json.getValue());
        assertEquals("张三", payload.path("proposerName").asString(), json.getValue());
        assertEquals("研发部", payload.path("department").asString(), json.getValue());
        assertEquals("张三", payload.path("fields").get(1).path("value").asString());
        assertEquals("研发部", payload.path("fields").get(2).path("value").asString());
        assertEquals("202612170001", payload.path("fields").get(0).path("value").asString(), "别的项不动");
        assertEquals("中恒项目融资租赁合同编号修正", payload.path("requirementName").asString(), "别的字段不动");
        verify(intakeMapper).updateFieldValueByLabel(323L, "提出人", "张三");
        verify(intakeMapper).updateFieldValueByLabel(323L, "所在部门", "研发部");
        ArgumentCaptor<String> raw = ArgumentCaptor.forClass(String.class);
        verify(intakeMapper).updateRawContent(eq(323L), raw.capture());
        assertEquals("审批编号：202612170001\n提出人：张三\n所在部门：研发部\n需求描述：改编号\n", raw.getValue());
        ArgumentCaptor<IntakeHistoryEntity> history = ArgumentCaptor.forClass(IntakeHistoryEntity.class);
        verify(historyMapper).insert(history.capture());
        assertEquals("UPDATE", history.getValue().getActionType());
        assertEquals("回填提出人与部门", history.getValue().getActionSummary());
        assertEquals("提出人：待核实 -> 张三\n所在部门：待核实 -> 研发部", history.getValue().getDetailText());
        assertEquals("wecom-sync", history.getValue().getOperatorUserName());
        verify(intakeMapper, never()).updateFormalFields(any());
    }

    @Test
    void backfillApprovalIdentity_keepsAProposerThatIsNotAPlaceholder() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper historyMapper = mock(IntakeHistoryMapper.class);
        IntakeService service = identityService(intakeMapper, historyMapper);
        when(intakeMapper.findById(323L)).thenReturn(importedIntake("企微审批导入", "李四", "待核实",
                IDENTITY_JSON.replace("\"proposerName\":\"待核实\"", "\"proposerName\":\"李四\"")
                        .replace("{\"label\":\"提出人\",\"value\":\"待核实\"}", "{\"label\":\"提出人\",\"value\":\"李四\"}"),
                IDENTITY_RAW.replace("提出人：待核实", "提出人：李四")));

        assertTrue(service.backfillApprovalIdentity(323L, "张三", "研发部"), "部门还能回填");

        verify(intakeMapper).updateApprovalIdentity(323L, "李四", "研发部");
        ArgumentCaptor<String> json = ArgumentCaptor.forClass(String.class);
        verify(intakeMapper).updateStructuredData(eq(323L), json.capture());
        var payload = new ObjectMapper().readTree(json.getValue());
        assertEquals("李四", payload.path("proposerName").asString(), "提出人已是具体值，和审批单不同也不改");
        assertEquals("李四", payload.path("fields").get(1).path("value").asString());
        assertEquals("研发部", payload.path("department").asString());
        assertEquals("研发部", payload.path("fields").get(2).path("value").asString());
        verify(intakeMapper, never()).updateFieldValueByLabel(eq(323L), eq("提出人"), any());
        verify(intakeMapper).updateFieldValueByLabel(323L, "所在部门", "研发部");
        ArgumentCaptor<String> raw = ArgumentCaptor.forClass(String.class);
        verify(intakeMapper).updateRawContent(eq(323L), raw.capture());
        assertEquals("审批编号：202612170001\n提出人：李四\n所在部门：研发部\n需求描述：改编号\n", raw.getValue());
        ArgumentCaptor<IntakeHistoryEntity> history = ArgumentCaptor.forClass(IntakeHistoryEntity.class);
        verify(historyMapper).insert(history.capture());
        assertEquals("所在部门：待核实 -> 研发部", history.getValue().getDetailText());
    }

    @Test
    void backfillApprovalIdentity_doesNothingWhenNoPlaceholderCanBeReplaced() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeHistoryMapper historyMapper = mock(IntakeHistoryMapper.class);
        IntakeService service = identityService(intakeMapper, historyMapper);
        String resolved = IDENTITY_JSON.replace("\"proposerName\":\"待核实\"", "\"proposerName\":\"张三\"")
                .replace("\"department\":\"待核实\"", "\"department\":\"研发部\"")
                .replace("{\"label\":\"提出人\",\"value\":\"待核实\"}", "{\"label\":\"提出人\",\"value\":\"张三\"}")
                .replace("{\"label\":\"所在部门\",\"value\":\"待核实\"}", "{\"label\":\"所在部门\",\"value\":\"研发部\"}");

        IntakeRecordEntity noSourceKey = importedIntake("企微审批导入", "待核实", "待核实", IDENTITY_JSON, IDENTITY_RAW);
        noSourceKey.setExternalMessageId(null);
        when(intakeMapper.findById(323L)).thenReturn(
                importedIntake("企微审批导入", "张三", "研发部", resolved, IDENTITY_RAW),
                importedIntake("企微审批导入", "待核实", "待核实", IDENTITY_JSON, IDENTITY_RAW),
                importedIntake("需求截图附件录入", "待核实", "待核实", IDENTITY_JSON, IDENTITY_RAW),
                noSourceKey);
        when(intakeMapper.findById(999L)).thenReturn(null);

        assertFalse(service.backfillApprovalIdentity(323L, "李四", "财务部"), "两格都已是具体值：审批单后来变了也不跟着改");
        assertFalse(service.backfillApprovalIdentity(323L, "待核实", " "), "新值还是待核实的不换");
        assertFalse(service.backfillApprovalIdentity(323L, null, null));
        assertFalse(service.backfillApprovalIdentity(323L, "张三", "研发部"), "不是企微审批收录的不处理");
        assertFalse(service.backfillApprovalIdentity(323L, "张三", "研发部"), "没有来源键的不算企微审批收录");
        assertFalse(service.backfillApprovalIdentity(999L, "张三", "研发部"), "需求不存在");

        verify(intakeMapper, never()).updateApprovalIdentity(any(), any(), any());
        verify(intakeMapper, never()).updateRawContent(any(), any());
        verify(intakeMapper, never()).updateStructuredData(any(), any());
        verify(intakeMapper, never()).updateFieldValueByLabel(any(), any(), any());
        verifyNoInteractions(historyMapper);
    }

    @Test
    void backfillApprovalIdentity_toleratesMissingOrUnreadableStructuredJson() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeService service = identityService(intakeMapper, mock(IntakeHistoryMapper.class));
        when(intakeMapper.findById(323L)).thenReturn(importedIntake("企微审批导入", "待核实", "待核实", null, IDENTITY_RAW));
        IntakeRecordEntity broken = importedIntake("企微审批导入", "待核实", "待核实", "{不是 JSON", IDENTITY_RAW);
        broken.setId(324L);
        when(intakeMapper.findById(324L)).thenReturn(broken);

        assertTrue(service.backfillApprovalIdentity(323L, "张三", "研发部"));
        assertTrue(service.backfillApprovalIdentity(324L, "张三", "研发部"));

        verify(intakeMapper, never()).updateStructuredData(any(), any());
        verify(intakeMapper).updateApprovalIdentity(323L, "张三", "研发部");
        verify(intakeMapper).updateApprovalIdentity(324L, "张三", "研发部");
        verify(intakeMapper).updateFieldValueByLabel(323L, "提出人", "张三");
        verify(intakeMapper).updateFieldValueByLabel(324L, "提出人", "张三");
    }

    @Test
    void backfillApprovalIdentity_leavesRawContentAloneWhenTheLineIsNotThePlaceholder() {
        IntakeMapper intakeMapper = mock(IntakeMapper.class);
        IntakeService service = identityService(intakeMapper, mock(IntakeHistoryMapper.class));
        when(intakeMapper.findById(323L)).thenReturn(importedIntake("企微审批导入", "待核实", "待核实", null,
                "审批编号：202612170001\n提出人：李四\n所在部门：研发部\n"));

        assertTrue(service.backfillApprovalIdentity(323L, "张三", "研发部"));

        verify(intakeMapper).updateApprovalIdentity(323L, "张三", "研发部");
        verify(intakeMapper, never()).updateRawContent(any(), any());
    }

    private static IntakeService identityService(IntakeMapper intakeMapper, IntakeHistoryMapper historyMapper) {
        return new IntakeService(intakeMapper, historyMapper, mock(AttachmentService.class), new IntakeStructuredDataExtractor(),
                mock(IntakeEnrichmentService.class), mock(CodexCliSqlDraftGenerator.class), new ObjectMapper());
    }

    private static IntakeRecordEntity importedIntake(String sourceType, String proposer, String department, String json,
                                                     String rawContent) {
        IntakeRecordEntity row = new IntakeRecordEntity();
        row.setId(323L);
        row.setSourceType(sourceType);
        row.setExternalMessageId("WECOM:demo:202612170001");
        row.setProposerName(proposer);
        row.setDepartment(department);
        row.setStructuredDataJson(json);
        row.setRawContent(rawContent);
        return row;
    }
}
