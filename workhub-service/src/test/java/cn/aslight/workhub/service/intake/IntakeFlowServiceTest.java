package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.model.intake.IntakeFlowConfigResponse;
import cn.aslight.workhub.model.intake.IntakeFlowEntity;
import cn.aslight.workhub.model.intake.IntakeFlowNodeEntity;
import cn.aslight.workhub.model.intake.IntakeFlowSaveRequest;
import cn.aslight.workhub.model.intake.IntakeStageHandlerSaveRequest;
import cn.aslight.workhub.model.intake.IntakeUserRef;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** REQ-d4ba7da5 T-05：节点链的版本化与校验、阶段处理人的整表校验。跑真实的 Mapper SQL（H2）。 */
class IntakeFlowServiceTest extends IntakeRequestWorkflowTestBase {
    private static final String DEV = IntakeFlowEntity.TYPE_DEVELOPMENT;
    private static final String OPS = IntakeFlowEntity.TYPE_OPERATIONS;

    private IntakeFlowService service;

    @BeforeEach
    void setUpFlow() {
        service = transactional(new IntakeFlowService(flowMapper, userMapper));
        seedUser("shihao", "石浩");
        seedUser("wangwenlong", "王文龙");
        seedUser("zhanghongjun", "张红军");
        seedUser("disabled", "后来被停用的人");
        jdbc.update("UPDATE sys_user SET status = 'DISABLED' WHERE user_name = 'disabled'");
        seedUser("admin", "管理员", "intake:flow:manage");
    }

    @Test
    void savingACreatesANewEnabledVersionAndDisablesThePreviousOne() {
        assertCount(jdbc, "pm_intake_flow", 0);

        IntakeFlowConfigResponse first = service.saveNodes("DEVELOPMENT",
                chain(fixed("业务负责人", "shihao", "wangwenlong"), devOwner("开发负责人确认")), "admin");
        assertEquals(1, first.flow().version(), "第一次保存是第 1 版");
        assertTrue(first.flow().enabled());
        assertEquals("admin", first.flow().updatedBy());
        assertNotNull(first.flow().updatedAt());
        assertEquals(2, first.flow().nodes().size());
        assertEquals(List.of("shihao", "wangwenlong"), userNames(first.flow().nodes().get(0)));
        assertEquals("石浩", first.flow().nodes().get(0).approvers().get(0).displayName());

        IntakeFlowConfigResponse second = service.saveNodes("DEVELOPMENT", chain(fixed("业务负责人", "shihao")), "admin");
        assertEquals(2, second.flow().version(), "再保存产生第 2 版");
        assertTrue(second.flow().enabled());
        assertFalse(flowMapper.findById(first.flow().flowId()).getEnabled(), "旧版本 enabled=0");
        assertEquals(second.flow().flowId(), flowMapper.findEnabled(DEV).getId(), "启用的是新版本");
        assertEquals(1, enabledVersions(DEV), "同一种类型任何时刻最多一个启用版本");
        assertEquals(2, flowMapper.findMaxVersion(DEV));
        assertEquals(2, flowMapper.findLatest(DEV).getVersion(), "最新版本就是刚保存的这个");
        // 每个版本都有自己的节点，旧版本的节点原样保留。
        assertEquals(2, flowMapper.findNodes(first.flow().flowId()).size());
        assertEquals(1, flowMapper.findNodes(second.flow().flowId()).size());
    }

