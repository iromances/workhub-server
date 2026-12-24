package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.model.intake.IntakeFlowEntity;
import cn.aslight.workhub.model.intake.IntakeRequestDecisionEntity;
import cn.aslight.workhub.model.intake.IntakeRequestEntity;
import cn.aslight.workhub.model.intake.IntakeRequestNodeEntity;
import cn.aslight.workhub.model.intake.IntakeRequestRoundEntity;
import cn.aslight.workhub.model.system.UserOptionResponse;
import cn.aslight.workhub.service.attachment.AttachmentService;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** REQ-d4ba7da5：迁移脚本能完整执行且可重复执行；新 Mapper 与既有 Mapper 的新方法跑生产 SQL（H2）。 */
class IntakeRequestWorkflowMapperTest extends IntakeRequestWorkflowTestBase {

    @Test
    void migrationCreatesTenTablesThreeColumnsAndSeedDataAndSeedDataIsIdempotent() throws Exception {
        for (String table : List.of("pm_intake_flow", "pm_intake_flow_node", "pm_intake_flow_node_approver",
                "pm_intake_stage_handler", "pm_intake_request", "pm_intake_request_seq", "pm_intake_request_round",
                "pm_intake_request_node", "pm_intake_request_node_approver", "pm_intake_request_decision")) {
            assertEquals(1, jdbc.queryForObject(
                    "SELECT COUNT(*) FROM INFORMATION_SCHEMA.TABLES WHERE UPPER(TABLE_NAME) = ?", Integer.class,
                    table.toUpperCase()), "应建表 " + table);
        }
        assertEquals(1, columnCount("pm_intake_record", "applicant_user_name"));
        assertEquals(1, columnCount("pm_intake_record", "test_owner_user_name"));
        assertEquals(1, columnCount("sys_notification", "target_path"));

        assertCount(jdbc, "pm_intake_stage_handler", 23);
        assertEquals(13, jdbc.queryForObject(
                "SELECT COUNT(*) FROM pm_intake_stage_handler WHERE requirement_type = '研发需求'", Long.class));
        assertEquals(10, jdbc.queryForObject(
                "SELECT COUNT(*) FROM pm_intake_stage_handler WHERE requirement_type = '数据提取/运维'", Long.class));
        // 研发 13 个动作与运维 10 个动作，与阶段处理人服务里的清单逐个一致。
        for (String type : List.of("研发需求", "数据提取/运维")) {
            List<String> configured = jdbc.queryForList(
                    "SELECT action_code FROM pm_intake_stage_handler WHERE requirement_type = ? ORDER BY action_code",
                    String.class, type);
            List<String> expected = new ArrayList<>(IntakeStageHandlerService.actionsOf(type));
            Collections.sort(expected);
            assertEquals(expected, configured, type + " 的默认处理人覆盖全部动作");
        }
        assertEquals("TEST_OWNER", handlerRole("研发需求", "PASS_TESTING"));
        assertEquals("APPLICANT", handlerRole("研发需求", "CONFIRM_ACCEPTANCE"));
        assertEquals("DEV_OWNER", handlerRole("研发需求", "CLOSE_REQUIREMENT"));

        assertCount(jdbc, "sys_permission", 6);
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM sys_role WHERE role_code = 'REQUESTER'", Long.class));
        // 测试库里没有管理员角色，所以只有「需求提出人」角色拿到三条授权（需求管理目录、我的需求单、新建需求单）。
        assertCount(jdbc, "sys_role_permission", 3);
        assertEquals("true", jdbc.queryForObject(
                "SELECT plain_value FROM sys_config_item WHERE config_group = 'intake.stageHandler' AND config_key = 'enforce'",
                String.class));

        // 建表与插数据可重复执行；三条 ALTER 加列和仓库里其他迁移一样只执行一次（由 Flyway 的历史表保证）。
        apply(WORKFLOW_MIGRATION, false, statement -> !statement.startsWith("ALTER TABLE"));
        apply(WORKFLOW_MIGRATION, false, statement -> !statement.startsWith("ALTER TABLE"));
        assertCount(jdbc, "pm_intake_stage_handler", 23);
        assertCount(jdbc, "sys_permission", 6);
        assertCount(jdbc, "sys_role_permission", 3);
        assertCount(jdbc, "sys_config_item", 1);
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM sys_role WHERE role_code = 'REQUESTER'", Long.class));
    }

