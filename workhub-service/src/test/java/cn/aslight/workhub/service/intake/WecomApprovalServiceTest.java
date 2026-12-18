package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.IntakeHistoryMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.intake.IntakeStructuredFieldMapper;
import cn.aslight.workhub.dao.intake.IntakeTodoMapper;
import cn.aslight.workhub.dao.intake.IntakeWorkItemRelationMapper;
import cn.aslight.workhub.dao.intake.WecomApprovalSyncMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.intake.IntakeStructuredData;
import cn.aslight.workhub.model.intake.IntakeStructuredField;
import cn.aslight.workhub.model.intake.WecomApproval;
import cn.aslight.workhub.model.intake.WecomApprovalRecordEntity;
import cn.aslight.workhub.model.intake.WecomCallbackRequest;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.model.system.UserOptionResponse;
import cn.aslight.workhub.service.attachment.AttachmentService;
import cn.aslight.workhub.service.attachment.AttachmentTextExtractionService;
import cn.aslight.workhub.service.system.SysConfigService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.PlatformTransactionManager;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WecomApprovalServiceTest {
    private static final String CODE = "0001234567890123";
    private static final String GROUP = "wecom.approval";
    private static final String EXTERNAL = "WECOM:demo:" + CODE;
    private static final String OPERATOR = "intake-user";
    private static final int LIMIT = 20 * 1024 * 1024;
    private final SysConfigService config = mock(SysConfigService.class);
    private final IntakeMapper records = mock(IntakeMapper.class);
    private final IntakeStructuredFieldMapper fields = mock(IntakeStructuredFieldMapper.class);
    private final BusinessLineMapper lines = mock(BusinessLineMapper.class);
    private final UserMapper users = mock(UserMapper.class);
    private final AttachmentService attachments = mock(AttachmentService.class);
    private final IntakeEnrichmentService enrichment = mock(IntakeEnrichmentService.class);
    private final WecomApprovalClient client = mock(WecomApprovalClient.class);
    private final WecomApprovalSyncMapper syncMapper = mock(WecomApprovalSyncMapper.class);
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicReference<IntakeRecordEntity> saved = new AtomicReference<>();
    private final IntakeService intake = new IntakeService(records, mock(IntakeHistoryMapper.class),
            mock(IntakeWorkItemRelationMapper.class), mock(IntakeTodoMapper.class), fields, lines, attachments,
            new IntakeStructuredDataExtractor(), new IntakeStructuredFieldNormalizer(), enrichment,
            null, null, json, null, users, null);
    private final WecomApprovalService service = new WecomApprovalService(client,
            new WecomApprovalAccess(config), records, syncMapper, intake);
    private final ObjectNode info = (ObjectNode) json.readTree("""
            {"sp_no":"0001234567890123","sp_status":2,"sp_name":"示例审批","template_id":"dev",
             "apply_time":1710000023,"applyer":{"userid":"u1","partyid":8},
             "apply_data":{"contents":[
               {"control":"Textarea","title":[{"text":"需求描述"}],"value":{"text":"原始需求"}},
               {"control":"File","title":[{"text":"文件"}],"value":{"files":[{"file_id":"a"},{"file_id":"b"}]}}
             ]},"comments":[{"commentcontent":"流程事项","media_id":["a"]}]}
            """);

    @BeforeEach
    void setup() {
        when(config.findPlainValue(GROUP, "enabled")).thenReturn("true");
        when(config.findPlainValue(GROUP, "allowedUsers")).thenReturn("tester, intake-user");
        when(config.findPlainValue(GROUP, "developmentTemplateId")).thenReturn("dev");
        when(config.findPlainValue(GROUP, "operationsTemplateId")).thenReturn("ops");
        when(config.findPlainValue(GROUP, "user.u1")).thenReturn("示例提出人");
        when(config.requirePlainValue(GROUP, "corpId")).thenReturn("demo");
        when(config.requireSecretValue(GROUP, "secret")).thenReturn("mock-only");
        when(client.detail("demo", "mock-only", CODE)).thenReturn(info);
        when(client.download("demo", "mock-only", "a", LIMIT)).thenReturn(
                new WecomApprovalClient.Download("../../文档.xlsx", "application/octet-stream", new byte[]{1, 2}));
        when(client.download("demo", "mock-only", "b", LIMIT)).thenReturn(
                new WecomApprovalClient.Download(null, "image/png", new byte[]{3}));
        BusinessLineEntity line = new BusinessLineEntity();
        line.setEnabled(true);
        line.setBusinessLineCode("BL_TEST");
        line.setBusinessLineName("示例业务线");
        when(lines.findByCode("BL_TEST")).thenReturn(line);
        when(users.findActiveUsers()).thenReturn(List.of(new UserOptionResponse("owner", "测试负责人", null)));
        when(records.insert(any())).thenAnswer(call -> {
            IntakeRecordEntity row = call.getArgument(0);
            row.setId(42L);
            saved.set(row);
            return 1;
        });
        when(records.findById(42L)).thenAnswer(call -> saved.get());
    }

    private WecomApproval.Import selection() {
        var preview = service.preview(CODE, OPERATOR);
        return new WecomApproval.Import(CODE, preview.fingerprint(), "BL_TEST", "owner", "SDD", "agent");
    }

    @Test
    void keepsOriginalIdentityAndFilesSeparateFromAssignment() {
        var preview = service.preview(CODE, OPERATOR);
        assertEquals(List.of("附件1", "附件2"), preview.attachments());
        assertFalse(json.writeValueAsString(preview).contains("file_id"));
        verify(client, never()).download(any(), any(), any(), anyInt());
        assertEquals(42L, service.importApproval(selection(), OPERATOR).id());
        var row = saved.get();
        assertEquals(EXTERNAL, row.getExternalMessageId());
        assertEquals(CODE, row.getApprovalCode());
        assertEquals("已通过", row.getApprovalStatus());
        assertEquals(23, row.getSubmittedAt().getSecond());
        assertEquals("研发需求", row.getRequirementType());
        assertEquals("示例提出人", row.getProposerName());
        assertEquals(OPERATOR, row.getSenderName());
        assertEquals("BL_TEST", row.getBusinessLineCode());
        assertEquals("owner", row.getDevelopmentOwnerUserName());
        assertEquals("agent", row.getAiAgentId());
        assertTrue(row.getRawContent().contains("流程备注：流程事项"));
        assertEquals("原始需求", row.getRequirementSummary());
        verify(fields).upsertBatch(argThat(list -> list.size() >= 8));
        verify(attachments).saveIntakeAttachment(42L, "文档.xlsx", "application/octet-stream", new byte[]{1, 2});
        verify(attachments).saveIntakeAttachment(42L, "附件2", "image/png", new byte[]{3});
        verify(enrichment).scheduleUploadedEnrichment(42L, "企业微信审批", row.getRawContent());
    }

    @Test
    void routesOperationsWithoutRequiringScreenshots() {
        info.put("template_id", "ops").put("sp_status", 1);
        service.importApproval(selection(), OPERATOR);
        assertEquals("数据提取/运维", saved.get().getRequirementType());
        assertEquals("审批中", saved.get().getApprovalStatus());
    }

    @Test
    void blocksUnauthorizedUsersBeforeAnyExternalCall() {
        assertThrows(AccessDeniedException.class, () -> service.preview(CODE, "intake"));
        when(config.findPlainValue(GROUP, "enabled")).thenReturn(null);
        assertThrows(IllegalArgumentException.class, () -> service.preview(CODE, OPERATOR));
        verifyNoInteractions(client);
    }

    @Test
    void mcpReadReturnsTheOriginalFormForInternalAndPermittedCallers() {
        var internal = service.read(CODE, null);

        assertEquals(CODE, internal.summary().approvalCode());
        assertEquals("DEVELOPMENT", internal.summary().templateType());
        assertEquals("示例审批", internal.summary().templateName());
        assertEquals(2, internal.summary().status());
        assertEquals("示例提出人", internal.summary().applicant());
        // 文件控件也输出为一个表单字段，值是附件名；素材标识不出现
        assertEquals(List.of(new IntakeStructuredField("需求描述", "原始需求"),
                new IntakeStructuredField("文件", "附件 1、附件 2")), internal.fields());
        assertEquals(List.of("附件1", "附件2"), internal.attachments());
        assertEquals(internal, service.read(CODE, OPERATOR));
        verify(client, never()).download(any(), any(), any(), anyInt());
        assertFalse(json.writeValueAsString(internal).contains("mock-only"));
    }

    @Test
    void mcpReadSharesPreviewPermissionAndReadableRange() {
        assertThrows(AccessDeniedException.class, () -> service.read(CODE, "intake"));
        assertThrows(AccessDeniedException.class, () -> service.lookup(CODE, "intake"));
        verifyNoInteractions(client);

        info.put("sp_status", 3);
        assertEquals("审批单不存在、无权访问，或不是已启用模板的审批中、已通过单据",
                assertThrows(IllegalArgumentException.class, () -> service.read(CODE, null)).getMessage());
        when(config.findPlainValue(GROUP, "enabled")).thenReturn(null);
        assertThrows(IllegalArgumentException.class, () -> service.read(CODE, null));
        assertThrows(IllegalArgumentException.class, () -> service.lookup(CODE, null));
    }

    @Test
    void mcpLookupReadsTheSyncTableFirstAndFallsBackToOneLiveRead() {
        var row = new WecomApprovalRecordEntity();
        row.setApprovalCode(CODE);
        row.setTemplateType("OPERATIONS");
        row.setTemplateName("运维申请");
        row.setApplyTime(1710000099L);
        row.setStatus(1);
        row.setApplicantName("同步提出人");
        when(syncMapper.findApproval("demo", CODE)).thenReturn(row);
        assertEquals(new WecomApproval.Summary(CODE, "OPERATIONS", "运维申请", 1710000099L, 1, "同步提出人", false),
                service.lookup(CODE, null));
        verifyNoInteractions(client);

        when(syncMapper.findApproval("demo", CODE)).thenReturn(null);
        assertEquals(service.read(CODE, null).summary(), service.lookup(CODE, null));
        verify(client, times(2)).detail("demo", "mock-only", CODE);

        row.setStatus(4);
        when(syncMapper.findApproval("demo", CODE)).thenReturn(row);
        assertTrue(assertThrows(IllegalArgumentException.class, () -> service.lookup(CODE, null))
                .getMessage().contains("不是已启用模板"));
        verify(client, times(2)).detail("demo", "mock-only", CODE);
    }

    @Test
    void mcpLookupRejectsNonWecomCodesBeforeAnyLookup() {
        assertFalse(WecomApprovalService.isApprovalCode("SP-1"));
        assertFalse(WecomApprovalService.isApprovalCode(null));
        assertTrue(WecomApprovalService.isApprovalCode(CODE));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> service.lookup("SP-1", null))
                .getMessage().contains("有效的审批编号"));
        verifyNoInteractions(client, syncMapper);
    }

    @Test
    void validatesTemplateStatusAndChangedContentOnImport() {
        var selection = selection();
        info.put("sp_status", 1);
        assertThrows(IllegalArgumentException.class, () -> service.importApproval(selection, OPERATOR));
        info.put("sp_status", 2).put("sp_name", "变更后的标题");
        assertThrows(IllegalArgumentException.class, () -> service.importApproval(selection, OPERATOR));
        info.put("sp_status", 3);
        assertThrows(IllegalArgumentException.class, () -> service.preview(CODE, OPERATOR));
        info.put("sp_status", 2).put("template_id", "outside");
        assertThrows(IllegalArgumentException.class, () -> service.preview(CODE, OPERATOR));
        verify(client, never()).download(any(), any(), any(), anyInt());
        verify(records, never()).insert(any());
    }

    @Test
    void rejectsMissingOrInactiveAssignment() {
        for (var bad : List.of(new WecomApproval.Import(CODE, "f", "", "owner", null, null),
                new WecomApproval.Import(CODE, "f", "missing", "owner", null, null),
                new WecomApproval.Import(CODE, "f", "BL_TEST", " ", null, null),
                new WecomApproval.Import(CODE, "f", "BL_TEST", "inactive", null, null))) {
            assertThrows(IllegalArgumentException.class, () -> service.importApproval(bad, OPERATOR));
        }
        verifyNoInteractions(client);
    }

    @Test
    void fileFailurePreventsWrites() {
        var selection = selection();
        when(client.download("demo", "mock-only", "b", LIMIT)).thenReturn(
                new WecomApprovalClient.Download(null, null, new byte[0]));
        assertThrows(IllegalArgumentException.class, () -> service.importApproval(selection, OPERATOR));
        verify(records, never()).insert(any());
        verifyNoInteractions(attachments, enrichment);
    }

    @Test
    void callbackCannotReadOrReserveApprovalSourcesButStillDeduplicatesMessages() {
        var request = new WecomCallbackRequest();
        request.setExternalMessageId("wecom:demo:" + CODE);
        assertThrows(IllegalArgumentException.class, () -> intake.receiveWecomCallback(request));
        verify(records, never()).findByExternalMessageId(any());
        request.setExternalMessageId("message-id");
        var record = new IntakeRecordEntity();
        record.setId(9L);
        record.setSourceType(WecomApprovalMaterial.SOURCE);
        when(records.findByExternalMessageId("message-id")).thenReturn(record);
        assertThrows(IllegalArgumentException.class, () -> intake.receiveWecomCallback(request));
        record.setSourceType("企业微信回调");
        record.setRawContent("需求名称：历史回调");
        assertEquals(9L, intake.receiveWecomCallback(request).id());
        verify(records, never()).insert(any());
    }

    @Test
    void skipsDuplicatesBeforeDownloads() {
        when(records.existsApproval(EXTERNAL, CODE)).thenReturn(true);
        var selection = selection();
        assertThrows(IllegalArgumentException.class, () -> service.importApproval(selection, OPERATOR));
        verify(client, never()).download(any(), any(), any(), anyInt());
    }

    @Test
    void reportsConcurrentUniqueKeyCollisionAfterTransaction() {
        var selection = selection();
        when(records.existsApproval(EXTERNAL, CODE)).thenReturn(false, false, true);
        doThrow(new DuplicateKeyException("unique")).when(records).insert(any());
        var failure = assertThrows(IllegalArgumentException.class, () -> service.importApproval(selection, OPERATOR));
        assertTrue(failure.getMessage().contains("重复"));
        verifyNoInteractions(attachments, enrichment);
    }

    @Test
    void aiRetryPreservesOriginalFieldsAndManualSelections() {
        service.importApproval(selection(), OPERATOR);
        var row = saved.get();
        row.setBusinessLineCode("CHANGED");
        row.setDevelopmentOwnerUserName("another");
        var ai = mock(CodexCliStructuredExtractor.class);
        var extractor = new IntakeStructuredDataExtractor();
        var result = extractor.extract("审批编号：9999\n业务线：冲突\n需求名称：派生名称\n需求描述：冲突描述\n提出人：冲突");
        when(ai.extract(any(), any(), any(), any(), eq(true)))
                .thenReturn(new CodexCliStructuredExtractor.CodexCliExtractionResult(true, result, null));
        var files = mock(AttachmentTextExtractionService.class);
        when(files.extractSummaries(any())).thenReturn(
                new AttachmentTextExtractionService.AttachmentExtractionBatch(List.of(), List.of()));
        var worker = new IntakeEnrichmentService(records, fields, attachments, files, extractor,
                new IntakeStructuredFieldNormalizer(), ai, Runnable::run, json, null,
                mock(PlatformTransactionManager.class));
        worker.enrichUploadedIntake(42L, row.getSourceChannel(), row.getRawContent());
        var written = ArgumentCaptor.forClass(String.class);
        verify(records).updateStructuredDataAndEnrichment(eq(42L), written.capture(), any(),
                eq(IntakeEnrichmentStatus.SUCCEEDED), any(), any());
        var payload = json.readValue(written.getValue(), IntakeStructuredData.class);
        assertEquals(CODE, payload.approvalCode());
        assertEquals("示例提出人", payload.proposerName());
        assertEquals("CHANGED", payload.businessLineCode());
        assertEquals("another", payload.developmentOwnerUserName());
        assertEquals("派生名称", payload.requirementName());
        assertEquals("原始需求", payload.requirementSummary());
        verify(records, never()).updateFormalFields(any());
        verify(fields, never()).deleteByIntakeId(any());
    }
}
