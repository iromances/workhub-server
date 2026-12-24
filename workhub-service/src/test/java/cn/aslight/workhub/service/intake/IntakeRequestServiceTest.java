package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.attachment.AttachmentEntity;
import cn.aslight.workhub.model.attachment.AttachmentResponse;
import cn.aslight.workhub.model.intake.IntakeDetailResponse;
import cn.aslight.workhub.model.intake.IntakeFlowEntity;
import cn.aslight.workhub.model.intake.IntakeFlowNodeEntity;
import cn.aslight.workhub.model.intake.IntakeFlowSaveRequest;
import cn.aslight.workhub.model.intake.IntakeProcessInfoResponse;
import cn.aslight.workhub.model.intake.IntakeRequestDecisionEntity;
import cn.aslight.workhub.model.intake.IntakeRequestDetailResponse;
import cn.aslight.workhub.model.intake.IntakeRequestEntity;
import cn.aslight.workhub.model.intake.IntakeRequestForm;
import cn.aslight.workhub.model.intake.IntakeRequestNodeEntity;
import cn.aslight.workhub.model.intake.IntakeRequestNodeResponse;
import cn.aslight.workhub.model.intake.IntakeRequestProgress;
import cn.aslight.workhub.model.intake.IntakeRequestRoundEntity;
import cn.aslight.workhub.model.intake.IntakeRequestRoundResponse;
import cn.aslight.workhub.model.intake.IntakeRequestSource;
import cn.aslight.workhub.model.intake.IntakeRequestSummaryResponse;
import cn.aslight.workhub.model.intake.IntakeStructuredData;
import cn.aslight.workhub.model.intake.IntakeUserRef;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.attachment.AttachmentService;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.notification.NotificationSchemaInitializer;
import cn.aslight.workhub.service.notification.NotificationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.multipart.MultipartFile;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * REQ-d4ba7da5 T-08：需求单从提交到通过、驳回、撤回、重新提交的全部规则，以及提出人看的研发进度。
 * 真实 Mapper SQL（H2）、真实的流程配置服务、附件服务、站内信服务；自动收录用 mock，权限上下文的 mock 查真实的授权表。
 */
class IntakeRequestServiceTest extends IntakeRequestWorkflowTestBase {
    private static final String DEV_TYPE = IntakeFlowEntity.TYPE_DEVELOPMENT;
    private static final String OPS_TYPE = IntakeFlowEntity.TYPE_OPERATIONS;
    private static final String BL = "BL_TEST";
    private static final String APPLICANT = "cairui";
    private static final String DEV = "shihao";
    private static final String TESTER = "zhanghongjun";
    private static final String OTHER_DEV = "wangwenlong";
    /** 节点 1「业务负责人」，或签。 */
    private static final String ZHANGSAN = "zhangsan";
    private static final String LISI = "lisi";
    /** 节点 3「技术总监」，会签。 */
    private static final String WANGWU = "wangwu";
    private static final String ZHAOLIU = "zhaoliu";
    private static final String ADMIN = "admin";
    private static final String STRANGER = "stranger";
    private static final String NO_FLOW = "该需求类型尚未配置审批流程，请联系管理员";
    private static final String NOT_APPROVING = "该需求单不在审批中，不能处理";

    private final Map<String, Long> userIds = new HashMap<>();
    private IntakeFlowService flows;
    private IntakeRequestService service;
    private IntakeService intakeService;
    private NotificationService notificationService;
    private PermissionContextService permissions;
    private BusinessLineMapper businessLines;

    @BeforeEach
    void setUpRequests() {
        user(APPLICANT, "蔡锐", "intake:request:view", "intake:request:create");
        // 开发负责人既是候选，也在流程里当审批人，所以同时有「待我审批」。
        user(DEV, "石浩", "intake:stage:operate", "intake:approval:view");
        user(TESTER, "张红军", "intake:stage:operate");
        user(OTHER_DEV, "王文龙", "intake:stage:operate");
        user(ZHANGSAN, "张三", "intake:approval:view");
        user(LISI, "李四", "intake:approval:view");
        user(WANGWU, "王五", "intake:approval:view");
        user(ZHAOLIU, "赵六", "intake:approval:view");
        user(ADMIN, "管理员", "intake:flow:manage", "intake:record:view");
        user(STRANGER, "路人");

        // 权限上下文用 mock，但「有没有某个权限码」查的是真实的角色授权表，访问规则因此是真的在算。
        permissions = mock(PermissionContextService.class);
        when(permissions.requireActiveUser(anyString())).thenAnswer(call -> {
            Long userId = userIds.get((String) call.getArgument(0));
            if (userId == null) {
                throw new IllegalArgumentException("用户不存在");
            }
            SysUserEntity user = new SysUserEntity();
            user.setId(userId);
            user.setUserName(call.getArgument(0));
            return user;
        });
        when(permissions.permissionCodes(anyLong()))
                .thenAnswer(call -> sysPermissionMapper.findPermissionCodesByUserId(call.getArgument(0)));

        businessLines = mock(BusinessLineMapper.class);
        when(businessLines.findAll(null)).thenReturn(List.of(line(BL, "测试业务线", true), line("BL_OFF", "已停用业务线", false)));
        when(businessLines.findByCode(BL)).thenReturn(line(BL, "测试业务线", true));
        when(businessLines.findByCode("BL_OFF")).thenReturn(line("BL_OFF", "已停用业务线", false));
        intakeService = mock(IntakeService.class);
        notificationService = new NotificationService(notificationMapper, mock(NotificationSchemaInitializer.class));
        flows = new IntakeFlowService(flowMapper, userMapper);
        service = newService(notificationService);
    }

    // ---- 候选 ----

    @Test
    void ownerOptionsListOnlyActiveAccountsWithStageOperatePermission() {
        assertEquals(List.of(DEV, OTHER_DEV, TESTER), userNames(service.ownerOptions()),
                "只返回有阶段操作权限的启用账号");
        assertEquals("石浩", service.ownerOptions().get(0).displayName());
        jdbc.update("UPDATE sys_user SET status = 'DISABLED' WHERE user_name = ?", OTHER_DEV);
        assertEquals(List.of(DEV, TESTER), userNames(service.ownerOptions()), "停用的账号不算");
    }

    // ---- 创建 ----

    @Test
    void createValidatesRequiredFieldsAndOwnersByType() {
        defaultFlow();
        assertRejected(Form.of(DEV_TYPE).type(null), "请选择需求类型");
        assertRejected(Form.of(DEV_TYPE).type("别的东西"), "需求类型不支持：别的东西");
        assertRejected(Form.of(DEV_TYPE).title("  "), "请填写需求名称");
        assertRejected(Form.of(DEV_TYPE).summary(" "), "请填写需求简介");
        assertRejected(Form.of(OPS_TYPE).summary(""), "请填写需求描述");
        assertRejected(Form.of(DEV_TYPE).subsidiary(""), "请填写业务归属子公司");
        assertRejected(Form.of(DEV_TYPE).businessLine(" "), "请选择业务线");
        assertRejected(Form.of(DEV_TYPE).devOwner(""), "请选择开发负责人");
        assertRejected(Form.of(DEV_TYPE).devOwner(STRANGER), "开发负责人「stranger」不在候选范围，请重新选择");
        assertRejected(Form.of(DEV_TYPE).quality(STRANGER), "质量负责人「stranger」不在候选范围，请重新选择");
        assertRejected(Form.of(DEV_TYPE).title("名".repeat(201)), "需求名称不能超过 200 字");
        assertRejected(Form.of(DEV_TYPE).summary("介".repeat(20001)), "需求简介不能超过 20000 字");
        assertRejected(Form.of(DEV_TYPE).subsidiary("司".repeat(129)), "业务归属子公司不能超过 128 字");
        assertRejected(Form.of(DEV_TYPE).effort("工".repeat(33)), "预估工时不能超过 32 字");
        assertRejected(Form.of(DEV_TYPE).remark("注".repeat(5001)), "备注不能超过 5000 字");
        assertRejected(Form.of(DEV_TYPE).businessLine("BL_NONE"), "业务线不存在，请重新选择");
        assertRejected(Form.of(DEV_TYPE).businessLine("BL_OFF"), "业务线已停用，无法收录，请联系管理员");
        assertCount(jdbc, "pm_intake_request", 0);

        // 可选项边界：恰好到上限可以用；研发类型不存「是否属 ETC 业务」。
        IntakeRequestDetailResponse edge = service.create(Form.of(DEV_TYPE).title("名".repeat(200))
                .summary("介".repeat(20000)).subsidiary("司".repeat(128)).effort("工".repeat(32))
                .remark("注".repeat(5000)).etc(true).quality("").build(), null, APPLICANT);
        assertEquals(200, edge.title().length());
        assertNull(edge.qualityOwnerUserName());
        assertNull(edge.etcBusiness(), "研发需求不适用 ETC 业务");
        assertEquals("注".repeat(5000), edge.remark());
    }

