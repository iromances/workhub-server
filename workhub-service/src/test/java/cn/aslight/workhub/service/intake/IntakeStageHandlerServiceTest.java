package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.IntakeFlowMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.intake.IntakeStageActions;
import cn.aslight.workhub.model.intake.IntakeStageHandlerEntity;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.model.system.UserOptionResponse;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.notification.NotificationService;
import cn.aslight.workhub.service.system.SysConfigService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** REQ-d4ba7da5：阶段处理人怎么算、谁能操作、阶段变化通知谁。配置来自 pm_intake_stage_handler 的默认值。 */
class IntakeStageHandlerServiceTest {
    private final IntakeFlowMapper flowMapper = mock(IntakeFlowMapper.class);
    private final UserMapper userMapper = mock(UserMapper.class);
    private final PermissionContextService permissions = mock(PermissionContextService.class);
    private final NotificationService notifications = mock(NotificationService.class);
    private final SysConfigService config = mock(SysConfigService.class);
    private IntakeStageHandlerService service;

    @BeforeEach
    void setUp() {
        service = new IntakeStageHandlerService(flowMapper, userMapper, permissions, notifications, config);
        when(userMapper.findActiveUsers()).thenReturn(List.of(
                new UserOptionResponse("shihao", "石浩", null),
                new UserOptionResponse("zhanghongjun", "张红军", null),
                new UserOptionResponse("cairui", "蔡锐", null),
                new UserOptionResponse("wangwenlong", "王文龙", null)));
        grant("shihao", 1L, "intake:stage:operate");
        grant("wangwenlong", 2L, "intake:stage:operate");
        grant("admin", 3L, "intake:stage:operate", "intake:stage:override");
        grant("cairui", 4L, "intake:record:view");
        Map<String, String> roles = new HashMap<>();
        for (String action : IntakeStageHandlerService.DEVELOPMENT_ACTIONS) {
            roles.put(action, "PASS_TESTING".equals(action) ? "TEST_OWNER"
                    : "CONFIRM_ACCEPTANCE".equals(action) ? "APPLICANT" : "DEV_OWNER");
        }
        for (String action : IntakeStageHandlerService.OPERATIONS_ACTIONS) {
            roles.put(action, "CONFIRM_ACCEPTANCE".equals(action) ? "APPLICANT" : "DEV_OWNER");
        }
        when(flowMapper.findStageHandlers(any())).thenAnswer(call -> roles.entrySet().stream()
                .map(entry -> handler(entry.getKey(), entry.getValue())).toList());
    }

    @Test
    void enforcementIsOnByDefaultAndOffOnlyWhenConfiguredFalse() {
        assertTrue(service.enforced(), "没配置时按启用");
        when(config.findPlainValue("intake.stageHandler", "enforce")).thenReturn("false");
        assertFalse(service.enforced());
        when(config.findPlainValue("intake.stageHandler", "enforce")).thenReturn("FALSE");
        assertFalse(service.enforced());
        when(config.findPlainValue("intake.stageHandler", "enforce")).thenReturn("true");
        assertTrue(service.enforced());
        when(config.findPlainValue("intake.stageHandler", "enforce")).thenThrow(new IllegalStateException("读不到"));
        assertTrue(service.enforced(), "配置读不到时按启用");
    }