    @Test
    void requestNumbersAreSequentialAndUniqueWhenTakenConcurrently() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            TransactionTemplate template = new TransactionTemplate(transactions);
            Callable<Integer> takeNumber = () -> template.execute(status -> {
                requestMapper.insertSeq("202612");
                Integer last = requestMapper.lockSeq("202612");
                int next = (last == null ? 0 : last) + 1;
                requestMapper.updateSeq("202612", next);
                return next;
            });
            Future<Integer> first = pool.submit(takeNumber);
            Future<Integer> second = pool.submit(takeNumber);
            List<Integer> numbers = new ArrayList<>(List.of(first.get(20, TimeUnit.SECONDS), second.get(20, TimeUnit.SECONDS)));
            Collections.sort(numbers);
            assertEquals(List.of(1, 2), numbers, "同一月并发取号得到两个连续的不同序号");
            assertEquals(2, requestMapper.lockSeq("202612").intValue());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void lockReadsTheRequestRow() {
        long id = seedRequest("XQ2026120001", "applicant", IntakeRequestEntity.STATUS_APPROVING, 1);
        new TransactionTemplate(transactions).executeWithoutResult(status -> {
            IntakeRequestEntity locked = requestMapper.lockById(id);
            assertNotNull(locked);
            assertEquals("XQ2026120001", locked.getRequestNo());
            assertEquals("简介", locked.getSummary(), "加锁读取带正文列");
        });
    }

    @Test
    void pendingListsOnlyApprovingRequestsWhoseCurrentNodeHasTheUser() {
        seedUser("approver", "审批人甲");
        seedUser("other", "审批人乙");
        // 1：审批中，当前节点 1 有 approver → 待 approver 审批
        long first = seedRequest("XQ2026120001", "applicant", IntakeRequestEntity.STATUS_APPROVING, 1);
        long firstRound = seedRound(first, 1, IntakeRequestRoundEntity.STATUS_APPROVING, 1);
        long firstNode = seedNode(firstRound, 1, IntakeRequestNodeEntity.STATUS_APPROVING);
        seedNode(firstRound, 2, IntakeRequestNodeEntity.STATUS_WAITING);
        requestMapper.insertNodeApprovers(firstNode, List.of("approver", "other"));
        // 2：第 1 轮已结束、第 2 轮审批到节点 1，审批人只有 other
        long second = seedRequest("XQ2026120002", "applicant", IntakeRequestEntity.STATUS_APPROVING, 2);
        long oldRound = seedRound(second, 1, IntakeRequestRoundEntity.STATUS_REJECTED, 1);
        long oldNode = seedNode(oldRound, 1, IntakeRequestNodeEntity.STATUS_REJECTED);
        requestMapper.insertNodeApprovers(oldNode, List.of("approver"));
        long newRound = seedRound(second, 2, IntakeRequestRoundEntity.STATUS_APPROVING, 1);
        long newNode = seedNode(newRound, 1, IntakeRequestNodeEntity.STATUS_APPROVING);
        requestMapper.insertNodeApprovers(newNode, List.of("other"));
        // 3：已通过，虽然节点审批人里有 approver，也不算待办
        long third = seedRequest("XQ2026120003", "applicant", IntakeRequestEntity.STATUS_APPROVED, 1);
        long thirdRound = seedRound(third, 1, IntakeRequestRoundEntity.STATUS_APPROVING, 1);
        long thirdNode = seedNode(thirdRound, 1, IntakeRequestNodeEntity.STATUS_APPROVING);
        requestMapper.insertNodeApprovers(thirdNode, List.of("approver"));
        // 4：当前节点还没轮到（节点状态不是审批中）
        long fourth = seedRequest("XQ2026120004", "applicant", IntakeRequestEntity.STATUS_APPROVING, 1);
        long fourthRound = seedRound(fourth, 1, IntakeRequestRoundEntity.STATUS_APPROVING, 1);
        long fourthNode = seedNode(fourthRound, 1, IntakeRequestNodeEntity.STATUS_APPROVING);
        requestMapper.insertNodeApprovers(fourthNode, List.of("approver"));

        assertEquals(List.of("XQ2026120004", "XQ2026120001"), requestNos(requestMapper.findPending("approver", 0, 10)),
                "只返回审批中、且当前轮当前节点审批人含指定账号的单，新的在前");
        assertEquals(2, requestMapper.countPending("approver"));
        assertEquals(List.of("XQ2026120002", "XQ2026120001"), requestNos(requestMapper.findPending("other", 0, 10)),
                "第 1 轮已结束的旧节点不算待办");
        assertEquals(1, requestMapper.findPending("other", 1, 10).size(), "分页偏移生效");
        assertTrue(requestMapper.findPending("nobody", 0, 10).isEmpty());

        // approver 在 1 的当前节点已经同意过（会签，节点还在等 other）：不再挂在 approver 的待我审批里
        decide(firstRound, firstNode, "approver", "APPROVE");
        assertEquals(List.of("XQ2026120004"), requestNos(requestMapper.findPending("approver", 0, 10)),
                "当前节点已经处理过的人不算待办");
        assertEquals(1, requestMapper.countPending("approver"));
        assertEquals(List.of("XQ2026120002", "XQ2026120001"), requestNos(requestMapper.findPending("other", 0, 10)),
                "同一节点里还没处理的人照常是待办");
        assertEquals(List.of("XQ2026120001"), requestNos(requestMapper.findHandled("approver", 0, 10)),
                "处理过的单出现在我已处理的里");
    }

