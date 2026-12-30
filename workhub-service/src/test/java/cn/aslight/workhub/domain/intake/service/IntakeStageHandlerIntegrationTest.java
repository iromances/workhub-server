package cn.aslight.workhub.domain.intake.service;

import cn.aslight.workhub.dao.intake.IntakeFlowMapper;
import cn.aslight.workhub.dao.intake.IntakeHistoryMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.intake.IntakeStructuredFieldMapper;
import cn.aslight.workhub.dao.intake.IntakeTodoMapper;
import cn.aslight.workhub.dao.intake.IntakeWorkItemRelationMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.intake.IntakeHistoryEntity;
import cn.aslight.workhub.model.intake.IntakePauseRequest;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.intake.IntakeRequestSource;
import cn.aslight.workhub.model.intake.IntakeStageActionRequest;
import cn.aslight.workhub.model.intake.IntakeStageHandlerEntity;
import cn.aslight.workhub.model.intake.IntakeStageRollbackRequest;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.model.system.UserOptionResponse;
import cn.aslight.workhub.service.attachment.AttachmentService;
import cn.aslight.workhub.service.intake.CodexCliSqlDraftGenerator;
import cn.aslight.workhub.service.intake.IntakeEnrichmentService;
import cn.aslight.workhub.service.intake.IntakeService;
import cn.aslight.workhub.service.intake.IntakeStageHandlerService;
import cn.aslight.workhub.service.intake.IntakeStructuredDataExtractor;
import cn.aslight.workhub.service.intake.IntakeStructuredFieldNormalizer;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.notification.NotificationService;
import cn.aslight.workhub.service.system.SysConfigService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * REQ-d4ba7da5：阶段处理人接进需求服务后的行为——推进、回退、暂停、恢复先校验操作人，
 * 代操作写进历史，列表与详情带 stageActions，开关关掉后与放开前一致。
 */
class IntakeStageHandlerIntegrationTest {
    private final IntakeMapper intakeMapper = mock(IntakeMapper.class);
    private final IntakeHistoryMapper historyMapper = mock(IntakeHistoryMapper.class);
    private final IntakeStructuredFieldMapper fieldsMapper = mock(IntakeStructuredFieldMapper.class);
    private final AttachmentService attachmentService = mock(AttachmentService.class);
    private final IntakeEnrichmentService enrichment = mock(IntakeEnrichmentService.class);
    private final UserMapper userMapper = mock(UserMapper.class);
    private final IntakeFlowMapper flowMapper = mock(IntakeFlowMapper.class);
    private final PermissionContextService permissions = mock(PermissionContextService.class);
    private final NotificationService notifications = mock(NotificationService.class);
    private final SysConfigService config = mock(SysConfigService.class);

    @BeforeEach
    void setUp() {
        when(userMapper.findActiveUsers()).thenReturn(List.of(new UserOptionResponse("shihao", "石浩", null)));
        grant("shihao", 1L, "intake:stage:operate");
        grant("wangwenlong", 2L, "intake:stage:operate");
        grant("admin", 3L, "intake:stage:operate", "intake:stage:override");
        // 与迁移里的默认值一致：研发需求除测试通过、验收通过外都归研发负责人。
        when(flowMapper.findStageHandlers(any())).thenAnswer(call -> IntakeStageHandlerService.actionsOf("研发需求").stream()
                .map(action -> handler(action, "PASS_TESTING".equals(action) ? "TEST_OWNER"
                        : "CONFIRM_ACCEPTANCE".equals(action) ? "APPLICANT" : "DEV_OWNER")).toList());
        when(historyMapper.findRecentByIntakeId(anyLong(), eq(20))).thenReturn(List.of());
        when(attachmentService.listIntakeAttachments(anyLong())).thenReturn(List.of());
    }

    @Test
    void nonHandlerIsRejectedBeforeAnythingIsWritten() {
        IntakeService service = service(true);
        stubRecord(301L, "已收录");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.advanceStage(301L, action("START_CLARIFICATION"), "wangwenlong"));