    @Test
    void createFailsWithoutAnEnabledFlowAndLeavesNoData() {
        MockMultipartFile attachment = file("接口文档.pdf", 1, 2, 3);
        assertEquals(NO_FLOW, assertThrows(IllegalArgumentException.class,
                () -> service.create(Form.of(DEV_TYPE).build(), List.of(attachment), APPLICANT)).getMessage());
        assertWorkflowEmpty();

        // 只给运维配了流程，研发仍然提不了。
        flows.saveNodes("OPERATIONS", chain(fixed("运维确认", DEV)), ADMIN);
        assertEquals(NO_FLOW, assertThrows(IllegalArgumentException.class,
                () -> service.create(Form.of(DEV_TYPE).build(), null, APPLICANT)).getMessage());
        assertWorkflowEmpty();

        // 表单里也接受类型码。
        IntakeRequestDetailResponse operations = service.create(Form.of("OPERATIONS").etc(true).build(), null, APPLICANT);
        assertEquals(OPS_TYPE, operations.requirementType());
        assertEquals(Boolean.TRUE, operations.etcBusiness());
        assertEquals("运维确认", operations.currentNodeName());
        assertCount(jdbc, "pm_intake_request", 1);
    }

    @Test
    void createStartsRoundOneAtNodeOneAndNotifiesItsApprovers() {
        defaultFlow();
        IntakeRequestDetailResponse detail = service.create(Form.of(DEV_TYPE).build(),
                List.of(file("接口文档.pdf", 1, 2, 3), file("说明.txt", 9)), APPLICANT);

        assertEquals(IntakeRequestEntity.STATUS_APPROVING, detail.status(), "成功后需求单审批中");
        assertEquals(1, detail.roundCount());
        assertTrue(detail.requestNo().matches("XQ\\d{10}"), "单号是 XQ + 年月 + 4 位序号：" + detail.requestNo());
        assertEquals(APPLICANT, detail.applicantUserName());
        assertEquals("蔡锐", detail.applicantName());
        assertEquals(DEV, detail.devOwnerUserName());
        assertEquals("石浩", detail.devOwnerName());
        assertEquals(TESTER, detail.qualityOwnerUserName());
        assertEquals("张红军", detail.qualityOwnerName());
        assertEquals("测试业务线", detail.businessLineName());
        assertEquals("接口文档见附件", detail.summary());
        assertEquals("备注", detail.remark());
        assertEquals(LocalDate.of(2026, 12, 25), detail.expectedDate());
        assertEquals("3 人天", detail.estimatedEffort());
        assertEquals(1, detail.currentNodeSeq());
        assertEquals("业务负责人", detail.currentNodeName());
        assertEquals(List.of("WITHDRAW"), detail.allowedActions(), "提出人在审批中只能撤回");
        assertNull(detail.progress());
        assertEquals(List.of("接口文档.pdf", "说明.txt"), detail.attachments().stream()
                .map(AttachmentResponse::fileName).toList());
        assertTrue(detail.attachments().stream().allMatch(attachment -> attachment.downloadUrl()
                .equals("/api/intake-requests/" + detail.id() + "/attachments/" + attachment.id())));

        assertEquals(1, detail.rounds().size());
        IntakeRequestRoundResponse round = detail.rounds().get(0);
        assertEquals(1, round.roundNo());
        assertEquals(IntakeRequestRoundEntity.STATUS_APPROVING, round.status());
        assertEquals(1, round.currentNodeSeq());
        assertNull(round.finishedAt());
        assertEquals(List.of("APPROVING", "WAITING", "WAITING"), statuses(round));
        assertNotNull(round.nodes().get(0).startedAt(), "节点 1 记了开始时间");
        assertEquals(List.of(ZHANGSAN, LISI), userNames(round.nodes().get(0).approvers()));
        assertEquals(List.of("张三", "李四"), round.nodes().get(0).approvers().stream().map(IntakeUserRef::displayName).toList());
        assertEquals("DEV_OWNER", round.nodes().get(1).approverSource());
        assertEquals(List.of(DEV), userNames(round.nodes().get(1).approvers()),
                "DEV_OWNER 节点在这一轮的审批人就是需求单的开发负责人");
        assertEquals(List.of(WANGWU, ZHAOLIU), userNames(round.nodes().get(2).approvers()));
        assertEquals(List.of("SUBMIT"), round.decisions().stream().map(decision -> decision.action()).toList());
        assertNull(round.decisions().get(0).nodeSeq(), "提交记录不属于任何节点");

        assertCount(jdbc, "pm_intake_request", 1);
        assertCount(jdbc, "pm_intake_request_round", 1);
        assertCount(jdbc, "pm_intake_request_node", 3);
        assertEquals(2, attachment(detail.id()).size());

        // 审批人收到站内信：节点 1 的两个审批人各一条，别人没有。
        assertEquals(1, notices(ZHANGSAN).size());
        NoticeRow toZhangsan = notices(ZHANGSAN).get(0);
        assertEquals("INTAKE_REQUEST", toZhangsan.type());
        assertEquals("需求单 " + detail.requestNo() + " 待你审批", toZhangsan.title());
        assertEquals("INTAKE_REQUEST:" + detail.id() + ":1:1:" + ZHANGSAN, toZhangsan.dedupeKey());
        assertEquals("/demands/pending-approvals?requestId=" + detail.id(), toZhangsan.targetPath());
        assertEquals("INTAKE_REQUEST:" + detail.id() + ":1:1:" + LISI, notices(LISI).get(0).dedupeKey());
        assertTrue(notices(DEV).isEmpty() && notices(APPLICANT).isEmpty());
        assertCount(jdbc, "sys_notification", 2);
    }

    // ---- 三个列表 ----