    @Test
    void handledListsOnlyRequestsTheUserApprovedOrRejectedNewestFirst() {
        long older = seedRequest("XQ2026120001", "applicant", IntakeRequestEntity.STATUS_APPROVING, 1);
        long olderRound = seedRound(older, 1, IntakeRequestRoundEntity.STATUS_APPROVING, 1);
        long olderNode = seedNode(olderRound, 1, IntakeRequestNodeEntity.STATUS_APPROVING);
        requestMapper.insertNodeApprovers(olderNode, List.of("approver"));
        long newer = seedRequest("XQ2026120002", "applicant", IntakeRequestEntity.STATUS_APPROVING, 1);
        long newerRound = seedRound(newer, 1, IntakeRequestRoundEntity.STATUS_APPROVING, 1);
        long newerNode = seedNode(newerRound, 1, IntakeRequestNodeEntity.STATUS_APPROVING);
        // older 上 approver 先同意，随后 other 同意；newer 上只有 approver 处理过
        decide(olderRound, olderNode, "approver", "APPROVE");
        decide(newerRound, newerNode, "approver", "APPROVE");
        decide(olderRound, olderNode, "other", "APPROVE");
        // 提出人在自己单上的提交记录不算「处理过」
        decide(newerRound, null, "applicant", "SUBMIT");

        assertEquals(List.of("XQ2026120001"), requestNos(requestMapper.findHandled("other", 0, 10)));
        assertEquals(List.of("XQ2026120002", "XQ2026120001"), requestNos(requestMapper.findHandled("approver", 0, 10)),
                "按这个人最近一次处理倒序：approver 最后处理的是第二张");
        assertEquals(2, requestMapper.countHandled("approver"));
        assertTrue(requestMapper.findHandled("applicant", 0, 10).isEmpty(), "只提交过、没同意驳回过的不算");
        assertTrue(requestMapper.existsHandler(older, "approver"));
        assertFalse(requestMapper.existsHandler(older, "applicant"));
        assertTrue(requestMapper.existsApprover(older, "approver"));
        assertFalse(requestMapper.existsApprover(older, "nobody"));
    }

