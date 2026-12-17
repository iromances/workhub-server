package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.IntakeHistoryMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.intake.IntakeStructuredFieldMapper;
import cn.aslight.workhub.dao.intake.IntakeTodoMapper;
import cn.aslight.workhub.dao.intake.IntakeWorkItemRelationMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.intake.IntakeStructuredData;
import cn.aslight.workhub.model.intake.WecomApproval;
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
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicReference<IntakeRecordEntity> saved = new AtomicReference<>();
    private final IntakeService intake = new IntakeService(records, mock(IntakeHistoryMapper.class),
            mock(IntakeWorkItemRelationMapper.class), mock(IntakeTodoMapper.class), fields, lines, attachments,
            new IntakeStructuredDataExtractor(), new IntakeStructuredFieldNormalizer(), enrichment,
            null, null, json, null, users, null);
    private final WecomApprovalService service = new WecomApprovalService(client,
            new WecomApprovalAccess(config), records, intake);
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
    void filtersByExistingApprovalLookupAndKeepsLegacySearchUnfiltered() {
        long start = 1710000000L;
        long end = start + 100;
        String pending = "00000002";
        when(client.list("demo", "mock-only", "dev", start, end, "", 10))
                .thenReturn(new WecomApprovalClient.ListPage(List.of(CODE, pending), null));
        when(client.detail("demo", "mock-only", pending))
                .thenReturn(info.deepCopy().put("sp_no", pending).put("sp_status", 1).put("apply_time", start + 50));
        // 既有查询同时比对企微来源键和历史手工录入的审批编号。
        when(records.existsApproval(EXTERNAL, CODE)).thenReturn(true);

        var all = service.search(new WecomApproval.Search("DEVELOPMENT", start, end, null), OPERATOR);
        assertEquals(List.of(pending, CODE), all.items().stream().map(WecomApproval.Summary::approvalCode).toList());
        assertFalse(all.items().getFirst().alreadyImported());
        assertTrue(all.items().getLast().alreadyImported());
        var imported = service.search(new WecomApproval.Search("DEVELOPMENT", start, end, null, true), OPERATOR);
        var remaining = service.search(new WecomApproval.Search("DEVELOPMENT", start, end, null, false), OPERATOR);
        assertEquals(List.of(all.items().getLast()), imported.items());
        assertEquals(List.of(all.items().getFirst()), remaining.items());
        assertTrue(service.preview(CODE, OPERATOR).summary().alreadyImported());
        verify(records, never()).insert(any());
    }

    @Test
    void keepsCursorOnEmptyFilteredPageAndRejectsChangedOrOmittedFilter() {
        long start = 1710000000L;
        long end = start + 100;
        String pending = "00000002";
        when(client.list("demo", "mock-only", "dev", start, end, "", 10))
                .thenReturn(new WecomApprovalClient.ListPage(List.of(CODE), "next"));
        when(client.list("demo", "mock-only", "dev", start, end, "next", 10))
                .thenReturn(new WecomApprovalClient.ListPage(List.of(pending), null));
        when(records.existsApproval(EXTERNAL, CODE)).thenReturn(true);
        when(client.detail("demo", "mock-only", pending)).thenReturn(info.deepCopy().put("sp_no", pending));

        var first = service.search(new WecomApproval.Search("DEVELOPMENT", start, end, null, false), OPERATOR);
        assertTrue(first.items().isEmpty());
        String cursor = first.nextCursor();
        assertNotNull(cursor);
        assertThrows(IllegalArgumentException.class, () -> service.search(
                new WecomApproval.Search("DEVELOPMENT", start, end, cursor, true), OPERATOR));
        assertThrows(IllegalArgumentException.class, () -> service.search(
                new WecomApproval.Search("DEVELOPMENT", start, end, cursor), OPERATOR));
        var next = service.search(new WecomApproval.Search("DEVELOPMENT", start, end, cursor, false), OPERATOR);
        assertEquals(List.of(pending), next.items().stream().map(WecomApproval.Summary::approvalCode).toList());
        assertNull(next.nextCursor());
        verify(client).list("demo", "mock-only", "dev", start, end, "next", 10);
    }

    @Test
    void mergesTemplatePagesAndBindsCursorToCallerAndDates() {
        long start = 1710000000;
        long end = start + 100;
        when(client.list("demo", "mock-only", "dev", start, end, "", 5))
                .thenReturn(new WecomApprovalClient.ListPage(List.of(CODE, CODE), "more"));
        when(client.list("demo", "mock-only", "ops", start, end, "", 5))
                .thenReturn(new WecomApprovalClient.ListPage(List.of(), null));
        when(client.list("demo", "mock-only", "dev", start, end, "more", 10))
                .thenReturn(new WecomApprovalClient.ListPage(List.of(), "more"));
        var page = service.search(new WecomApproval.Search(null, start, end, null), OPERATOR);
        assertEquals(1, page.items().size());
        assertNotNull(page.nextCursor());
        var next = new WecomApproval.Search(null, start, end, page.nextCursor());
        assertThrows(IllegalArgumentException.class, () -> service.search(next, "tester"));
        assertThrows(IllegalArgumentException.class, () -> service.search(
                new WecomApproval.Search(null, start + 1, end, page.nextCursor()), OPERATOR));
        assertNull(service.search(next, OPERATOR).nextCursor());
        assertThrows(IllegalArgumentException.class, () -> service.search(
                new WecomApproval.Search(null, start, start + 32L * 86400, null), OPERATOR));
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