    @Test
    void listPermissionsDependOnTheScope() {
        defaultFlow();
        Long id = create();
        assertEquals("无权查看我的需求单", assertThrows(AccessDeniedException.class,
                () -> service.page("mine", null, null, null, 1, 10, ZHANGSAN)).getMessage(), "审批人没有「我的需求单」权限");
        assertEquals("无权查看待我审批", assertThrows(AccessDeniedException.class,
                () -> service.page("pending", null, null, null, 1, 10, APPLICANT)).getMessage(), "提出人没有「待我审批」权限");
        assertEquals("无权查看我已处理的", assertThrows(AccessDeniedException.class,
                () -> service.page("handled", null, null, null, 1, 10, APPLICANT)).getMessage());
        assertThrows(AccessDeniedException.class, () -> service.page(null, null, null, null, 1, 10, STRANGER));
        assertThrows(AccessDeniedException.class, () -> service.page("pending", null, null, null, 1, 10, STRANGER));
        assertEquals("需求单范围不支持：bogus", assertThrows(IllegalArgumentException.class,
                () -> service.page("bogus", null, null, null, 1, 10, APPLICANT)).getMessage());
        assertEquals("需求单状态不支持：DONE", assertThrows(IllegalArgumentException.class,
                () -> service.page("mine", "DONE", null, null, 1, 10, APPLICANT)).getMessage());
        assertEquals(1, service.page("mine", null, null, null, 1, 10, APPLICANT).total());
        assertEquals(1, service.page("pending", null, null, null, 1, 10, ZHANGSAN).total());
        assertEquals(id, service.page("pending", null, null, null, 1, 10, LISI).items().get(0).id());
        assertEquals(0, service.page("handled", null, null, null, 1, 10, ZHANGSAN).total(), "只看过、没处理过不算");
    }

    @Test
    void mineListsOnlyTheApplicantsRequestsWithFiltersAndPaging() {
        defaultFlow();
        Long first = create();
        Long second = create();
        Long third = create();
        user("bob", "鲍勃", "intake:request:view");
        assertEquals(0, service.page("mine", null, null, null, 1, 10, "bob").total(), "另一个账号看不到别人提的单");

        IntakeRequestService.Page all = service.page("mine", null, null, null, 1, 10, APPLICANT);
        assertEquals(3, all.total());
        assertEquals(List.of(third, second, first), ids(all), "新的在前");
        IntakeRequestSummaryResponse row = all.items().get(2);
        assertEquals("业务负责人", row.currentNodeName(), "列表里带当前节点");
        assertEquals(1, row.currentNodeSeq());
        assertEquals("石浩", row.devOwnerName());
        assertEquals("测试业务线", row.businessLineName());
        assertEquals("蔡锐", row.applicantName());
        assertTrue(row.requestNo().startsWith("XQ"));

        IntakeRequestService.Page secondPage = service.page("mine", null, null, null, 2, 2, APPLICANT);
        assertEquals(3, secondPage.total(), "分页时 total 是总数");
        assertEquals(List.of(first), ids(secondPage));
        assertEquals(3, service.page("mine", null, null, null, 0, 500, APPLICANT).items().size(),
                "page 小于 1 按 1 算，pageSize 超过 100 按 100 算");

        service.decide(first, "REJECT", "方案不清晰", ZHANGSAN);
        assertEquals(List.of(first), ids(service.page("mine", "REJECTED", null, null, 1, 10, APPLICANT)));
        assertEquals(2, service.page("mine", "APPROVING", null, null, 1, 10, APPLICANT).total());
        assertEquals(3, service.page("mine", "", null, null, 1, 10, APPLICANT).total(), "空状态等于不筛");
        LocalDateTime now = LocalDateTime.now();
        assertEquals(3, service.page("mine", null, now.minusHours(1), now.plusHours(1), 1, 10, APPLICANT).total());
        assertEquals(0, service.page("mine", null, now.plusMinutes(1), null, 1, 10, APPLICANT).total(), "from 之后的");
        assertEquals(0, service.page("mine", null, null, now.minusMinutes(1), 1, 10, APPLICANT).total(), "to 之前的");
    }

    @Test
    void pendingListFollowsTheCurrentNode() {
        defaultFlow();
        Long id = create();
        assertEquals(1, service.page("pending", null, null, null, 1, 10, ZHANGSAN).total());
        assertEquals(1, service.page("pending", null, null, null, 1, 10, LISI).total());
        assertEquals(0, service.page("pending", null, null, null, 1, 10, DEV).total(), "还没轮到开发负责人");

        service.decide(id, "APPROVE", null, ZHANGSAN);
        assertEquals(0, service.page("pending", null, null, null, 1, 10, ZHANGSAN).total(), "上一节点的审批人不再看到");
        assertEquals(0, service.page("pending", null, null, null, 1, 10, LISI).total(), "或签通过后另一个人的待办也消失");
        IntakeRequestService.Page forDev = service.page("pending", null, null, null, 1, 10, DEV);
        assertEquals(1, forDev.total(), "下一节点的审批人看到");
        assertEquals("开发负责人确认", forDev.items().get(0).currentNodeName());
        assertEquals(2, forDev.items().get(0).currentNodeSeq());
        assertEquals(1, service.page("handled", null, null, null, 1, 10, ZHANGSAN).total(), "处理过的出现在「我已处理的」");
        assertEquals(0, service.page("handled", null, null, null, 1, 10, LISI).total());
    }

    // ---- 同意与驳回 ----

    @Test
    void orNodePassesOnFirstApprovalAndTheSecondApproverIsToldWhoHandledIt() {
        defaultFlow();
        Long id = create();
        service.decide(id, "APPROVE", "可以", ZHANGSAN);
        IntakeRequestRoundResponse round = round(id, 1);
        assertEquals(List.of("APPROVED", "APPROVING", "WAITING"), statuses(round));
        assertNotNull(round.nodes().get(0).finishedAt());
        assertEquals(2, round.currentNodeSeq());
        assertEquals(List.of("SUBMIT", "APPROVE"), round.decisions().stream().map(decision -> decision.action()).toList());
        assertEquals(1, round.decisions().get(1).nodeSeq(), "处理记录带节点序号");
        assertEquals("业务负责人", round.decisions().get(1).nodeName());
        assertEquals("张三", round.decisions().get(1).displayName());
        assertEquals("可以", round.decisions().get(1).opinion());
        assertEquals(IntakeRequestEntity.STATUS_APPROVING, status(id));

        // 另一个审批人拿着过期页面再点同意。
        assertEquals("该节点已由张三处理", assertThrows(IllegalArgumentException.class,
                () -> service.decide(id, "APPROVE", null, LISI)).getMessage());
        assertEquals("你已处理过该节点", assertThrows(IllegalArgumentException.class,
                () -> service.decide(id, "APPROVE", null, ZHANGSAN)).getMessage(), "同一个人也不能再点一次");
        assertEquals(1, decisionCount("APPROVE"), "多出来的同意没有落库");
        // 进入节点 2：开发负责人收到站内信。
        assertEquals("需求单 " + service.detail(id, DEV).requestNo() + " 待你审批", notices(DEV).get(0).title());
        assertEquals("INTAKE_REQUEST:" + id + ":1:2:" + DEV, notices(DEV).get(0).dedupeKey());
    }

    @Test
    void andNodeNeedsEveryApproverAndNobodyApprovesTwice() {
        defaultFlow();
        stubIntakeCreated(450L);
        Long id = create();
        service.decide(id, "APPROVE", null, ZHANGSAN);
        service.decide(id, "APPROVE", null, DEV);
        service.decide(id, "APPROVE", null, WANGWU);
        assertEquals(List.of("APPROVED", "APPROVED", "APPROVING"), statuses(round(id, 1)), "会签：一个人同意后节点还在审批中");
        assertEquals(IntakeRequestEntity.STATUS_APPROVING, status(id));
        assertEquals(List.of(), service.detail(id, WANGWU).allowedActions(),
                "会签里已经同意过的人，节点还在审批中也不再给同意、驳回按钮");
        assertEquals(List.of("APPROVE", "REJECT"), service.detail(id, ZHAOLIU).allowedActions(),
                "同一节点里还没处理的会签审批人照常可以处理");
        assertEquals("你已处理过该节点", assertThrows(IllegalArgumentException.class,
                () -> service.decide(id, "APPROVE", null, WANGWU)).getMessage(), "会签里同意过的人不能再来一次");
        assertEquals("你已处理过该节点", assertThrows(IllegalArgumentException.class,
                () -> service.decide(id, "APPROVE", null, ZHANGSAN)).getMessage(), "前面节点同意过的人也不能再点");

        service.decide(id, "APPROVE", null, ZHAOLIU);
        assertEquals(List.of("APPROVED", "APPROVED", "APPROVED"), statuses(round(id, 1)), "会签：全部同意才通过");
        assertEquals(IntakeRequestEntity.STATUS_APPROVED, status(id));
    }