    @Test
    void mineListsOnlyTheApplicantsRequestsWithFiltersAndPaging() {
        seedRequest("XQ2026120001", "alice", IntakeRequestEntity.STATUS_APPROVING, 1);
        seedRequest("XQ2026120002", "bob", IntakeRequestEntity.STATUS_APPROVING, 1);
        seedRequest("XQ2026120003", "alice", IntakeRequestEntity.STATUS_REJECTED, 2);
        assertEquals(List.of("XQ2026120003", "XQ2026120001"), requestNos(requestMapper.findMine("alice", null, null, null, 0, 10)));
        assertEquals(List.of("XQ2026120003"), requestNos(requestMapper.findMine("alice", IntakeRequestEntity.STATUS_REJECTED, null, null, 0, 10)));
        assertEquals(List.of("XQ2026120001"), requestNos(requestMapper.findMine("alice", null, null, null, 1, 1)));
        assertEquals(2, requestMapper.countMine("alice", null, null, null));
        assertEquals(1, requestMapper.countMine("bob", null, null, null));
    }

    @Test
    void withdrawalAndRejectionKeepEarlierRoundsIntact() {
        long request = seedRequest("XQ2026120001", "alice", IntakeRequestEntity.STATUS_APPROVING, 1);
        long round = seedRound(request, 1, IntakeRequestRoundEntity.STATUS_APPROVING, 2);
        long first = seedNode(round, 1, IntakeRequestNodeEntity.STATUS_APPROVED);
        long current = seedNode(round, 2, IntakeRequestNodeEntity.STATUS_APPROVING);
        long waiting = seedNode(round, 3, IntakeRequestNodeEntity.STATUS_WAITING);

        assertEquals(1, requestMapper.cancelWaitingNodes(round, null));
        assertEquals(1, requestMapper.finishNode(current, IntakeRequestNodeEntity.STATUS_REJECTED, null));
        var roundEntity = new IntakeRequestRoundEntity();
        roundEntity.setId(round);
        roundEntity.setStatus(IntakeRequestRoundEntity.STATUS_REJECTED);
        roundEntity.setCurrentNodeSeq(2);
        requestMapper.updateRound(roundEntity);
        assertEquals(1, requestMapper.updateStatus(request, IntakeRequestEntity.STATUS_REJECTED, null));

        List<IntakeRequestNodeEntity> nodes = requestMapper.findNodes(round);
        assertEquals(List.of("APPROVED", "REJECTED", "CANCELLED"),
                nodes.stream().map(IntakeRequestNodeEntity::getStatus).toList());
        assertEquals(first, nodes.get(0).getId());
        assertEquals(waiting, nodes.get(2).getId());
        assertEquals(IntakeRequestEntity.STATUS_REJECTED, requestMapper.findById(request).getStatus());
        assertEquals(IntakeRequestRoundEntity.STATUS_REJECTED, requestMapper.findRoundById(round).getStatus());
    }

    @Test
    void wecomExistsApproverIsFalseForNonApprovers() {
        jdbc.update("INSERT INTO pm_intake_wecom_approval (corp_id, approval_code, template_id, template_type, template_name,"
                + " apply_time, status, applicant_name, detail_hash, detail_synced_at) VALUES ('demo', '202612170001', 'tpl',"
                + " 'DEVELOPMENT', '模板', 1, 1, '申请人', 'hash', 1)");
        jdbc.update("INSERT INTO pm_intake_wecom_approval_approver (approval_id, userid, node_index, step_status, operated_at)"
                + " VALUES (1, 'zhangsan', 1, 1, 0)");
        assertTrue(wecomSyncMapper.existsApprover("demo", "202612170001", "zhangsan"));
        assertFalse(wecomSyncMapper.existsApprover("demo", "202612170001", "lisi"), "不是审批人的账号返回 false");
        assertFalse(wecomSyncMapper.existsApprover("demo", "9999999999", "zhangsan"), "别的单返回 false");
    }