    @Test
    void listAllReturnsBothTypesWithLatestVersionNamesHandlersAndActions() {
        // 从未配置：flow 为 null，页面据此区分「从未配置」和「已停用」。
        List<IntakeFlowConfigResponse> empty = service.listAll();
        assertEquals(2, empty.size());
        assertEquals("DEVELOPMENT", empty.get(0).requirementTypeCode());
        assertEquals(DEV, empty.get(0).requirementType());
        assertNull(empty.get(0).flow());
        assertEquals("OPERATIONS", empty.get(1).requirementTypeCode());
        assertEquals(OPS, empty.get(1).requirementType());

        service.saveNodes("OPERATIONS", chain(fixed("业务负责人", "shihao", "wangwenlong"), devOwner("开发负责人确认")), "admin");
        // 保存之后才被停用的账号不在启用账号里，显示名退回账号本身。
        jdbc.update("UPDATE sys_user SET status = 'DISABLED' WHERE user_name = 'wangwenlong'");

        List<IntakeFlowConfigResponse> configs = service.listAll();
        IntakeFlowConfigResponse operations = configs.get(1);
        assertEquals("OPERATIONS", operations.requirementTypeCode());
        assertEquals(OPS, operations.requirementType());
        assertEquals(1, operations.flow().version());
        assertTrue(operations.flow().enabled());
        assertEquals(2, operations.flow().nodes().size());
        IntakeFlowConfigResponse.Node fixed = operations.flow().nodes().get(0);
        assertEquals(1, fixed.seq());
        assertEquals("石浩", fixed.approvers().get(0).displayName());
        assertEquals("wangwenlong", fixed.approvers().get(1).displayName(), "查不到显示名时用账号本身");
        IntakeFlowConfigResponse.Node devOwner = operations.flow().nodes().get(1);
        assertEquals("DEV_OWNER", devOwner.approverSource());
        assertEquals("OR", devOwner.approveMode());
        assertTrue(devOwner.approvers().isEmpty());
        assertNull(configs.get(0).flow(), "另一种类型没配置过");

        // 阶段处理人与阶段动作按类型各自列出，默认值来自迁移。
        assertEquals(10, operations.handlers().size());
        assertEquals(13, configs.get(0).handlers().size());
        IntakeFlowConfigResponse.Handler startClarification = operations.handlers().stream()
                .filter(handler -> "START_CLARIFICATION".equals(handler.actionCode())).findFirst().orElseThrow();
        assertEquals("开始澄清", startClarification.actionName());
        assertEquals("DEV_OWNER", startClarification.handlerRole());
        assertEquals("研发负责人", startClarification.handlerRoleName());
        assertEquals(List.of("CONFIRM_RECORDED", "START_CLARIFICATION", "CONFIRM_CLARIFICATION", "START_PROCESSING",
                        "SUBMIT_ACCEPTANCE", "CONFIRM_ACCEPTANCE", "CLOSE_REQUIREMENT", "ROLLBACK_STAGE", "PAUSE", "RESUME"),
                operations.actions().stream().map(IntakeFlowConfigResponse.ActionOption::actionCode).toList());
        assertEquals("测试通过", configs.get(0).actions().stream()
                .filter(action -> "PASS_TESTING".equals(action.actionCode())).findFirst().orElseThrow().actionName());
    }

    @Test
    void approverOptionsAreAllActiveAccounts() {
        assertEquals(List.of("admin", "shihao", "wangwenlong", "zhanghongjun"), userNames(service.approverOptions()),
                "全部启用账号，按账号名排序，停用的不算");
        assertEquals("石浩", service.approverOptions().get(1).displayName());
    }

    @Test
    void chainSizeIsChecked() {
        assertRejected("DEVELOPMENT", new IntakeFlowSaveRequest(List.of()), "至少配置一个审批节点");
        assertRejected("DEVELOPMENT", null, "至少配置一个审批节点");

        List<IntakeFlowSaveRequest.Node> nodes = new ArrayList<>();
        for (int i = 1; i <= 21; i++) {
            nodes.add(fixed("节点" + i, "shihao"));
        }
        assertRejected("DEVELOPMENT", chain(nodes.toArray(IntakeFlowSaveRequest.Node[]::new)), "审批节点最多 20 个");

        assertEquals(20, service.saveNodes("DEVELOPMENT",
                chain(nodes.subList(0, 20).toArray(IntakeFlowSaveRequest.Node[]::new)), "admin").flow().nodes().size());
    }