    @Test
    void rejectRequiresAnOpinionAndNotifiesTheApplicant() {
        defaultFlow();
        Long id = create();
        String requestNo = service.detail(id, APPLICANT).requestNo();
        assertEquals("请填写驳回意见", assertThrows(IllegalArgumentException.class,
                () -> service.decide(id, "REJECT", "  ", ZHANGSAN)).getMessage());
        assertEquals("意见最长 1000 个字符", assertThrows(IllegalArgumentException.class,
                () -> service.decide(id, "REJECT", "字".repeat(1001), ZHANGSAN)).getMessage());
        assertEquals(IntakeRequestEntity.STATUS_APPROVING, status(id));

        service.decide(id, "REJECT", "方案文档缺字段说明", ZHANGSAN);
        IntakeRequestRoundResponse round = round(id, 1);
        assertEquals(List.of("REJECTED", "CANCELLED", "CANCELLED"), statuses(round), "有人驳回即整轮驳回");
        assertEquals(IntakeRequestRoundEntity.STATUS_REJECTED, round.status());
        assertNull(round.currentNodeSeq());
        assertNotNull(round.finishedAt());
        assertNotNull(round.nodes().get(1).finishedAt(), "没轮到的节点记了结束时间");
        assertEquals(IntakeRequestEntity.STATUS_REJECTED, status(id));
        assertEquals(IntakeRequestDecisionEntity.ACTION_REJECT, round.decisions().get(1).action());
        assertEquals("方案文档缺字段说明", round.decisions().get(1).opinion());

        assertEquals(1, notices(APPLICANT).size());
        NoticeRow toApplicant = notices(APPLICANT).get(0);
        assertEquals("INTAKE_REQUEST", toApplicant.type());
        assertEquals("需求单 " + requestNo + " 已被驳回", toApplicant.title());
        assertTrue(toApplicant.content().contains("方案文档缺字段说明"), "站内信内容带意见");
        assertTrue(toApplicant.content().contains("张三"), "站内信内容带驳回人");
        assertEquals("INTAKE_REQUEST:RESULT:" + id + ":1:" + APPLICANT, toApplicant.dedupeKey());
        assertEquals("/demands/my-requests?requestId=" + id, toApplicant.targetPath());
        assertEquals(List.of("RESUBMIT"), service.detail(id, APPLICANT).allowedActions());
        assertEquals(NOT_APPROVING, assertThrows(IllegalArgumentException.class,
                () -> service.decide(id, "APPROVE", null, DEV)).getMessage());
    }

    @Test
    void onlyCurrentNodeApproversCanDecide() {
        defaultFlow();
        Long id = create();
        assertEquals("请选择处理动作", assertThrows(IllegalArgumentException.class,
                () -> service.decide(id, " ", null, ZHANGSAN)).getMessage());
        assertEquals("处理动作只支持同意或驳回", assertThrows(IllegalArgumentException.class,
                () -> service.decide(id, "APPROVED", null, ZHANGSAN)).getMessage());
        assertEquals("只有当前节点的审批人才能处理", assertThrows(IllegalArgumentException.class,
                () -> service.decide(id, "APPROVE", null, STRANGER)).getMessage(), "不是审批人的人");
        assertEquals("只有当前节点的审批人才能处理", assertThrows(IllegalArgumentException.class,
                () -> service.decide(id, "APPROVE", null, APPLICANT)).getMessage(), "提出人不能审自己的单");
        assertEquals("只有当前节点的审批人才能处理", assertThrows(IllegalArgumentException.class,
                () -> service.decide(id, "APPROVE", null, WANGWU)).getMessage(), "后面节点的审批人还没轮到");
        assertEquals("需求单不存在", assertThrows(IllegalArgumentException.class,
                () -> service.decide(999999L, "APPROVE", null, ZHANGSAN)).getMessage());
        assertEquals(1, decisionCount(null), "没有落任何记录，只有提交那一条");

        // 整轮通过后再点：不再审批中。
        approveToTheEnd(id, 325L);
        assertEquals(NOT_APPROVING, assertThrows(IllegalArgumentException.class,
                () -> service.decide(id, "APPROVE", null, STRANGER)).getMessage());
        assertEquals("你已处理过该节点", assertThrows(IllegalArgumentException.class,
                () -> service.decide(id, "APPROVE", null, ZHANGSAN)).getMessage(), "同一个审批人重复同意：报「已处理」");
        assertEquals(List.of(), service.detail(id, ZHANGSAN).allowedActions());
        assertEquals(List.of(), service.detail(id, APPLICANT).allowedActions(), "已通过的单既不能撤回也不能重新提交");
        assertNull(service.detail(id, APPLICANT).currentNodeSeq());
    }