        assertEquals("当前由研发负责人（石浩）处理，你不能操作", error.getMessage());
        verify(intakeMapper, never()).updateManagementFields(anyLong(), any(), any(), any());
        verify(historyMapper, never()).insert(any(IntakeHistoryEntity.class));
        verifyNoInteractions(notifications);
    }

    @Test
    void handlerAdvancesAndOverrideIsWrittenIntoHistory() {
        IntakeService service = service(true);
        stubRecord(302L, "已收录");

        service.advanceStage(302L, action("START_CLARIFICATION"), "shihao");
        service.advanceStage(302L, action("START_CLARIFICATION"), "admin");

        ArgumentCaptor<IntakeHistoryEntity> history = ArgumentCaptor.forClass(IntakeHistoryEntity.class);
        verify(historyMapper, times(2)).insert(history.capture());
        assertEquals("开始澄清", history.getAllValues().get(0).getActionSummary(), "处理人本人的操作不带标记");
        assertEquals("开始澄清（代操作）", history.getAllValues().get(1).getActionSummary(), "代操作写进历史");
        verify(intakeMapper, times(2)).updateManagementFields(eq(302L), any(), eq("shihao"), eq("待澄清"));
        // 待澄清的下一步还是研发负责人：shihao 自己操作时不发；admin 代操作后给 shihao 发一条。
        verify(notifications).createSystemNotification(eq("shihao"), eq("INTAKE_STAGE"), any(), any(), any(), isNull(),
                eq("INTAKE_STAGE:302:待澄清:shihao"), eq("/demands/list?intakeId=302"));
        verifyNoMoreInteractions(notifications);
    }

    @Test
    void rollbackPauseAndResumeAreGuardedTheSameWay() {
        IntakeService service = service(true);
        stubRecord(303L, "待澄清");
        IntakeStageRollbackRequest rollback = new IntakeStageRollbackRequest();
        rollback.setReason("需求有变");
        IllegalArgumentException rollbackError = assertThrows(IllegalArgumentException.class,
                () -> service.rollbackStage(303L, rollback, "wangwenlong"));
        assertEquals("当前由研发负责人（石浩）处理，你不能操作", rollbackError.getMessage());

        IntakePauseRequest pause = new IntakePauseRequest();
        pause.setReason("等待外部确认");
        pause.setPauseDate(LocalDate.of(2026, 12, 24));
        assertThrows(IllegalArgumentException.class, () -> service.pauseDemand(303L, pause, "wangwenlong"));

        IntakeRecordEntity paused = record(303L, "已暂停");
        paused.setPausePreviousDemandStatus("待澄清");
        when(intakeMapper.findById(303L)).thenReturn(paused);
        assertThrows(IllegalArgumentException.class, () -> service.resumeDemand(303L, "wangwenlong"));

        verify(intakeMapper, never()).updateManagementFields(anyLong(), any(), any(), any());
        verify(intakeMapper, never()).pauseDemand(anyLong(), any(), any(), any());
        verify(intakeMapper, never()).restorePausedDemand(anyLong(), any());
        verify(historyMapper, never()).insert(any(IntakeHistoryEntity.class));
    }

    @Test
    void overrideUserMayRollbackAndHistorySaysSo() {
        IntakeService service = service(true);
        stubRecord(304L, "待澄清");
        IntakeStageRollbackRequest rollback = new IntakeStageRollbackRequest();
        rollback.setReason("需求有变");

        service.rollbackStage(304L, rollback, "admin");

        ArgumentCaptor<IntakeHistoryEntity> history = ArgumentCaptor.forClass(IntakeHistoryEntity.class);
        verify(historyMapper).insert(history.capture());
        assertEquals("阶段回退（代操作）", history.getValue().getActionSummary());
        // 回到已收录后下一步归研发负责人，操作人不是他，所以给石浩发一条阶段变化站内信。
        verify(notifications).createSystemNotification(eq("shihao"), eq("INTAKE_STAGE"), any(), any(), any(), isNull(),
                eq("INTAKE_STAGE:304:已收录:shihao"), eq("/demands/list?intakeId=304"));
    }

    @Test
    void listAndDetailCarryStageActionsForTheOperator() {
        IntakeService service = service(true);
        IntakeRecordEntity row = record(305L, "待验收");
        when(intakeMapper.count(any())).thenReturn(1L);
        when(intakeMapper.findPage(any())).thenReturn(List.of(row));
        when(intakeMapper.findById(305L)).thenReturn(row);

        var forDevOwner = service.page(null, null, null, null, null, null, null, null, null, null, 1, 10, "shihao", null)
                .items().getFirst();
        assertEquals("CONFIRM_ACCEPTANCE", forDevOwner.stageActions().nextAction());
        // 待验收：验收通过归需求提出人，老需求没有提出人账号，退回研发负责人；回退、暂停、关闭也归研发负责人。
        assertEquals(List.of("CONFIRM_ACCEPTANCE", "ROLLBACK_STAGE", "PAUSE", "CLOSE_REQUIREMENT"),
                forDevOwner.stageActions().allowedActions());
        assertEquals(List.of("石浩"), forDevOwner.stageActions().handlerDisplayNames());
        assertEquals("研发负责人", forDevOwner.stageActions().actionHandlers().get("ROLLBACK_STAGE").roleName());
        assertNull(forDevOwner.testOwnerUserName());
        assertNull(forDevOwner.applicantUserName());

        IntakeRecordEntity fromRequest = record(306L, "待验收");
        fromRequest.setApplicantUserName("cairui");
        when(intakeMapper.findPage(any())).thenReturn(List.of(fromRequest));
        when(intakeMapper.findById(306L)).thenReturn(fromRequest);
        var detail = service.detail(306L, "shihao", false);
        assertEquals(List.of("ROLLBACK_STAGE", "PAUSE", "CLOSE_REQUIREMENT"), detail.stageActions().allowedActions(),
                "需求单收录的需求：验收通过归提出人，研发负责人不能点");
        assertEquals(List.of("cairui"), detail.stageActions().handlerUserNames());
        assertEquals("需求提出人", detail.stageActions().actionHandlers().get("CONFIRM_ACCEPTANCE").roleName());
        assertEquals("研发负责人", detail.stageActions().actionHandlers().get("PAUSE").roleName(),
                "暂停的处理人与下一步不同，按动作给出");
        assertEquals(true, service.detail(306L, "admin", false).stageActions().override());

        var forOther = service.detail(306L, "wangwenlong", false);
        assertEquals(List.of(), forOther.stageActions().allowedActions(), "不是处理人：都不可做");

        assertNull(service.page(null, null, null, null, null, null, null, null, null, null, 1, 10)
                .items().getFirst().stageActions(), "不带当前登录人的旧入口保持原样");
        assertNull(service.detail(306L).stageActions());
    }

    @Test
    void switchOffRestoresTheBehaviorBeforeThisRequirement() {
        when(config.findPlainValue("intake.stageHandler", "enforce")).thenReturn("false");
        IntakeService service = service(true);
        stubRecord(307L, "已收录");

        service.advanceStage(307L, action("START_CLARIFICATION"), "wangwenlong");

        verify(intakeMapper).updateManagementFields(eq(307L), any(), eq("shihao"), eq("待澄清"));
        when(intakeMapper.count(any())).thenReturn(1L);
        when(intakeMapper.findPage(any())).thenReturn(List.of(record(307L, "已收录")));
        assertEquals(List.of("START_CLARIFICATION", "PAUSE", "CLOSE_REQUIREMENT"),
                service.page(null, null, null, null, null, null, null, null, null, null, 1, 10, "wangwenlong", null)
                        .items().getFirst().stageActions().allowedActions(),
                "开关关掉后：有阶段操作权限就能做，与放开前一致");
        verifyNoInteractions(notifications);
    }

    @Test
    void withoutTheHandlerServiceNothingIsChecked() {
        IntakeService service = service(false);
        stubRecord(308L, "已收录");

        service.advanceStage(308L, action("START_CLARIFICATION"), "anyone");

        verify(intakeMapper).updateManagementFields(eq(308L), any(), eq("shihao"), eq("待澄清"));
        verifyNoInteractions(permissions, notifications);
    }

    @Test
    void createFromRequestMirrorsTheWecomImport() {
        userMapperStubs();
        var line = new cn.aslight.workhub.model.project.BusinessLineEntity();
        line.setBusinessLineCode("BL000011");
        line.setBusinessLineName("消费分期");
        var lines = mock(cn.aslight.workhub.dao.project.BusinessLineMapper.class);
        when(lines.findByCode("BL000011")).thenReturn(line);
        java.util.concurrent.atomic.AtomicReference<IntakeRecordEntity> saved = new AtomicReference<>();
        when(intakeMapper.insert(any(IntakeRecordEntity.class))).thenAnswer(call -> {
            call.<IntakeRecordEntity>getArgument(0).setId(900L);
            saved.set(call.getArgument(0));
            return 1;
        });
        when(intakeMapper.findById(900L)).thenAnswer(call -> saved.get());

        IntakeRequestSource source = new IntakeRequestSource(77L, "XQ2026120007", "研发需求",
                "先行通设备宝付对接", "做 SFTP 对接", "先行通", "BL000011", "shihao", "zhanghongjun",
                LocalDate.of(2026, 12, 25), "3 人天", null, "附接口文档", "cairui", "蔡锐",
                LocalDateTime.of(2026, 12, 24, 9, 0));

        // 业务线在提交后被停用：整笔收录失败，审批人的「同意」一起回滚。
        line.setEnabled(false);
        IllegalArgumentException disabled = assertThrows(IllegalArgumentException.class,
                () -> service(false, lines).createFromRequest(source));
        assertEquals("业务线已停用，无法收录，请联系管理员", disabled.getMessage());
        verify(intakeMapper, never()).insert(any(IntakeRecordEntity.class));

        line.setEnabled(true);
        service(false, lines).createFromRequest(source);

        IntakeRecordEntity record = saved.get();
        assertEquals("工作台需求单", record.getSourceType());
        assertEquals("需求单审批", record.getSourceChannel());
        assertEquals("INTAKE_REQUEST:XQ2026120007", record.getExternalMessageId());
        assertEquals("cairui", record.getSenderName());
        assertEquals("cairui", record.getApplicantUserName());
        assertEquals("蔡锐", record.getProposerName());
        assertEquals("shihao", record.getDevelopmentOwnerUserName());
        assertEquals("zhanghongjun", record.getTestOwnerUserName());
        assertEquals("SDD", record.getDevelopmentStandard());
        assertEquals("研发需求", record.getRequirementType());
        assertEquals("BL000011", record.getBusinessLineCode());
        assertEquals("先行通设备宝付对接", record.getRequirementName());
        assertNull(record.getDemandStatus(), "先是待整理，识别成功后才进业务阶段");
        assertTrue(record.getRawContent().contains("需求名称：先行通设备宝付对接"));
        assertTrue(record.getRawContent().contains("预估启动时间：2026-12-25"));
        assertTrue(record.getRawContent().contains("预估工时：3 人天"));
        assertTrue(record.getRawContent().contains("备注：附接口文档"));
        assertFalse(record.getRawContent().contains("INTAKE_REQUEST"), "正文里不带内部编号");
        verify(enrichment).scheduleUploadedEnrichment(eq(900L), eq("需求单审批"), any());
        verify(attachmentService).copyIntakeRequestFilesToIntake(77L, 900L);
        verify(fieldsMapper).upsertBatch(any());
        verify(intakeMapper, never()).updateProcessInfo(anyLong(), any(), any(), any()); // 预估工时不写进过程信息

        when(intakeMapper.existsApproval("INTAKE_REQUEST:XQ2026120007", null)).thenReturn(true);
        IllegalArgumentException twice = assertThrows(IllegalArgumentException.class,
                () -> service(false, lines).createFromRequest(source));
        assertEquals("该需求单已收录，请勿重复收录", twice.getMessage());
        verify(intakeMapper, times(1)).insert(any(IntakeRecordEntity.class));
    }

    @Test
    void longRequestTextsStillFitTheRawContentColumn() {
        userMapperStubs();
        var line = new cn.aslight.workhub.model.project.BusinessLineEntity();
        line.setBusinessLineCode("BL000011");
        line.setEnabled(true);
        var lines = mock(cn.aslight.workhub.dao.project.BusinessLineMapper.class);
        when(lines.findByCode("BL000011")).thenReturn(line);
        java.util.concurrent.atomic.AtomicReference<IntakeRecordEntity> stored = new AtomicReference<>();
        when(intakeMapper.insert(any(IntakeRecordEntity.class))).thenAnswer(call -> {
            call.<IntakeRecordEntity>getArgument(0).setId(901L);
            stored.set(call.getArgument(0));
            return 1;
        });
        when(intakeMapper.findById(901L)).thenAnswer(call -> stored.get());
        String hugeSummary = "需".repeat(20000);
        String longRemark = "备".repeat(5000);
        IntakeRequestSource source = new IntakeRequestSource(78L, "XQ2026120008", "数据提取/运维",
                "全量取数", hugeSummary, "先行通", "BL000011", "shihao", null, null, null, true, longRemark,
                "cairui", "蔡锐", LocalDateTime.of(2026, 12, 24, 9, 0));

        service(false, lines).createFromRequest(source);

        IntakeRecordEntity saved = stored.get();
        String raw = saved.getRawContent();
        assertTrue(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= 65535, "正文不超过 TEXT 列上限");
        assertFalse(raw.contains("正文过长已截断"), "两万字以内、去掉备注后放得下，简介保持完整");
        assertTrue(raw.contains("需求描述：" + "需".repeat(20000)), "简介完整保留");
        assertFalse(raw.contains("备注："), "放不下时先去掉备注");
        assertNull(saved.getRemark(), "remark 列只有 255 字，放不下就只留在结构化字段里");
        assertTrue(raw.contains("需求描述："), "运维的简介叫需求描述");
        assertTrue(raw.contains("是否属ETC业务：是"));
    }

    private void userMapperStubs() {
        when(userMapper.findActiveUsers()).thenReturn(List.of(
                new UserOptionResponse("shihao", "石浩", null), new UserOptionResponse("cairui", "蔡锐", null)));
    }

    private IntakeService service(boolean withHandler) {
        return service(withHandler, null);
    }

    private IntakeService service(boolean withHandler, cn.aslight.workhub.dao.project.BusinessLineMapper lines) {
        IntakeStageHandlerService handlers = withHandler
                ? new IntakeStageHandlerService(flowMapper, userMapper, permissions, notifications, config) : null;
        return new IntakeService(intakeMapper, historyMapper, mock(IntakeWorkItemRelationMapper.class),
                mock(IntakeTodoMapper.class), fieldsMapper, lines, attachmentService, new IntakeStructuredDataExtractor(),
                new IntakeStructuredFieldNormalizer(), enrichment, mock(CodexCliSqlDraftGenerator.class), null,
                new ObjectMapper(), null, userMapper, null, handlers);
    }

    private void stubRecord(long id, String status) {
        when(intakeMapper.findById(id)).thenReturn(record(id, status));
    }

    private static IntakeRecordEntity record(long id, String status) {
        IntakeRecordEntity entity = new IntakeRecordEntity();
        entity.setId(id);
        entity.setSenderName("cairui");
        entity.setReceivedAt(LocalDateTime.of(2026, 12, 24, 9, 0));
        entity.setStructuredDataJson("""
                {"requirementType":"研发需求","requirementName":"先行通设备宝付对接","fields":[],"attachmentSummaries":[]}
                """);
        entity.setDevelopmentOwnerUserName("shihao");
        entity.setDemandStatus(status);
        return entity;
    }

    private static IntakeStageActionRequest action(String action) {
        IntakeStageActionRequest request = new IntakeStageActionRequest();
        request.setAction(action);
        request.setAiClarificationEnabled(false);
        return request;
    }

    private void grant(String userName, long userId, String... codes) {
        SysUserEntity user = new SysUserEntity();
        user.setId(userId);
        user.setUserName(userName);
        when(permissions.requireActiveUser(userName)).thenReturn(user);
        when(permissions.permissionCodes(userId)).thenReturn(List.of(codes));
    }

    private static IntakeStageHandlerEntity handler(String action, String role) {
        IntakeStageHandlerEntity entity = new IntakeStageHandlerEntity();
        entity.setRequirementType("研发需求");
        entity.setActionCode(action);
        entity.setHandlerRole(role);
        return entity;
    }
}