    @Test
    void fixedNodesNeedBetweenOneAndFiftyActiveApprovers() {
        assertRejected("DEVELOPMENT", chain(fixed("业务负责人")), "节点「业务负责人」至少配置一个审批人");
        assertRejected("DEVELOPMENT", chain(new IntakeFlowSaveRequest.Node("业务负责人", "OR", "FIXED", List.of("  ", ""))),
                "节点「业务负责人」至少配置一个审批人");
        assertRejected("DEVELOPMENT", chain(fixed("业务负责人", "disabled")), "节点「业务负责人」的审批人「disabled」不是启用账号");
        assertRejected("DEVELOPMENT", chain(fixed("业务负责人", "shihao", "nobody")), "节点「业务负责人」的审批人「nobody」不是启用账号");

        List<String> approvers = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            String userName = "user" + i;
            seedUser(userName, "用户" + i);
            approvers.add(userName);
        }
        List<String> fiftyOne = new ArrayList<>(approvers);
        fiftyOne.add("shihao");
        assertRejected("DEVELOPMENT", chain(fixed("业务负责人", fiftyOne)), "节点「业务负责人」的审批人最多 50 个");
        assertEquals(50, userNames(service.saveNodes("DEVELOPMENT", chain(fixed("业务负责人", approvers)), "admin")
                .flow().nodes().get(0)).size());
        // 重复提交的同一个审批人按一个算，不去撞唯一键。
        assertEquals(List.of("shihao"), userNames(service.saveNodes("DEVELOPMENT",
                chain(fixed("业务负责人", " shihao ", "shihao")), "admin").flow().nodes().get(0)));
    }

    @Test
    void devOwnerNodesAreLimitedToOneAndMustBeOrSign() {
        assertRejected("DEVELOPMENT", chain(devOwner("开发负责人确认"), devOwner("再确认")),
                "只能有一个节点的审批人取这张单的开发负责人");
        assertRejected("DEVELOPMENT", chain(new IntakeFlowSaveRequest.Node("开发负责人确认", "AND", "DEV_OWNER", List.of())),
                "审批人取这张单的开发负责人的节点只能是或签");
    }

    @Test
    void nodeNamesAreRequiredLimitedAndUnique() {
        assertRejected("DEVELOPMENT", chain(fixed("   ", "shihao")), "节点名不能为空");
        assertRejected("DEVELOPMENT", chain(fixed("名".repeat(65), "shihao")), "节点名最长 64 个字符");
        assertEquals(64, service.saveNodes("DEVELOPMENT", chain(fixed("名".repeat(64), "shihao")), "admin")
                .flow().nodes().get(0).name().length());
        assertRejected("DEVELOPMENT", chain(fixed("业务负责人", "shihao"), fixed(" 业务负责人 ", "shihao")),
                "节点名「业务负责人」重复");
    }

    @Test
    void approveModeAndApproverSourceMustBeKnownValues() {
        assertRejected("DEVELOPMENT", chain(new IntakeFlowSaveRequest.Node("业务负责人", " ", "FIXED", List.of("shihao"))),
                "请选择审批方式");
        assertRejected("DEVELOPMENT", chain(new IntakeFlowSaveRequest.Node("业务负责人", "VOTE", "FIXED", List.of("shihao"))),
                "审批方式只支持或签（OR）或会签（AND）");
        assertRejected("DEVELOPMENT", chain(new IntakeFlowSaveRequest.Node("业务负责人", "OR", null, List.of("shihao"))),
                "请选择审批人来源");
        assertRejected("DEVELOPMENT", chain(new IntakeFlowSaveRequest.Node("业务负责人", "OR", "TEST_OWNER", List.of("shihao"))),
                "审批人来源只支持固定成员（FIXED）或这张单的开发负责人（DEV_OWNER）");
        assertEquals("AND", service.saveNodes("DEVELOPMENT",
                chain(new IntakeFlowSaveRequest.Node("业务负责人", "AND", "FIXED", List.of("shihao", "zhanghongjun"))), "admin")
                .flow().nodes().get(0).approveMode());
    }

    @Test
    void failedValidationLeavesNoHalfVersion() {
        assertRejected("DEVELOPMENT", chain(fixed("业务负责人", "shihao"), devOwner("确认"), devOwner("再确认")),
                "只能有一个节点的审批人取这张单的开发负责人");
        assertCount(jdbc, "pm_intake_flow", 0);
        assertCount(jdbc, "pm_intake_flow_node", 0);
        assertCount(jdbc, "pm_intake_flow_node_approver", 0);
    }

    @Test
    void devOwnerNodeStoresNoApproverRowsAndReadsBackWithItsSource() {
        IntakeFlowConfigResponse config = service.saveNodes("DEVELOPMENT",
                chain(devOwner("开发负责人确认"), fixed("技术总监", "shihao")), "admin");
        assertCount(jdbc, "pm_intake_flow_node", 2);
        assertCount(jdbc, "pm_intake_flow_node_approver", 1);
        IntakeFlowConfigResponse.Node devOwner = config.flow().nodes().get(0);
        assertEquals("DEV_OWNER", devOwner.approverSource());
        assertTrue(devOwner.approvers().isEmpty());

        IntakeFlowService.EnabledFlow enabled = service.findEnabledFlow(DEV);
        assertEquals(config.flow().flowId(), enabled.flowId());
        assertEquals(DEV, enabled.requirementType());
        assertEquals(1, enabled.version());
        assertEquals(2, enabled.nodes().size());
        assertEquals("DEV_OWNER", enabled.nodes().get(0).approverSource(), "读回时 approverSource 正确");
        assertTrue(enabled.nodes().get(0).approvers().isEmpty());
        assertEquals(List.of("shihao"), enabled.nodes().get(1).approvers());
    }

    @Test
    void disablingRemovesTheEnabledFlowButKeepsTheLatestVersion() {
        assertEquals("该需求类型尚未配置启用的审批流程",
                assertThrows(IllegalArgumentException.class, () -> service.disable("DEVELOPMENT", "admin")).getMessage());
        assertNull(service.findEnabledFlow(DEV));

        service.saveNodes("OPERATIONS", chain(fixed("运维负责人", "shihao")), "admin");
        IntakeFlowConfigResponse saved = service.saveNodes("DEVELOPMENT", chain(fixed("业务负责人", "shihao")), "admin");
        IntakeFlowConfigResponse disabled = service.disable("DEVELOPMENT", "admin");
        assertFalse(disabled.flow().enabled(), "停用后最新版本 enabled=false");
        assertEquals(saved.flow().flowId(), disabled.flow().flowId(), "版本还在，只是停用");
        assertNull(service.findEnabledFlow(DEV), "停用后，该类型读不到启用流程");
        assertNotNull(flowMapper.findLatest(DEV), "最新版本留着，页面据此区分「已停用」和「从未配置」");
        assertNotNull(flowMapper.findEnabled(OPS), "停用一种类型不影响另一种");
        assertEquals("该需求类型尚未配置启用的审批流程",
                assertThrows(IllegalArgumentException.class, () -> service.disable("DEVELOPMENT", "admin")).getMessage());
        assertFalse(service.listAll().get(0).flow().enabled());
    }

    @Test
    void stageHandlersMustCoverExactlyTheActionsOfTheType() {
        List<String> actions = IntakeStageHandlerService.actionsOf(DEV);
        assertEquals(13, actions.size());
        assertCount(jdbc, "pm_intake_stage_handler", 23);
        List<IntakeStageHandlerSaveRequest.Item> all = actions.stream().map(action -> item(action, "ANY")).toList();

        List<IntakeStageHandlerSaveRequest.Item> missingTwo = new ArrayList<>(all.subList(2, all.size()));
        assertHandlersRejected("DEVELOPMENT", new IntakeStageHandlerSaveRequest(missingTwo),
                "阶段处理人缺少动作：" + actions.get(0) + "、" + actions.get(1));
        // 研发需求没有「确认收录」，这是运维才有的动作。
        List<IntakeStageHandlerSaveRequest.Item> withExtra = new ArrayList<>(all);
        withExtra.add(item("CONFIRM_RECORDED", "ANY"));
        assertHandlersRejected("DEVELOPMENT", new IntakeStageHandlerSaveRequest(withExtra),
                "阶段处理人含该类型没有的动作：CONFIRM_RECORDED");
        // 动作码写错时少的、多的都有，先报少的。
        List<IntakeStageHandlerSaveRequest.Item> typo = new ArrayList<>(all);
        typo.set(0, item("START_CLARIFICATIO", "ANY"));
        assertHandlersRejected("DEVELOPMENT", new IntakeStageHandlerSaveRequest(typo),
                "阶段处理人缺少动作：START_CLARIFICATION");

        List<IntakeStageHandlerSaveRequest.Item> badRole = actions.stream()
                .map(action -> item(action, "PASS_TESTING".equals(action) ? "BOSS" : "ANY")).toList();
        assertHandlersRejected("DEVELOPMENT", new IntakeStageHandlerSaveRequest(badRole),
                "处理人角色只支持 需求提出人、研发负责人、测试负责人、任何有权限的人");
        List<IntakeStageHandlerSaveRequest.Item> blankRole = actions.stream()
                .map(action -> item(action, "CLOSE_REQUIREMENT".equals(action) ? " " : "ANY")).toList();
        assertHandlersRejected("DEVELOPMENT", new IntakeStageHandlerSaveRequest(blankRole), "请选择处理人");
        List<IntakeStageHandlerSaveRequest.Item> blankAction = new ArrayList<>(all);
        blankAction.set(3, item("  ", "ANY"));
        assertHandlersRejected("DEVELOPMENT", new IntakeStageHandlerSaveRequest(blankAction), "动作码不能为空");
        List<IntakeStageHandlerSaveRequest.Item> duplicated = new ArrayList<>(all);
        duplicated.add(item("START_CLARIFICATION", "ANY"));
        assertHandlersRejected("DEVELOPMENT", new IntakeStageHandlerSaveRequest(duplicated),
                "阶段处理人里动作「START_CLARIFICATION」重复");
        assertHandlersRejected("DEVELOPMENT", new IntakeStageHandlerSaveRequest(List.of()), "阶段处理人不能为空");
        assertHandlersRejected("DEVELOPMENT", null, "阶段处理人不能为空");
        // 校验不过时默认行一行没动。
        assertEquals(13, systemRows(DEV));

        List<IntakeStageHandlerSaveRequest.Item> changed = actions.stream()
                .map(action -> item(action, "PASS_TESTING".equals(action) ? "TEST_OWNER"
                        : "CONFIRM_ACCEPTANCE".equals(action) ? "APPLICANT" : "ANY")).toList();
        IntakeFlowConfigResponse config = service.saveStageHandlers("DEVELOPMENT",
                new IntakeStageHandlerSaveRequest(changed), "admin");
        assertEquals(13, config.handlers().size());
        assertCount(jdbc, "pm_intake_stage_handler", 23);
        assertEquals(0, systemRows(DEV), "整表替换：旧的默认行全部换掉");
        assertEquals(13, jdbc.queryForObject(
                "SELECT COUNT(*) FROM pm_intake_stage_handler WHERE requirement_type = ? AND updated_by = 'admin'",
                Long.class, DEV));
        IntakeFlowConfigResponse.Handler passTesting = config.handlers().stream()
                .filter(handler -> "PASS_TESTING".equals(handler.actionCode())).findFirst().orElseThrow();
        assertEquals("TEST_OWNER", passTesting.handlerRole());
        assertEquals("测试负责人", passTesting.handlerRoleName());
        assertEquals("admin", passTesting.updatedBy());
        IntakeFlowConfigResponse.Handler acceptance = config.handlers().stream()
                .filter(handler -> "CONFIRM_ACCEPTANCE".equals(handler.actionCode())).findFirst().orElseThrow();
        assertEquals("APPLICANT", acceptance.handlerRole());
        assertEquals("需求提出人", acceptance.handlerRoleName());
        assertEquals(10, systemRows(OPS), "运维的默认行不受影响");
    }

    @Test
    void typeCodeMustBeOneOfTheTwo() {
        assertEquals("需求类型不支持：xxx",
                assertThrows(IllegalArgumentException.class,
                        () -> service.saveNodes("xxx", chain(fixed("节点", "shihao")), "admin")).getMessage());
        assertEquals("需求类型不支持：",
                assertThrows(IllegalArgumentException.class, () -> service.disable(" ", "admin")).getMessage());
        assertEquals("需求类型不支持：研发需求",
                assertThrows(IllegalArgumentException.class, () -> service.saveStageHandlers("研发需求",
                        new IntakeStageHandlerSaveRequest(List.of()), "admin")).getMessage());
        assertEquals(OPS, IntakeFlowService.typeNameOf("OPERATIONS"));
        assertEquals(DEV, IntakeFlowService.typeNameOf(IntakeFlowService.CODE_DEVELOPMENT));
        assertEquals("DEVELOPMENT", IntakeFlowService.codeOf(DEV));
        assertEquals("OPERATIONS", IntakeFlowService.codeOf(OPS));
        assertNull(IntakeFlowService.typeNameOf("development"), "类型码区分大小写");
        assertNull(IntakeFlowService.codeOf("别的东西"));

        assertEquals("用户不能为空", assertThrows(IllegalArgumentException.class,
                () -> service.saveNodes("DEVELOPMENT", chain(fixed("节点", "shihao")), " ")).getMessage());
        assertCount(jdbc, "pm_intake_flow", 0);
    }

    // ---- 造数与断言 ----

    private static IntakeFlowSaveRequest chain(IntakeFlowSaveRequest.Node... nodes) {
        return new IntakeFlowSaveRequest(List.of(nodes));
    }

    private static IntakeFlowSaveRequest.Node fixed(String name, List<String> approvers) {
        return new IntakeFlowSaveRequest.Node(name, IntakeFlowNodeEntity.MODE_OR, IntakeFlowNodeEntity.SOURCE_FIXED, approvers);
    }

    private static IntakeFlowSaveRequest.Node fixed(String name, String... approvers) {
        return fixed(name, List.of(approvers));
    }

    private static IntakeFlowSaveRequest.Node devOwner(String name) {
        return new IntakeFlowSaveRequest.Node(name, IntakeFlowNodeEntity.MODE_OR, IntakeFlowNodeEntity.SOURCE_DEV_OWNER,
                List.of());
    }

    private static IntakeStageHandlerSaveRequest.Item item(String action, String role) {
        return new IntakeStageHandlerSaveRequest.Item(action, role);
    }

    private static List<String> userNames(List<IntakeUserRef> refs) {
        return refs.stream().map(IntakeUserRef::userName).toList();
    }

    private static List<String> userNames(IntakeFlowConfigResponse.Node node) {
        return userNames(node.approvers());
    }

    private void assertRejected(String typeCode, IntakeFlowSaveRequest chain, String message) {
        long before = count(jdbc, "pm_intake_flow");
        assertEquals(message, assertThrows(IllegalArgumentException.class,
                () -> service.saveNodes(typeCode, chain, "admin")).getMessage());
        assertEquals(before, count(jdbc, "pm_intake_flow"), "校验不过不产生新版本");
    }

    private void assertHandlersRejected(String typeCode, IntakeStageHandlerSaveRequest request, String message) {
        assertEquals(message, assertThrows(IllegalArgumentException.class,
                () -> service.saveStageHandlers(typeCode, request, "admin")).getMessage());
    }

    private long enabledVersions(String type) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM pm_intake_flow WHERE requirement_type = ? AND enabled = 1",
                Long.class, type);
    }

    private long systemRows(String type) {
        return jdbc.queryForObject(
                "SELECT COUNT(*) FROM pm_intake_stage_handler WHERE requirement_type = ? AND updated_by = 'system'",
                Long.class, type);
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