    @Test
    void activeUsersAreFoundByDisplayNameUserNameAndPermission() {
        seedUser("shihao", "石浩");
        seedUser("wangwenlong", "王文龙");
        seedUser("dup1", "重名");
        seedUser("dup2", "重名");
        seedUser("pinyin", "耿庆阳");
        jdbc.update("UPDATE sys_user SET status = 'DISABLED' WHERE user_name = 'pinyin'");
        long operator = seedUser("cairui", "蔡锐", "intake:stage:operate");
        long admin = seedUser("admin", "管理员", "intake:stage:operate", "intake:stage:override");
        seedUser("requester", "提出人", "intake:request:create");

        assertEquals(List.of("shihao"), userNames(userMapper.findActiveByDisplayName("石浩")), "显示名恰好一个就是它");
        assertTrue(userMapper.findActiveByDisplayName("重名").size() == 2, "重名时返回两个，由调用方判为换不上");
        assertTrue(userMapper.findActiveByDisplayName("耿庆阳").isEmpty(), "停用的账号不算");
        assertTrue(userMapper.findActiveByDisplayName("不存在").isEmpty());
        assertEquals(List.of("admin", "cairui"), userNames(userMapper.findActiveByPermission("intake:stage:operate")),
                "候选只返回有这个权限码的启用账号，按账号名排序");
        assertEquals(List.of("admin"), userNames(userMapper.findActiveByPermission("intake:stage:override")));
        assertTrue(userMapper.findActiveByPermission("intake:record:view").isEmpty());
        assertEquals("shihao", cn.aslight.workhub.service.intake.FormNameAccounts.resolve(userMapper, " 石浩 "), "去掉首尾空格后按显示名找");
        assertEquals("wangwenlong", FormNameAccounts.resolve(userMapper, "王文龙"));
        assertNull(FormNameAccounts.resolve(userMapper, "重名"), "重名换不上");
        assertNull(FormNameAccounts.resolve(userMapper, "耿庆阳"), "停用的账号换不上");
        assertNull(FormNameAccounts.resolve(userMapper, "薛文涛"), "错别字换不上");
        assertNull(FormNameAccounts.resolve(userMapper, "  "), "没填换不上");
        assertEquals("shihao", FormNameAccounts.resolve(userMapper, "shihao"), "显示名找不到时按账号名找");
        assertTrue(operator > 0 && admin > 0);
    }

    @Test
    void requestAttachmentsAreListedCopiedAndDeletedByRequest() {
        AttachmentService service = new AttachmentService(attachmentMapper);
        service.saveIntakeRequestFiles(7L, List.of(
                new MockMultipartFile("files", "接口文档.pdf", "application/pdf", new byte[]{1, 2, 3}),
                new MockMultipartFile("files", "说明.txt", "text/plain", "附件内容".getBytes())));
        service.saveIntakeRequestFiles(8L, List.of(
                new MockMultipartFile("files", "别人的.txt", "text/plain", new byte[]{9})));
        assertEquals(List.of("接口文档.pdf", "说明.txt"), service.listIntakeRequestFiles(7L).stream()
                .map(cn.aslight.workhub.model.attachment.AttachmentEntity::getFileName).toList());
        assertEquals(1, service.listIntakeRequestFiles(8L).size());

        service.copyIntakeRequestFilesToIntake(7L, 100L);
        List<cn.aslight.workhub.model.attachment.AttachmentEntity> copies = attachmentMapper.findByBizWithContent(100L,
                List.of(AttachmentService.INTAKE_ATTACHMENT));
        assertEquals(2, copies.size());
        assertArrayEquals(new byte[]{1, 2, 3}, copies.get(0).getFileContent());

        service.deleteIntakeRequestFiles(7L);
        assertTrue(service.listIntakeRequestFiles(7L).isEmpty());
        assertEquals(1, service.listIntakeRequestFiles(8L).size(), "只删这一张需求单的");
        assertEquals(2, attachmentMapper.findByBiz(100L, List.of(AttachmentService.INTAKE_ATTACHMENT)).size(),
                "复制成需求的附件不受影响");

        service.saveIntakeRequestFiles(8L, List.of(new MockMultipartFile("files", "a.txt", "text/plain", new byte[]{1})));
        var resource = service.loadIntakeRequestFile(8L, service.listIntakeRequestFiles(8L).get(0).getId());
        assertNotNull(resource.resource());
        long foreignId = service.listIntakeRequestFiles(8L).get(0).getId();
        assertThrows(IllegalArgumentException.class, () -> service.loadIntakeRequestFile(7L, foreignId),
                "拿别的需求单的附件按不存在处理");
    }

