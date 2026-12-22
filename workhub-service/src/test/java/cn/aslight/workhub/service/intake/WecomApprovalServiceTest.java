package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.IntakeHistoryMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.intake.IntakeStructuredFieldMapper;
import cn.aslight.workhub.dao.intake.IntakeTodoMapper;
import cn.aslight.workhub.dao.intake.IntakeWorkItemRelationMapper;
import cn.aslight.workhub.dao.intake.WecomApprovalSyncMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.integration.wecom.WecomContactClient;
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
    /** 内存版企微通讯录；没配置时是空的。 */
    private final WecomContactClient contactClient = mock(WecomContactClient.class);
    private final ObjectMapper json = new ObjectMapper();
    private final AtomicReference<IntakeRecordEntity> saved = new AtomicReference<>();
    private final IntakeService intake = new IntakeService(records, mock(IntakeHistoryMapper.class),
            mock(IntakeWorkItemRelationMapper.class), mock(IntakeTodoMapper.class), fields, lines, attachments,
            new IntakeStructuredDataExtractor(), new IntakeStructuredFieldNormalizer(), enrichment,
            null, null, json, null, users, null);
    private final WecomApprovalService service = new WecomApprovalService(client,
            new WecomApprovalAccess(config, new WecomApprovalDirectory(contactClient)), records, syncMapper, intake);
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

    /** REQ-c90e9b73：没配映射时，预览和收录按企微通讯录取提出人、部门；写进需求单的几处是同一个值。 */
    @Test
    void resolvesApplicantAndDepartmentFromTheWecomDirectoryWhenNoMappingExists() {
        doReturn(null).when(config).findPlainValue(GROUP, "user.u1");
        directory("u1", "张三", 8L, "研发部");

        var preview = service.preview(CODE);
        assertEquals("张三", preview.summary().applicant());
        assertEquals("研发部", preview.department());

        assertEquals(42L, service.importApproval(selection(), OPERATOR).id());
        var row = saved.get();
        assertEquals("张三", row.getProposerName());
        assertEquals("研发部", row.getDepartment());
        assertTrue(row.getRawContent().contains("提出人：张三"));
        assertTrue(row.getRawContent().contains("所在部门：研发部"));
        verify(fields).upsertBatch(argThat(list -> list.stream().anyMatch(field ->
                "提出人".equals(field.getFieldLabel()) && "张三".equals(field.getFieldValue()))
                && list.stream().anyMatch(field ->
                "所在部门".equals(field.getFieldLabel()) && "研发部".equals(field.getFieldValue()))));
        verify(contactClient, times(1)).members("demo", "mock-only");
        verify(contactClient, times(1)).departments("demo", "mock-only");
    }

    /** REQ-c90e9b73：通讯录读不到时预览、收录照常，提出人、部门是待核实，与接上之前一样。 */
    @Test
    void aDirectoryFailureKeepsPreviewAndImportWorking() {
        doReturn(null).when(config).findPlainValue(GROUP, "user.u1");
        doThrow(new IllegalArgumentException("企微应用缺少通讯录查看权限，请联系管理员在企微后台开通"))
                .when(contactClient).members("demo", "mock-only");

        var preview = service.preview(CODE);
        assertEquals("待核实", preview.summary().applicant());
        assertEquals("待核实", preview.department());
        assertEquals(42L, service.importApproval(selection(), OPERATOR).id());
        assertEquals("待核实", saved.get().getProposerName());
        assertEquals("待核实", saved.get().getDepartment());
    }

    private void directory(String userid, String name, long partyId, String department) {
        doReturn(List.of(new WecomContactClient.Member(userid, name, null, 1, null, List.of())))
                .when(contactClient).members("demo", "mock-only");
        doReturn(List.of(new WecomContactClient.Department(partyId, department, 1L, 1)))
                .when(contactClient).departments("demo", "mock-only");
    }

    private WecomApproval.Import selection() {
        var preview = service.preview(CODE);
        return new WecomApproval.Import(CODE, preview.fingerprint(), "BL_TEST", "owner", "SDD", "agent");
    }

    @Test
    void keepsOriginalIdentityAndFilesSeparateFromAssignment() {
        var preview = service.preview(CODE);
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
    void blocksDisabledApprovalBeforeAnyExternalCall() {
        when(config.findPlainValue(GROUP, "enabled")).thenReturn(null);
        assertThrows(IllegalArgumentException.class, () -> service.preview(CODE));
        verifyNoInteractions(client);
    }

    @Test
    void mcpLookupReadsOnlyTheSyncTableForAnyStatusWithinEnabledTemplates() {
        var row = new WecomApprovalRecordEntity();
        row.setApprovalCode(CODE);
        row.setTemplateType("OPERATIONS");
        row.setTemplateName("运维申请");
        row.setApplyTime(1710000099L);
        row.setApplicantName("同步提出人");
        when(syncMapper.findApproval("demo", CODE)).thenReturn(row);

        // 审批状态不影响可读：审批中、已通过、已驳回、已撤销的单都给出记录
        row.setContentStatus(WecomApproval.ContentStatus.PENDING.code);
        for (int status : new int[]{1, 2, 3, 4}) {
            row.setStatus(status);
            assertEquals(new WecomApproval.Synced(new WecomApproval.Summary(CODE, "OPERATIONS", "运维申请",
                    1710000099L, status, "同步提出人", false), null, WecomApproval.ContentStatus.PENDING), service.lookup(CODE),
                    "还没补读的行：content 为 null，不猜内容");
        }
        // 正文与附件来自同步任务落库的结果；素材标识留在同步表里，不随 lookup 对外
        var stored = new WecomApprovalContent.Stored("运维部", List.of(new IntakeStructuredField("需求描述", "重启服务")),
                List.of("同意"), List.of(), List.of(
                new WecomApprovalContent.StoredAttachment("MEDIA-1", "日志.txt", 77L, 12L, "abc", WecomApprovalContent.SYNCED,
                        null, 1, null),
                new WecomApprovalContent.StoredAttachment("MEDIA-2", "截图.png", null, null, null, WecomApprovalContent.FAILED,
                        "企微附件不存在或已失效", 2, 1710000000L)));
        row.setContentJson(WecomApprovalContent.toJson(stored));
        row.setContentStatus(WecomApproval.ContentStatus.PARTIAL.code);
        var content = new WecomApproval.Content("运维部", List.of(new IntakeStructuredField("需求描述", "重启服务")),
                List.of("同意"), List.of(), List.of(
                        new WecomApproval.Attachment("日志.txt", 77L, 12L, "abc", "SYNCED", null),
                        new WecomApproval.Attachment("截图.png", null, null, null, "FAILED", "企微附件不存在或已失效")));
        assertEquals(new WecomApproval.Synced(new WecomApproval.Summary(CODE, "OPERATIONS", "运维申请",
                1710000099L, 4, "同步提出人", false), content, WecomApproval.ContentStatus.PARTIAL), service.lookup(CODE));
        assertFalse(json.writeValueAsString(service.lookup(CODE)).contains("MEDIA-1"), "素材标识不对外");
        // v1.2 只存了附件文件名的行：按待下载处理
        row.setContentJson(
                "{\"department\":\"运维部\",\"fields\":[],\"opinions\":[],\"comments\":[],\"attachments\":[\"日志.txt\"]}");
        row.setContentStatus(WecomApproval.ContentStatus.PENDING.code);
        assertEquals(List.of(new WecomApproval.Attachment("日志.txt", null, null, null, "PENDING", "附件尚未同步")),
                service.lookup(CODE).content().attachments());
        // 只读同步表：不调企微、不下载附件
        verifyNoInteractions(client);

        // 同步表里的正文读不出来（被改过）：报错，不猜内容
        row.setContentJson("{not json");
        assertThrows(IllegalStateException.class, () -> service.lookup(CODE));
        row.setContentJson(null);

        // 模板已停用：不提供
        when(config.findPlainValue(GROUP, "operationsTemplateId")).thenReturn(null);
        assertEquals("该审批单的审批模板未启用",
                assertThrows(IllegalArgumentException.class, () -> service.lookup(CODE)).getMessage());

        // 同步表没有这张单：就是没有，不实时读企微
        when(config.findPlainValue(GROUP, "operationsTemplateId")).thenReturn("ops");
        when(syncMapper.findApproval("demo", CODE)).thenReturn(null);
        assertEquals("企微审批同步记录中没有该审批编号",
                assertThrows(IllegalArgumentException.class, () -> service.lookup(CODE)).getMessage());
        verifyNoInteractions(client);
    }

    @Test
    void mcpLookupRejectsDisabledApprovalAndNonWecomCodesBeforeAnyLookup() {
        assertFalse(WecomApprovalService.isApprovalCode("SP-1"));
        assertFalse(WecomApprovalService.isApprovalCode(null));
        assertTrue(WecomApprovalService.isApprovalCode(CODE));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> service.lookup("SP-1"))
                .getMessage().contains("有效的审批编号"));
        when(config.findPlainValue(GROUP, "enabled")).thenReturn(null);
        assertTrue(assertThrows(IllegalArgumentException.class, () -> service.lookup(CODE))
                .getMessage().contains("尚未启用"));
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
        assertThrows(IllegalArgumentException.class, () -> service.preview(CODE));
        info.put("sp_status", 2).put("template_id", "outside");
        assertThrows(IllegalArgumentException.class, () -> service.preview(CODE));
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
    void oversizeAttachmentIsReportedWithTheSizeLimitAndPreventsWrites() {
        var selection = selection();
        doThrow(new WecomApprovalClient.TooLarge()).when(client).download("demo", "mock-only", "a", LIMIT);
        var error = assertThrows(IllegalArgumentException.class, () -> service.importApproval(selection, OPERATOR));
        assertEquals("附件为空或超过大小限制，单个 20 MB，合计 50 MB", error.getMessage());
        verify(records, never()).insert(any());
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