    @Test
    void forwardActionsCoverEveryStageOfBothTypes() {
        assertEquals(List.of("START_CLARIFICATION"), IntakeStageHandlerService.forwardActions("研发需求", "已收录"));
        assertEquals(List.of("COMPLETE_EVALUATION"), IntakeStageHandlerService.forwardActions("研发需求", "待评估"));
        assertEquals(List.of("SUBMIT_TESTING"), IntakeStageHandlerService.forwardActions("研发需求", "开发完成"));
        assertEquals(List.of("CONFIRM_RECORDED", "START_CLARIFICATION"), IntakeStageHandlerService.forwardActions("数据提取/运维", "已收录"));
        assertTrue(IntakeStageHandlerService.forwardActions("研发需求", "已暂停").isEmpty());
        assertTrue(IntakeStageHandlerService.forwardActions("研发需求", "已完成").isEmpty());
        assertEquals(List.of("START_CLARIFICATION"), IntakeStageHandlerService.forwardActions(null, "已收录"),
                "没有需求类型的按研发链算，与阶段流转规则一致");
        assertEquals(13, IntakeStageHandlerService.actionsOf("研发需求").size());
        assertEquals(10, IntakeStageHandlerService.actionsOf("数据提取/运维").size());
    }

    @Test
    void devOwnerMayAdvanceAndOthersAreToldWhoHandlesIt() {
        IntakeRecordEntity record = record("研发需求", "shihao", null, null);

        assertFalse(service.check(record, "START_CLARIFICATION", "shihao"), "处理人本人，不是代操作");
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.check(record, "START_CLARIFICATION", "wangwenlong"));
        assertEquals("当前由研发负责人（石浩）处理，你不能操作", error.getMessage());
        assertThrows(IllegalArgumentException.class, () -> service.check(record, "START_CLARIFICATION", "cairui"),
                "连阶段操作权限都没有的人同样被拒");
        assertTrue(service.check(record, "START_CLARIFICATION", "admin"), "有代操作权限的人放行，并记为代操作");
    }

    @Test
    void rollbackPauseResumeAndCloseAreGuardedToo() {
        IntakeRecordEntity record = record("研发需求", "shihao", null, null);
        for (String action : List.of("ROLLBACK_STAGE", "PAUSE", "RESUME", "CLOSE_REQUIREMENT")) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> service.check(record, action, "wangwenlong"), action);
            assertEquals("当前由研发负责人（石浩）处理，你不能操作", error.getMessage());
            assertFalse(service.check(record, action, "shihao"), action);
        }
    }

    @Test
    void testingFallsBackToDevOwnerWhenThereIsNoTestOwner() {
        IntakeRecordEntity noTester = record("研发需求", "shihao", null, null);
        assertEquals("当前由研发负责人（石浩）处理，你不能操作", assertThrows(IllegalArgumentException.class,
                () -> service.check(noTester, "PASS_TESTING", "wangwenlong")).getMessage(),
                "没有测试负责人时测试通过退回研发负责人");
        IntakeRecordEntity withTester = record("研发需求", "shihao", "zhanghongjun", null);
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.check(withTester, "PASS_TESTING", "shihao"));
        assertEquals("当前由测试负责人（张红军）处理，你不能操作", error.getMessage());
        assertFalse(service.check(withTester, "PASS_TESTING", "zhanghongjun"));
    }

    @Test
    void acceptanceFallsBackToDevOwnerWhenThereIsNoApplicant() {
        IntakeRecordEntity legacy = record("研发需求", "shihao", null, null);
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> service.check(legacy, "CONFIRM_ACCEPTANCE", "zhanghongjun"));
        assertEquals("当前由研发负责人（石浩）处理，你不能操作", error.getMessage(), "老需求的验收通过由研发负责人处理");

        IntakeRecordEntity fromRequest = record("研发需求", "shihao", "zhanghongjun", "cairui");
        assertEquals("当前由需求提出人（蔡锐）处理，你不能操作", assertThrows(IllegalArgumentException.class,
                () -> service.check(fromRequest, "CONFIRM_ACCEPTANCE", "shihao")).getMessage());
        assertFalse(service.check(fromRequest, "CONFIRM_ACCEPTANCE", "cairui"));
    }

    @Test
    void withoutDevOwnerOrWithoutConfigAnyoneWithPermissionMayAct() {
        IntakeRecordEntity noOwner = record("研发需求", null, null, null);
        assertFalse(service.check(noOwner, "START_CLARIFICATION", "wangwenlong"), "没有研发负责人时退回任何有权限的人");
        when(flowMapper.findStageHandlers(any())).thenReturn(List.of());
        IntakeRecordEntity unconfigured = record("研发需求", "shihao", null, null);
        assertFalse(service.check(unconfigured, "START_CLARIFICATION", "wangwenlong"), "没配置的动作退回任何有权限的人");
    }

    @Test
    void switchOffRemovesEveryRestriction() {
        when(config.findPlainValue("intake.stageHandler", "enforce")).thenReturn("false");
        IntakeRecordEntity record = record("研发需求", "shihao", null, null);
        assertFalse(service.check(record, "CONFIRM_ACCEPTANCE", "wangwenlong"));
        assertFalse(service.check(record, "PASS_TESTING", "wangwenlong"));
    }

    @Test
    void resolveListsOnlyWhatTheOperatorMayDoAndAlwaysSaysWhoHandlesNext() {
        IntakeRecordEntity recorded = record("研发需求", "shihao", null, null);

        IntakeStageActions forOwner = service.resolve(recorded, "已收录", service.operator("shihao"));
        assertEquals("START_CLARIFICATION", forOwner.nextAction());
        assertEquals(List.of("START_CLARIFICATION", "PAUSE", "CLOSE_REQUIREMENT"), forOwner.allowedActions(),
                "已收录没有可回退的上一阶段");
        assertEquals("DEV_OWNER", forOwner.handlerRole());
        assertEquals("研发负责人", forOwner.handlerRoleName());
        assertEquals(List.of("shihao"), forOwner.handlerUserNames());
        assertEquals(List.of("石浩"), forOwner.handlerDisplayNames());
        assertEquals(false, forOwner.override());

        IntakeStageActions forOther = service.resolve(recorded, "已收录", service.operator("wangwenlong"));
        assertEquals(List.of(), forOther.allowedActions(), "不是处理人：下一步、暂停、关闭都不可做");
        assertEquals(List.of("shihao"), forOther.handlerUserNames(), "但看得到由谁处理");

        IntakeStageActions forOverride = service.resolve(recorded, "待排期", service.operator("admin"));
        assertEquals(List.of("CONFIRM_SCHEDULING", "ROLLBACK_STAGE", "PAUSE", "CLOSE_REQUIREMENT"), forOverride.allowedActions());
        assertEquals(true, forOverride.override());

        assertEquals(List.of(), service.resolve(recorded, "已收录", service.operator("cairui")).allowedActions(),
                "没有阶段操作权限的人恒为空");
        assertEquals(List.of("RESUME"), service.resolve(record("研发需求", "shihao", null, null), "已暂停",
                service.operator("shihao")).allowedActions(), "已暂停只能恢复");
        assertEquals(List.of(), service.resolve(recorded, "已完成", service.operator("shihao")).allowedActions());
        assertNull(service.resolve(recorded, "已完成", service.operator("shihao")).nextAction());

        IntakeStageActions testing = service.resolve(record("研发需求", "shihao", "zhanghongjun", null), "测试中",
                service.operator("shihao"));
        assertEquals("TEST_OWNER", testing.handlerRole(), "测试中的下一步由测试负责人处理");
        assertEquals(List.of("zhanghongjun"), testing.handlerUserNames());
        assertFalse(testing.allowedActions().contains("PASS_TESTING"), "研发负责人在测试阶段不能点测试通过");
        assertTrue(testing.allowedActions().contains("ROLLBACK_STAGE"), "但回退、暂停、关闭仍归研发负责人");

        IntakeStageActions opsRecorded = service.resolve(record("数据提取/运维", "shihao", null, null), "已收录",
                service.operator("shihao"));
        assertEquals(List.of("CONFIRM_RECORDED", "START_CLARIFICATION", "PAUSE", "CLOSE_REQUIREMENT"), opsRecorded.allowedActions(),
                "运维的已收录有确认收录和开始澄清两条路");
    }

    @Test
    void resolveAllReadsConfigAndNamesOncePerPage() {
        IntakeRecordEntity mine = record("研发需求", "shihao", null, null);
        IntakeRecordEntity theirs = record("研发需求", "wangwenlong", null, null);
        IntakeRecordEntity ops = record("数据提取/运维", "shihao", null, null);
        List<IntakeRecordEntity> page = List.of(mine, theirs, ops);
        page.forEach(item -> item.setDemandStatus("已收录"));
        Map<Long, IntakeStageActions> result = service.resolveAll(page, "shihao");
        assertEquals(3, result.size());
        assertTrue(result.get(mine.getId()).allowedActions().contains("START_CLARIFICATION"));
        assertFalse(result.get(theirs.getId()).allowedActions().contains("START_CLARIFICATION"));
        assertTrue(result.get(ops.getId()).allowedActions().contains("CONFIRM_RECORDED"));
        verify(flowMapper, times(2)).findStageHandlers(any());
        verify(userMapper, times(1)).findActiveUsers();
        assertTrue(service.resolveAll(List.of(), "shihao").isEmpty());
    }

    @Test
    void stageChangeNotifiesTheNextHandlersExceptTheOperator() {
        IntakeRecordEntity record = record("研发需求", "shihao", null, null);
        service.notifyStageChanged(record, "待评估", "shihao");
        verifyNoInteractions(notifications); // 处理人就是操作人本人时不发

        record.setTestOwnerUserName("zhanghongjun");
        service.notifyStageChanged(record, "测试中", "shihao");
        ArgumentCaptor<String> recipient = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> dedupe = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> target = ArgumentCaptor.forClass(String.class);
        verify(notifications).createSystemNotification(recipient.capture(), eq("INTAKE_STAGE"), any(), any(), any(), isNull(),
                dedupe.capture(), target.capture());
        assertEquals("zhanghongjun", recipient.getValue());
        assertEquals("INTAKE_STAGE:" + record.getId() + ":测试中:zhanghongjun", dedupe.getValue());
        assertEquals("/demands/list?intakeId=" + record.getId(), target.getValue());

        verifyNoMoreInteractions(notifications);
        service.notifyStageChanged(record, "已暂停", "shihao");
        service.notifyStageChanged(record, "已完成", "shihao");
        verifyNoMoreInteractions(notifications); // 没有下一步的阶段不发

        doThrow(new IllegalStateException("库不可用")).when(notifications)
                .createSystemNotification(any(), any(), any(), any(), any(), any(), any(), any());
        assertDoesNotThrow(() -> service.notifyStageChanged(record, "测试中", "shihao"), "发送失败只记日志");
    }

    @Test
    void operatorWithoutStagePermissionOrUnknownAccountCanDoNothing() {
        IntakeStageHandlerService.Operator requester = service.operator("cairui");
        assertEquals("cairui", requester.userName());
        assertFalse(requester.canOperate());
        assertFalse(requester.canOverride());
        IntakeStageHandlerService.Operator unknown = service.operator("ghost");
        assertFalse(unknown.canOperate());
        when(permissions.requireActiveUser("ghost")).thenThrow(new IllegalArgumentException("用户不存在"));
        assertFalse(service.operator("ghost").canOperate(), "账号不存在时按没有任何阶段权限处理");
        assertNull(service.operator("  ").userName());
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

    private static int nextId = 1;

    private static IntakeRecordEntity record(String requirementType, String devOwner, String testOwner, String applicant) {
        IntakeRecordEntity record = new IntakeRecordEntity();
        record.setId((long) nextId++);
        record.setRequirementType(requirementType);
        record.setRequirementName("先行通设备宝付对接");
        record.setDevelopmentOwnerUserName(devOwner);
        record.setTestOwnerUserName(testOwner);
        record.setApplicantUserName(applicant);
        return record;
    }
}