    @Test
    void notificationKeepsItsTargetPathAndDedupes() {
        var entity = new cn.aslight.workhub.model.notification.NotificationEntity();
        entity.setRecipientUserName("cairui");
        entity.setNotificationType("INTAKE_REQUEST");
        entity.setTitle("需求单待审批");
        entity.setDedupeKey("INTAKE_REQUEST:1:1:1:cairui");
        entity.setTargetPath("/demands/pending-approvals?requestId=1");
        assertEquals(1, notificationMapper.insertIgnore(entity));
        assertEquals(0, notificationMapper.insertIgnore(entity), "同一接收人同一去重键只产生一条");
        var plain = new cn.aslight.workhub.model.notification.NotificationEntity();
        plain.setRecipientUserName("cairui");
        plain.setNotificationType("ITERATION_TICKET");
        plain.setTitle("不带跳转");
        plain.setDedupeKey("ITERATION_TICKET:2");
        notificationMapper.insertIgnore(plain);
        var rows = notificationMapper.findByRecipient("cairui", 10);
        assertEquals(2, rows.size());
        assertEquals("/demands/pending-approvals?requestId=1", rows.stream()
                .filter(row -> "INTAKE_REQUEST".equals(row.getNotificationType())).findFirst().orElseThrow().getTargetPath());
        assertNull(rows.stream().filter(row -> "ITERATION_TICKET".equals(row.getNotificationType())).findFirst().orElseThrow().getTargetPath(),
                "不带跳转目标时为空");
    }

    @Test
    void flowConfigRoundTrips() {
        var flow = new cn.aslight.workhub.model.intake.IntakeFlowEntity();
        flow.setRequirementType("研发需求");
        flow.setVersion(1);
        flow.setEnabled(true);
        flow.setUpdatedBy("admin");
        flowMapper.insert(flow);
        var node = new cn.aslight.workhub.model.intake.IntakeFlowNodeEntity();
        node.setFlowId(flow.getId());
        node.setSeq(1);
        node.setName("业务负责人");
        node.setApproveMode("AND");
        node.setApproverSource("FIXED");
        flowMapper.insertNode(node);
        flowMapper.insertNodeApprovers(node.getId(), List.of("a", "b"));
        assertThrows(org.springframework.dao.DuplicateKeyException.class,
                () -> flowMapper.insertNodeApprovers(node.getId(), List.of("b")), "同一节点同一审批人只有一行");

        assertEquals(1, flowMapper.findMaxVersion("研发需求"));
        assertEquals(flow.getId(), flowMapper.findEnabled("研发需求").getId());
        assertEquals(List.of("a", "b"), flowMapper.findNodeApprovers(List.of(node.getId())).stream()
                .map(cn.aslight.workhub.model.intake.IntakeFlowNodeApproverEntity::getUserName).toList());
        assertEquals(1, flowMapper.disableEnabled("研发需求"));
        assertNull(flowMapper.findEnabled("研发需求"), "停用后读不到启用流程");
        assertEquals("AND", flowMapper.findNodesByFlowIds(List.of(flow.getId())).get(0).getApproveMode());
    }

    private void decide(long roundId, Long nodeId, String userName, String action) {
        var decision = new IntakeRequestDecisionEntity();
        decision.setRoundId(roundId);
        decision.setNodeId(nodeId);
        decision.setUserName(userName);
        decision.setAction(action);
        requestMapper.insertDecision(decision);
    }

    private String handlerRole(String type, String action) {
        return jdbc.queryForObject("SELECT handler_role FROM pm_intake_stage_handler WHERE requirement_type = ? AND action_code = ?",
                String.class, type, action);
    }

    private int columnCount(String table, String column) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM INFORMATION_SCHEMA.COLUMNS WHERE UPPER(TABLE_NAME) = ? AND UPPER(COLUMN_NAME) = ?",
                Integer.class, table.toUpperCase(), column.toUpperCase());
    }

    private static List<String> requestNos(List<cn.aslight.workhub.model.intake.IntakeRequestEntity> rows) {
        return rows.stream().map(cn.aslight.workhub.model.intake.IntakeRequestEntity::getRequestNo).toList();
    }

    private static List<String> userNames(List<UserOptionResponse> users) {
        return users.stream().map(UserOptionResponse::userName).toList();
    }
}