    @Test
    void concurrentApprovalsOnAnOrNodeLetExactlyOneThrough() throws Exception {
        defaultFlow();
        Long id = create();
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            CyclicBarrier start = new CyclicBarrier(2);
            Future<String> zhangsan = pool.submit(() -> tryApprove(id, ZHANGSAN, start));
            Future<String> lisi = pool.submit(() -> tryApprove(id, LISI, start));
            List<String> results = List.of(zhangsan.get(60, TimeUnit.SECONDS), lisi.get(60, TimeUnit.SECONDS));
            assertEquals(1, results.stream().filter("OK"::equals).count(), "只有一个成功：" + results);
            String failure = results.stream().filter(result -> !"OK".equals(result)).findFirst().orElseThrow();
            String winner = results.get(0).equals("OK") ? "张三" : "李四";
            assertEquals("该节点已由" + winner + "处理", failure);
            assertEquals(1, decisionCount("APPROVE"));
            assertEquals(List.of("APPROVED", "APPROVING", "WAITING"), statuses(round(id, 1)));
        } finally {
            pool.shutdownNow();
        }
    }

    // ---- 通过、收录 ----

    @Test
    void finalApprovalRecordsTheIntakeAndNotifiesTheApplicantAndTheDevOwner() {
        defaultFlow();
        Long id = service.create(Form.of(DEV_TYPE).build(), List.of(file("接口文档.pdf", 1, 2, 3)), APPLICANT).id();
        approveToTheEnd(id, 325L);

        IntakeRequestDetailResponse detail = service.detail(id, APPLICANT);
        assertEquals(IntakeRequestEntity.STATUS_APPROVED, detail.status());
        assertEquals(325L, detail.intakeId(), "intake_id 已回填");
        IntakeRequestRoundResponse round = detail.rounds().get(0);
        assertEquals(IntakeRequestRoundEntity.STATUS_APPROVED, round.status());
        assertNotNull(round.finishedAt());
        assertNull(round.currentNodeSeq());
        assertNull(detail.currentNodeName());
        assertEquals(5, round.decisions().size(), "提交加四个同意");
        assertTrue(round.decisions().stream().filter(decision -> !"SUBMIT".equals(decision.action()))
                .allMatch(decision -> decision.nodeSeq() != null && decision.nodeName() != null));
        assertEquals(List.of("石浩", "王五", "赵六"), round.decisions().subList(2, 5).stream()
                .map(decision -> decision.displayName()).toList());

        // 自动收录的入参就是需求单上校验过的内容；研发负责人是需求单的开发负责人，和谁点的同意无关。
        ArgumentCaptor<IntakeRequestSource> source = ArgumentCaptor.forClass(IntakeRequestSource.class);
        verify(intakeService).createFromRequest(source.capture());
        IntakeRequestSource captured = source.getValue();
        assertEquals(id, captured.requestId());
        assertEquals(detail.requestNo(), captured.requestNo());
        assertEquals(DEV_TYPE, captured.requirementType());
        assertEquals("先行通设备宝付对接", captured.title());
        assertEquals("接口文档见附件", captured.summary());
        assertEquals("测试子公司", captured.subsidiary());
        assertEquals(BL, captured.businessLineCode());
        assertEquals(DEV, captured.devOwnerUserName(), "关联需求的研发负责人是需求单的开发负责人");
        assertEquals(TESTER, captured.qualityOwnerUserName());
        assertEquals(APPLICANT, captured.applicantUserName());
        assertEquals("蔡锐", captured.applicantDisplayName());
        assertEquals(LocalDate.of(2026, 12, 25), captured.expectedDate());
        assertEquals("3 人天", captured.estimatedEffort());
        assertEquals("备注", captured.remark());
        assertNotNull(captured.submittedAt());

        assertEquals(1, notices(APPLICANT).size());
        NoticeRow toApplicant = notices(APPLICANT).get(0);
        assertEquals("需求单 " + detail.requestNo() + " 审批通过，已收录为需求", toApplicant.title());
        assertEquals("/demands/my-requests?requestId=" + id, toApplicant.targetPath());
        assertEquals("INTAKE_REQUEST:RESULT:" + id + ":1:" + APPLICANT, toApplicant.dedupeKey());
        // 研发负责人在节点 2 收到过待办，这里再多一条收录通知。
        assertEquals(2, notices(DEV).size());
        NoticeRow toDev = notices(DEV).get(1);
        assertEquals("新需求已收录，请开始澄清", toDev.title());
        assertEquals("/demands/list?intakeId=325", toDev.targetPath());
        assertEquals("INTAKE_REQUEST:RESULT:" + id + ":1:" + DEV, toDev.dedupeKey());
        assertEquals(1, notices(WANGWU).size(), "其他审批人只有节点 3 的待办，没有结果通知");
        assertEquals(1, notices(ZHAOLIU).size());
        assertEquals(0, notices(TESTER).size(), "质量负责人不是审批人，也不在通知名单里");
    }

    @Test
    void failedAutoIntakeRollsBackTheWholeApproval() {
        defaultFlow();
        Long id = create();
        when(intakeService.createFromRequest(any()))
                .thenThrow(new IllegalArgumentException("业务线已停用，无法收录，请联系管理员"));
        service.decide(id, "APPROVE", null, ZHANGSAN);
        service.decide(id, "APPROVE", null, DEV);
        service.decide(id, "APPROVE", null, WANGWU);

        assertEquals("业务线已停用，无法收录，请联系管理员", assertThrows(IllegalArgumentException.class,
                () -> service.decide(id, "APPROVE", null, ZHAOLIU)).getMessage(), "收录的异常原样向上抛");
        assertEquals(IntakeRequestEntity.STATUS_APPROVING, status(id), "需求单仍在审批中");
        assertEquals(List.of("APPROVED", "APPROVED", "APPROVING"), statuses(round(id, 1)), "他的「同意」不生效");
        assertEquals(3, decisionCount("APPROVE"));
        assertTrue(notices(APPLICANT).isEmpty(), "没有发出通过的通知");
        assertEquals(1, notices(DEV).size(), "也没有多出收录通知");

        // 管理员处理后再点一次就能过。前一个桩会抛异常，改桩只能用 doReturn：when(...) 里那次调用本身就会抛。
        IntakeDetailResponse recovered = intake(326L);
        doReturn(recovered).when(intakeService).createFromRequest(any());
        service.decide(id, "APPROVE", null, ZHAOLIU);
        assertEquals(IntakeRequestEntity.STATUS_APPROVED, status(id));
        assertEquals(326L, service.detail(id, APPLICANT).intakeId());
    }

    @Test
    void disablingTheFlowBlocksNewSubmissionsButNotRequestsInFlight() {
        defaultFlow();
        Long inFlight = create();
        Long toResubmit = create();
        service.decide(toResubmit, "REJECT", "重做", ZHANGSAN);

        flows.disable("DEVELOPMENT", ADMIN);

        approveToTheEnd(inFlight, 402L);
        assertEquals(IntakeRequestEntity.STATUS_APPROVED, status(inFlight), "在途的需求单照常走完");
        assertEquals(NO_FLOW, assertThrows(IllegalArgumentException.class, () -> create()).getMessage(), "停用后不能再提新单");
        assertEquals(NO_FLOW, assertThrows(IllegalArgumentException.class,
                () -> service.resubmit(toResubmit, Form.of(DEV_TYPE).build(), List.of(), null, APPLICANT)).getMessage());
        assertEquals(1, service.detail(toResubmit, APPLICANT).roundCount(), "重新提交失败不产生新轮次");
        assertEquals(IntakeRequestEntity.STATUS_REJECTED, status(toResubmit));
    }

    // ---- 撤回、重新提交 ----

    @Test
    void withdrawIsForTheApplicantOnlyWhileApproving() {
        defaultFlow();
        Long id = create();
        assertEquals("只有提出人能撤回需求单", assertThrows(IllegalArgumentException.class,
                () -> service.withdraw(id, ZHANGSAN)).getMessage(), "非提出人被拒");
        assertEquals("需求单不存在", assertThrows(IllegalArgumentException.class,
                () -> service.withdraw(999999L, APPLICANT)).getMessage());

        IntakeRequestDetailResponse withdrawn = service.withdraw(id, APPLICANT);
        assertEquals(IntakeRequestEntity.STATUS_WITHDRAWN, withdrawn.status());
        IntakeRequestRoundResponse round = withdrawn.rounds().get(0);
        assertEquals(IntakeRequestRoundEntity.STATUS_WITHDRAWN, round.status());
        assertEquals(List.of("CANCELLED", "CANCELLED", "CANCELLED"), statuses(round), "当前节点与未轮到的节点置为已取消");
        assertNotNull(round.nodes().get(0).finishedAt());
        assertEquals(List.of("SUBMIT", "WITHDRAW"), round.decisions().stream().map(decision -> decision.action()).toList());
        assertEquals(List.of("RESUBMIT"), withdrawn.allowedActions());
        assertEquals(0, service.page("pending", null, null, null, 1, 10, ZHANGSAN).total(), "撤回后从待我审批消失");
        assertEquals("该需求单不在审批中，不能撤回", assertThrows(IllegalArgumentException.class,
                () -> service.withdraw(id, APPLICANT)).getMessage(), "非审批中状态被拒");

        Long approved = create();
        approveToTheEnd(approved, 401L);
        assertEquals("该需求单不在审批中，不能撤回", assertThrows(IllegalArgumentException.class,
                () -> service.withdraw(approved, APPLICANT)).getMessage());
    }

    @Test
    void resubmitOpensRoundTwoKeepsRoundOneAndFollowsTheNewDevOwner() {
        defaultFlow();
        Long id = service.create(Form.of(DEV_TYPE).build(),
                List.of(file("保留.txt", 1), file("删除.txt", 2)), APPLICANT).id();
        Long keptId = attachment(id).get(0).getId();
        Long removedId = attachment(id).get(1).getId();
        assertEquals("该需求单正在审批中，不能重新提交", assertThrows(IllegalArgumentException.class,
                () -> service.resubmit(id, Form.of(DEV_TYPE).build(), List.of(), null, APPLICANT)).getMessage());
        assertEquals("只有提出人能重新提交需求单", assertThrows(IllegalArgumentException.class,
                () -> service.resubmit(id, Form.of(DEV_TYPE).build(), List.of(), null, ZHANGSAN)).getMessage());

        service.decide(id, "APPROVE", null, ZHANGSAN);
        service.decide(id, "REJECT", "方案文档缺字段说明", DEV);
        IntakeRequestRoundResponse roundOneBefore = round(id, 1);
        service.detail(id, APPLICANT);

        assertEquals("重新提交时不能修改需求类型", assertThrows(IllegalArgumentException.class,
                () -> service.resubmit(id, Form.of(OPS_TYPE).build(), List.of(keptId), null, APPLICANT)).getMessage());
        assertEquals("附件最多 6 个", assertThrows(IllegalArgumentException.class, () -> service.resubmit(id,
                Form.of(DEV_TYPE).build(), List.of(keptId, removedId), files(5), APPLICANT)).getMessage(), "保留的和新加的一起算");
        assertEquals(2, attachment(id).size(), "校验不过时旧附件不动");

        Long resubmitted = service.resubmit(id,
                Form.of(DEV_TYPE).title("改后的标题").summary("改后的简介").devOwner(OTHER_DEV).quality("").build(),
                List.of(keptId, 999999L), List.of(file("新增.txt", 3)), APPLICANT).id();
        assertEquals(id, resubmitted);

        IntakeRequestDetailResponse detail = service.detail(id, APPLICANT);
        assertEquals(IntakeRequestEntity.STATUS_APPROVING, detail.status());
        assertEquals(2, detail.roundCount(), "产生第 2 轮");
        assertEquals("改后的标题", detail.title(), "修改后的内容生效");
        assertEquals("改后的简介", detail.summary());
        assertEquals(OTHER_DEV, detail.devOwnerUserName());
        assertEquals(List.of("WITHDRAW"), detail.allowedActions());
        assertEquals(List.of("保留.txt", "新增.txt"), attachment(id).stream().map(AttachmentEntity::getFileName).toList(),
                "不在保留名单里的旧附件删掉，新文件存进来，不认识的 id 不算");

        assertEquals(2, detail.rounds().size(), "新的在前");
        IntakeRequestRoundResponse roundTwo = detail.rounds().get(0);
        IntakeRequestRoundResponse roundOne = detail.rounds().get(1);
        assertEquals(roundOneBefore, roundOne, "第 1 轮的节点与处理记录原样保留");
        assertEquals(2, roundTwo.roundNo());
        assertEquals(List.of("RESUBMIT"), roundTwo.decisions().stream().map(decision -> decision.action()).toList());
        assertEquals(List.of("APPROVING", "WAITING", "WAITING"), statuses(roundTwo), "新一轮从节点 1 重新走");
        assertEquals(List.of(DEV), userNames(roundOne.nodes().get(1).approvers()), "旧一轮的开发负责人不变");
        assertEquals(List.of(OTHER_DEV), userNames(roundTwo.nodes().get(1).approvers()),
                "新一轮的 DEV_OWNER 节点换成新的开发负责人");
        assertEquals(roundOne.flowId(), roundTwo.flowId(), "流程没改，两轮用同一个版本");

        assertTrue(notices(OTHER_DEV).isEmpty(), "还没轮到节点 2，新开发负责人暂时没有站内信");
        assertEquals(2, notices(ZHANGSAN).size());
        assertEquals("INTAKE_REQUEST:" + id + ":1:1:" + ZHANGSAN, notices(ZHANGSAN).get(0).dedupeKey());
        assertEquals("INTAKE_REQUEST:" + id + ":2:1:" + ZHANGSAN, notices(ZHANGSAN).get(1).dedupeKey(), "新一轮重新通知节点 1 的审批人");
        assertEquals(4, decisionCount(null), "第 1 轮的提交、同意、驳回都还在，加上新一轮的重新提交");

        // 流程改了版本之后重新提交：新一轮用新版本，旧一轮不变。
        flows.saveNodes("DEVELOPMENT", chain(fixed("业务负责人", ZHANGSAN), fixed("技术总监", WANGWU)), ADMIN);
        service.decide(id, "REJECT", "再改", ZHANGSAN);
        service.resubmit(id, Form.of(DEV_TYPE).build(), List.of(keptId), null, APPLICANT);
        IntakeRequestDetailResponse third = service.detail(id, APPLICANT);
        assertEquals(3, third.roundCount());
        assertEquals(2, third.rounds().get(0).nodes().size(), "新一轮用的是新版本的节点");
        assertNotEquals(roundOne.flowId(), third.rounds().get(0).flowId());
        assertEquals(roundOneBefore, third.rounds().get(2));
    }

    @Test
    void resubmitRefusesApprovedRequests() {
        defaultFlow();
        Long id = create();
        approveToTheEnd(id, 500L);
        assertEquals("已通过的需求单不能重新提交", assertThrows(IllegalArgumentException.class,
                () -> service.resubmit(id, Form.of(DEV_TYPE).build(), List.of(), null, APPLICANT)).getMessage());
    }

    // ---- 详情访问与附件 ----

    @Test
    void detailAndAttachmentAccessFollowTheRules() throws Exception {
        defaultFlow();
        Long id = service.create(Form.of(DEV_TYPE).build(), List.of(file("接口文档.pdf", 1, 2, 3)), APPLICANT).id();
        Long attachmentId = attachment(id).get(0).getId();
        Long other = service.create(Form.of(DEV_TYPE).build(), List.of(file("别人的.txt", 7)), APPLICANT).id();
        Long foreignAttachmentId = attachment(other).get(0).getId();

        assertEquals("无权查看该需求单", assertThrows(AccessDeniedException.class,
                () -> service.detail(id, STRANGER)).getMessage(), "其他人 403");
        assertEquals("无权查看该需求单", assertThrows(AccessDeniedException.class,
                () -> service.loadAttachment(id, attachmentId, STRANGER)).getMessage(), "附件下载同此规则");
        assertEquals(id, service.detail(id, WANGWU).id(), "任何一轮出现过的审批人可看，哪怕还没轮到他");

        assertEquals(List.of("APPROVE", "REJECT"), service.detail(id, ZHANGSAN).allowedActions(), "当前节点审批人可同意可驳回");
        assertEquals(id, service.detail(id, APPLICANT).id(), "提出人可看");
        assertEquals(id, service.detail(id, ADMIN).id(), "有需求查看权限的人可看");

        assertArrayEquals(new byte[]{1, 2, 3}, service.loadAttachment(id, attachmentId, APPLICANT).resource()
                .getInputStream().readAllBytes(), "提出人能下载自己的附件");
        assertNotNull(service.loadAttachment(id, attachmentId, ADMIN).resource());
        assertNotNull(service.loadAttachment(id, attachmentId, ZHANGSAN).resource(), "审批人也能下载");
        assertEquals("需求单附件不存在", assertThrows(IllegalArgumentException.class,
                () -> service.loadAttachment(id, foreignAttachmentId, APPLICANT)).getMessage(), "拿不到别的需求单的附件");
        assertEquals("需求单附件不存在", assertThrows(IllegalArgumentException.class,
                () -> service.loadAttachment(id, 999999L, APPLICANT)).getMessage());
        assertEquals("需求单不存在", assertThrows(IllegalArgumentException.class,
                () -> service.detail(999999L, APPLICANT)).getMessage());
    }

    @Test
    void progressReflectsTheLinkedIntakeOnlyAfterApproval() {
        defaultFlow();
        Long id = service.create(Form.of(DEV_TYPE).build(), List.of(file("接口文档.pdf", 1, 2, 3)), APPLICANT).id();
        assertNull(service.detail(id, APPLICANT).progress(), "未通过的不带");

        IntakeDetailResponse linked = intake(325L);
        when(intakeService.detail(325L)).thenReturn(linked);
        approveToTheEnd(id, 325L);
        IntakeRequestProgress progress = service.detail(id, APPLICANT).progress();
        assertNotNull(progress, "已通过的需求单详情带 progress");
        assertEquals("待评估", progress.demandStatus());
        assertEquals(DEV_TYPE, progress.requirementType());
        assertEquals("先行通设备宝付对接", progress.requirementName());
        assertEquals(DEV, progress.developmentOwnerUserName());
        assertEquals("石浩", progress.developmentOwnerName());
        assertEquals(TESTER, progress.testOwnerUserName());
        assertEquals("张红军", progress.testOwnerName());
        assertEquals("16h", progress.totalEstimatedEffort());
        assertEquals("12h", progress.actualEffort());
        assertEquals("2026-12-20", progress.developmentStartedDate());
        assertEquals("2026-12-23", progress.actualCompletedTime());
        assertNull(progress.releasedTime());
        // 研发进度是白名单字段，不带需求正文；详情里的附件也只是需求单自己的，不带需求的附件。
        assertEquals(List.of("demandStatus", "requirementType", "requirementName", "developmentOwnerUserName",
                        "developmentOwnerName", "testOwnerUserName", "testOwnerName", "totalEstimatedEffort", "actualEffort",
                        "developmentStartedDate", "actualCompletedTime", "releasedTime"),
                Arrays.stream(IntakeRequestProgress.class.getRecordComponents()).map(java.lang.reflect.RecordComponent::getName).toList());
        assertEquals(List.of("接口文档.pdf"), service.detail(id, APPLICANT).attachments().stream()
                .map(AttachmentResponse::fileName).toList(), "需求的附件没有带进来");

        // 需求读不到：进度为空，需求单照常能看。
        doThrow(new IllegalArgumentException("待整理记录不存在")).when(intakeService).detail(325L);
        assertNull(service.detail(id, APPLICANT).progress());
        doReturn(null).when(intakeService).detail(325L);
        assertNull(service.detail(id, APPLICANT).progress());
    }

    // ---- 附件、单号、通知 ----

    @Test
    void attachmentsAreLimitedToSixTwentyAndFiftyMegabytes() {
        defaultFlow();
        assertEquals("附件最多 6 个", assertThrows(IllegalArgumentException.class,
                () -> service.create(Form.of(DEV_TYPE).build(), files(7), APPLICANT)).getMessage());
        assertEquals("单个附件不能超过 20 MB", assertThrows(IllegalArgumentException.class,
                () -> service.create(Form.of(DEV_TYPE).build(),
                        List.of(sized("大文件.bin", 20L * 1024 * 1024 + 1)), APPLICANT)).getMessage());
        assertEquals("附件总大小不能超过 50 MB", assertThrows(IllegalArgumentException.class,
                () -> service.create(Form.of(DEV_TYPE).build(), List.of(
                        sized("甲.bin", 17L * 1024 * 1024), sized("乙.bin", 17L * 1024 * 1024),
                        sized("丙.bin", 17L * 1024 * 1024)), APPLICANT)).getMessage());
        assertWorkflowEmpty();
        assertEquals(6, service.create(Form.of(DEV_TYPE).build(), files(6), APPLICANT).attachments().size(), "6 个可以");
        assertEquals(3, service.create(Form.of(DEV_TYPE).build(), List.of(
                sized("甲.bin", 20L * 1024 * 1024), sized("乙.bin", 20L * 1024 * 1024),
                sized("丙.bin", 10L * 1024 * 1024), file("空.txt")), APPLICANT).attachments().size(),
                "合计恰好 50 MB 可以，空文件不计也不存");
    }

    @Test
    void requestNumbersAreSequentialPerMonthAndStopAt9999() {
        defaultFlow();
        String period = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMM"));
        assertEquals("XQ" + period + "0001", service.create(Form.of(DEV_TYPE).build(), null, APPLICANT).requestNo());
        Long second = create();
        assertEquals("XQ" + period + "0002", service.detail(second, APPLICANT).requestNo());

        requestMapper.updateSeq(period, 9999);
        assertEquals("本月需求单号已达上限，请联系管理员", assertThrows(IllegalArgumentException.class,
                () -> create()).getMessage());
        assertCount(jdbc, "pm_intake_request", 2);
    }

    @Test
    void notificationsAreSentOnlyAfterTheTransactionCommits() {
        defaultFlow();
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            service.create(Form.of(DEV_TYPE).build(), null, APPLICANT);
            assertEquals(0, count(jdbc, "sys_notification"), "提交前不发");
            status.setRollbackOnly();
        });
        assertWorkflowEmpty();
        assertCount(jdbc, "sys_notification", 0);
    }

    @Test
    void notificationFailuresDoNotBreakTheRequest() {
        defaultFlow();
        NotificationService broken = mock(NotificationService.class);
        doThrow(new IllegalStateException("库不可用")).when(broken)
                .createSystemNotification(any(), any(), any(), any(), any(), any(), any(), any());
        IntakeRequestService withBrokenNotifications = newService(broken);
        Long id = withBrokenNotifications.create(Form.of(DEV_TYPE).build(), null, APPLICANT).id();
        assertEquals(IntakeRequestEntity.STATUS_APPROVING, status(id));
        assertDoesNotThrow(() -> withBrokenNotifications.decide(id, "APPROVE", null, ZHANGSAN));
        assertEquals(2, service.detail(id, APPLICANT).currentNodeSeq(), "站内信发不出去，审批照常推进");
    }

    @Test
    void findRoundsByRequestIdsReturnsEveryRoundOfTheGivenRequests() {
        defaultFlow();
        Long first = create();
        Long second = create();
        service.decide(first, "REJECT", "重做", ZHANGSAN);
        service.resubmit(first, Form.of(DEV_TYPE).build(), List.of(), null, APPLICANT);
        assertTrue(requestMapper.findRoundsByRequestIds(List.of()).isEmpty());
        List<IntakeRequestRoundEntity> rounds = requestMapper.findRoundsByRequestIds(List.of(second, first));
        assertEquals(List.of(first, second), rounds.stream().map(IntakeRequestRoundEntity::getRequestId).distinct().toList());
        assertEquals(List.of(1, 2, 1), rounds.stream().map(IntakeRequestRoundEntity::getRoundNo).toList());
    }

    // ---- 造数与断言 ----

    private IntakeRequestService newService(NotificationService notifications) {
        return transactional(new IntakeRequestService(requestMapper, flows, userMapper, businessLines,
                new AttachmentService(attachmentMapper), attachmentMapper, notifications, permissions, intakeService,
                transactions));
    }

    /** 三个节点的研发流程：业务负责人（或签，张三、李四）→ 开发负责人确认（取这张单的开发负责人）→ 技术总监（会签，王五、赵六）。 */
    private void defaultFlow() {
        flows.saveNodes("DEVELOPMENT", chain(
                fixed("业务负责人", ZHANGSAN, LISI),
                new IntakeFlowSaveRequest.Node("开发负责人确认", "OR", "DEV_OWNER", List.of()),
                new IntakeFlowSaveRequest.Node("技术总监", "AND", "FIXED", List.of(WANGWU, ZHAOLIU))), ADMIN);
    }

    /** 走完三个节点；自动收录返回给定 ID 的需求。 */
    private void approveToTheEnd(Long id, long intakeId) {
        stubIntakeCreated(intakeId);
        for (String approver : List.of(ZHANGSAN, DEV, WANGWU, ZHAOLIU)) {
            service.decide(id, "APPROVE", null, approver);
        }
    }

    /** 让自动收录返回给定 ID 的需求。先把桩对象建好再打桩：thenReturn 的参数里不能再写 when(...)。 */
    private void stubIntakeCreated(long intakeId) {
        IntakeDetailResponse created = intake(intakeId);
        when(intakeService.createFromRequest(any())).thenReturn(created);
    }

    /** 两个线程各开自己的事务同时同意；返回 OK 或拒绝原因。 */
    private String tryApprove(Long id, String approver, CyclicBarrier start) throws Exception {
        start.await(20, TimeUnit.SECONDS);
        try {
            service.decide(id, "APPROVE", null, approver);
            return "OK";
        } catch (IllegalArgumentException ex) {
            return ex.getMessage();
        }
    }

    private Long create() {
        return service.create(Form.of(DEV_TYPE).build(), null, APPLICANT).id();
    }

    private void assertRejected(Form form, String message) {
        assertEquals(message, assertThrows(IllegalArgumentException.class,
                () -> service.create(form.build(), null, APPLICANT)).getMessage());
    }

    private void user(String userName, String displayName, String... codes) {
        userIds.put(userName, seedUser(userName, displayName, codes));
    }

    private static BusinessLineEntity line(String code, String name, boolean enabled) {
        BusinessLineEntity line = new BusinessLineEntity();
        line.setBusinessLineCode(code);
        line.setBusinessLineName(name);
        line.setEnabled(enabled);
        return line;
    }

    private static IntakeFlowSaveRequest chain(IntakeFlowSaveRequest.Node... nodes) {
        return new IntakeFlowSaveRequest(List.of(nodes));
    }

    private static IntakeFlowSaveRequest.Node fixed(String name, String... approvers) {
        return new IntakeFlowSaveRequest.Node(name, IntakeFlowNodeEntity.MODE_OR, IntakeFlowNodeEntity.SOURCE_FIXED,
                List.of(approvers));
    }

    /** 一个内容为这几个字节的附件；没给内容时是空文件。 */
    private static MockMultipartFile file(String name, int... content) {
        byte[] bytes = new byte[content.length];
        for (int i = 0; i < content.length; i++) {
            bytes[i] = (byte) content[i];
        }
        return new MockMultipartFile("files", name, "application/octet-stream", bytes);
    }

    private static List<MultipartFile> files(int count) {
        List<MultipartFile> files = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            files.add(file("文件" + i + ".txt", i));
        }
        return files;
    }

    /** 报一个大小的文件：只改 getSize，不真的分配几十兆。 */
    private static MultipartFile sized(String name, long size) {
        return new MockMultipartFile("files", name, "application/octet-stream", new byte[]{1}) {
            @Override
            public long getSize() {
                return size;
            }
        };
    }

    /** 一条关联需求的详情：只带过程信息和几个名称，另有一个属于需求的附件。 */
    private static IntakeDetailResponse intake(long id) {
        IntakeDetailResponse intake = mock(IntakeDetailResponse.class);
        when(intake.id()).thenReturn(id);
        when(intake.demandStatus()).thenReturn("待评估");
        when(intake.developmentOwnerUserName()).thenReturn(DEV);
        when(intake.testOwnerUserName()).thenReturn(TESTER);
        IntakeStructuredData structured = mock(IntakeStructuredData.class);
        when(structured.requirementType()).thenReturn(DEV_TYPE);
        when(structured.requirementName()).thenReturn("先行通设备宝付对接");
        when(intake.structuredData()).thenReturn(structured);
        when(intake.processInfo()).thenReturn(new IntakeProcessInfoResponse(new LinkedHashMap<>(Map.of(
                "totalEstimatedEffort", "16h", "actualEffort", "12h", "developmentStartedDate", "2026-12-20",
                "actualCompletedTime", "2026-12-23")), false));
        when(intake.attachments()).thenReturn(List.of(new AttachmentResponse(
                9001L, "附件", "需求的附件.pdf", "application/pdf", "/api/attachments/9001/download", true, null)));
        return intake;
    }

    private record NoticeRow(String type, String title, String content, String dedupeKey, String targetPath) {
    }

    private List<NoticeRow> notices(String recipient) {
        return jdbc.query("SELECT notification_type, title, content, dedupe_key, target_path FROM sys_notification"
                        + " WHERE recipient_user_name = ? ORDER BY id",
                (rs, index) -> new NoticeRow(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                        rs.getString(5)), recipient);
    }

    private static List<String> userNames(List<IntakeUserRef> refs) {
        return refs.stream().map(IntakeUserRef::userName).toList();
    }

    private IntakeRequestRoundResponse round(Long id, int roundNo) {
        return service.detail(id, APPLICANT).rounds().stream().filter(round -> round.roundNo() == roundNo)
                .findFirst().orElseThrow();
    }

    private static List<String> statuses(IntakeRequestRoundResponse round) {
        return round.nodes().stream().map(IntakeRequestNodeResponse::status).toList();
    }

    private List<AttachmentEntity> attachment(Long id) {
        return attachmentMapper.findByBiz(id, List.of(AttachmentService.INTAKE_REQUEST_ATTACHMENT));
    }

    private static List<Long> ids(IntakeRequestService.Page page) {
        return page.items().stream().map(IntakeRequestSummaryResponse::id).toList();
    }

    private String status(Long id) {
        return jdbc.queryForObject("SELECT status FROM pm_intake_request WHERE id = ?", String.class, id);
    }

    /** 处理记录条数；action 为空时数全部。 */
    private long decisionCount(String action) {
        return action == null
                ? jdbc.queryForObject("SELECT COUNT(*) FROM pm_intake_request_decision", Long.class)
                : jdbc.queryForObject("SELECT COUNT(*) FROM pm_intake_request_decision WHERE action = ?", Long.class, action);
    }

    private void assertWorkflowEmpty() {
        for (String table : List.of("pm_intake_request", "pm_intake_request_seq", "pm_intake_request_round",
                "pm_intake_request_node", "pm_intake_request_node_approver", "pm_intake_request_decision",
                "pm_attachment", "sys_notification")) {
            assertEquals(0, count(jdbc, table), table + " 不产生数据");
        }
    }

    /** 表单构造器：默认是一张合格的研发需求单，按需改字段。 */
    private static final class Form {
        private String type = DEV_TYPE;
        private String title = "先行通设备宝付对接";
        private String summary = "接口文档见附件";
        private String subsidiary = "测试子公司";
        private String businessLine = BL;
        private String devOwner = DEV;
        private String quality = TESTER;
        private LocalDate expectedDate = LocalDate.of(2026, 12, 25);
        private String effort = "3 人天";
        private Boolean etc;
        private String remark = "备注";

        static Form of(String type) {
            Form form = new Form();
            form.type = type;
            return form;
        }

        Form type(String value) { type = value; return this; }
        Form title(String value) { title = value; return this; }
        Form summary(String value) { summary = value; return this; }
        Form subsidiary(String value) { subsidiary = value; return this; }
        Form businessLine(String value) { businessLine = value; return this; }
        Form devOwner(String value) { devOwner = value; return this; }
        Form quality(String value) { quality = value; return this; }
        Form effort(String value) { effort = value; return this; }
        Form remark(String value) { remark = value; return this; }
        Form etc(Boolean value) { etc = value; return this; }

        IntakeRequestForm build() {
            return new IntakeRequestForm(type, title, summary, subsidiary, businessLine, devOwner, quality, expectedDate,
                    effort, etc, remark);
        }
    }

    /** 给服务套上真实的事务拦截器，让 @Transactional 在测试里也生效。 */
    @SuppressWarnings("unchecked")
    private <T> T transactional(T target) {
        TransactionInterceptor interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(transactions);
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        ProxyFactory factory = new ProxyFactory(target);
        factory.setProxyTargetClass(true);
        factory.addAdvice(interceptor);
        return (T) factory.getProxy();
    }
}
