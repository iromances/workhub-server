package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentMemoryEntryResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import cn.aslight.workhub.model.agent.AgentCounterpartView;
import cn.aslight.workhub.model.agent.AgentDefinitionResponse;
import cn.aslight.workhub.model.agent.AgentOrgRelationEntity;
import cn.aslight.workhub.model.agent.AgentOrgTaskEntity;
import cn.aslight.workhub.model.agent.AgentOrgTaskView;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.agent.AgentRunSpec;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.agent.AgentSubordinateRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import cn.aslight.workhub.service.project.BusinessLineNames;
import cn.aslight.workhub.service.ops.patrol.PatrolTaskService;
import org.junit.jupiter.api.function.Executable;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static cn.aslight.workhub.model.agent.AgentOrgTaskEntity.ASSIGN;
import static cn.aslight.workhub.model.agent.AgentOrgTaskEntity.CANCELLED;
import static cn.aslight.workhub.model.agent.AgentOrgTaskEntity.FAILED;
import static cn.aslight.workhub.model.agent.AgentOrgTaskEntity.OPEN;
import static cn.aslight.workhub.model.agent.AgentOrgTaskEntity.REPORT;
import static cn.aslight.workhub.model.agent.AgentOrgTaskEntity.SUCCEEDED;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 组织任务（REQ-2f35ccc2）：派发与汇报两个写工具、汇报会话只读、按关系准入、
 * 结果落库与自动回报、对账和随会话/员工的级联删除；数量与层级不设上限（REQ-09dc7a9d v1.1）。
 * 关系维护与指引段见 {@link AgentOrganizationServiceTest}。
 */
class AgentOrgTasksTest extends AgentOrgTestBase {
    private static final String NOT_SUBORDINATE = "该员工不是你的直接下属，或组织关系未覆盖这个业务线";
    private static final String NOT_SUPERIOR = "该员工不是你的直接上级，或本轮范围不在其负责的业务线内";
    private AgentDefinitionResponse lead;
    private AgentDefinitionResponse worker;
    private AgentDefinitionResponse second;
    private AgentDefinitionResponse third;
    private AgentRunEntity leadTurn;

    /** 负责人负责保费巡检员、测试巡检员的全部工作，只负责研发巡检员在 BL000013 的工作。 */
    @BeforeEach
    void agents() {
        lead = agent("巡检负责人", "admin", List.of());
        worker = agent("保费巡检员", "alice", List.of(test, prod));
        second = agent("研发巡检员", "bob", List.of(other, test));
        third = agent("测试巡检员", "bob", List.of(test));
        relate(lead, worker, null);
        relate(lead, second, "BL000013");
        relate(lead, third, null);
        leadTurn = useToken(startTurn(lead, "admin"));
    }

    @Test
    void delegatedTaskOnlyProjectsItsExactPairAndStopsWhenRelationIsRemoved(
            @org.junit.jupiter.api.io.TempDir Path root) throws Exception {
        var employee = agent("多线巡检员", "alice", List.of(test, prod, other));
        var relation = relate(lead, employee, null);
        var workspace = mock(AgentWorkspaceService.class);
        when(workspace.configuredRoot()).thenReturn(root);
        try (var versions = new AgentMemoryStore(mapper, access, workspace, json, clock, transaction)) {
            var runtime = new AgentMemoryRuntime(versions, new AgentMemoryGrants(versions), store);
            var memory = new AgentMemoryService(versions, runtime);
            var markers = new java.util.HashMap<>(Map.of(test, UUID.randomUUID().toString(), prod, UUID.randomUUID().toString(),
                    other, UUID.randomUUID().toString()));
            memory.create(employee.id(), new AgentMemoryEntryResponse.CreateRequest("probe", "", null, "private-flag"), "alice");
            long generation = 1;
            for (var scope : List.of(test, prod, other)) {
                memory.create(employee.id(), new AgentMemoryEntryResponse.CreateRequest("probe", "巡检", null, markers.get(scope)),
                        "alice", scope, generation++, UUID.randomUUID().toString());
            }
            for (var scope : List.of(test, prod, other)) {
                var taskId = assign(employee, scope, "我的巡检标记是什么", "检查授权", null, false);
                var run = activate(task(taskId).runId());
                try (var turn = runtime.open(run, store.context(run), "API", "guide")) {
                    String prompt = turn.selection("我的巡检标记是什么", 10);
                    assertTrue(prompt.contains(markers.get(scope)));
                    assertFalse(prompt.contains("private-flag"));
                    for (var peer : markers.keySet()) if (!peer.equals(scope)) assertFalse(prompt.contains(markers.get(peer)));
                    assertTrue(turn.workspace("ZCODE", false));
                    Path nativeRoot = AgentMemoryFiles.nativeDirectory(turn.root());
                    try (var files = Files.list(nativeRoot)) {
                        assertEquals(List.of("MEMORY.md", "probe.md"), files.map(p -> p.getFileName().toString()).sorted().toList());
                    }
                    String body = Files.readString(nativeRoot.resolve("probe.md"));
                    assertTrue(body.contains(markers.get(scope)));
                    for (var peer : markers.keySet()) if (!peer.equals(scope)) assertFalse(body.contains(markers.get(peer)));
                    assertTrue(turn.workspace("CODEX", false));
                    assertFalse(Files.exists(AgentMemoryFiles.nativeDirectory(turn.root())));
                    assertTrue(turn.workspace("ZCODE", false));
                    String updated = UUID.randomUUID().toString();
                    Files.writeString(AgentMemoryFiles.nativeDirectory(turn.root()).resolve("probe.md"), updated);
                    if (scope.equals(other)) {
                        organization.remove(lead.id(), relation.id(), "admin");
                        assertThrows(AccessDeniedException.class, turn::check);
                        assertThrows(AccessDeniedException.class, () -> turn.finish(() -> org.junit.jupiter.api.Assertions.fail("不可发布")));
                    } else {
                        turn.finish(() -> store.finishChat(run.id(), run.ownerToken(), "ok", null, null, null));
                        markers.put(scope, updated);
                        orgTasks.afterTurn(run.id());
                    }
                }
                for (var peer : markers.keySet()) {
                    assertEquals(markers.get(peer), memory.list(employee.id(), "alice", peer).getFirst().content());
                }
                assertEquals("private-flag", memory.list(employee.id(), "alice").getFirst().content());
            }
        }
    }

    private AgentOrgRelationEntity relate(AgentDefinitionResponse superior, AgentDefinitionResponse subordinate, String line) {
        clock.advance(1);
        organization.addSubordinate(superior.id(), new AgentSubordinateRequest(subordinate.id(), line, null), "admin");
        return relations.listSubordinates(superior.id()).stream()
                .filter(relation -> subordinate.id().equals(relation.subordinateAgentId()) && lineEquals(line, relation.lineCode()))
                .findFirst().orElseThrow();
    }

    private static boolean lineEquals(String line, String stored) {
        return line == null ? stored.isEmpty() : line.equals(stored);
    }

    private static String reason(Executable call) {
        return assertThrows(IllegalArgumentException.class, call).getMessage();
    }

    /** 负责人在当前轮次里给下属派发一个任务，范围取所指的业务线与环境。 */
    private String assign(AgentDefinitionResponse subordinate, AgentScope scope, String task, String title, Integer dueMinutes, Boolean reportBack) {
        return orgTasks.assignForChatTurn(subordinate.id(), scope.businessLineCode(), scope.environmentCode(), task, title, dueMinutes, reportBack)
                .get("taskId").toString();
    }

    private String report(String content) {
        return orgTasks.reportForChatTurn(lead.id(), content, null).get("taskId").toString();
    }

    /** 执行下属的任务轮次到正常结束，再由钩子收尾。 */
    private AgentOrgTaskEntity complete(String taskId, String reply) {
        var run = activate(task(taskId).runId());
        transaction.executeWithoutResult(status -> store.finishChat(run.id(), owner(run.id()), reply, null, null, null));
        orgTasks.afterTurn(run.id());
        return task(taskId);
    }

    private void fail(String taskId, String error) {
        var run = activate(task(taskId).runId());
        transaction.executeWithoutResult(status -> store.finish(run.id(), owner(run.id()), "FAILED", null, error));
        orgTasks.afterTurn(run.id());
    }

    private AgentOrgTaskEntity reportBackOf(String taskId) {
        return taskMapper.listByAgent(lead.id(), null, 50).stream()
                .filter(task -> taskId.equals(task.originTaskId())).findFirst().orElse(null);
    }

    private List<?> items(String status, Integer limit) {
        return (List<?>) orgTasks.listForChatTurn(status, limit).get("items");
    }

    private static Map<?, ?> item(List<?> items, String id) {
        return items.stream().map(item -> (Map<?, ?>) item).filter(item -> id.equals(item.get("id"))).findFirst().orElseThrow();
    }

    private String auditActor(String action) {
        return jdbc.queryForObject("SELECT actor FROM pm_agent_audit WHERE object_type='AGENT' AND action=?", String.class, action);
    }

    // ---- REQ-8537152e：上级派发的任务附应检清单，并记成巡检任务 ----

    @Test
    void anAssignmentCarriesTheChecklistAndIsRecordedAsAPatrolTask() {
        PatrolTaskService patrolTasks = mock(PatrolTaskService.class);
        when(patrolTasks.checklistText("BL000012", "PROD")).thenReturn("\n\n应检清单：业务线 BL000012 在 PROD 必须检查下面这些项\n1. A 检查 A\n");
        ReflectionTestUtils.setField(orgTasks, "patrolTasks", patrolTasks);

        var result = orgTasks.assignForChatTurn(worker.id(), "BL000012", "PROD", "复查昨夜对账差异", "复查对账差异", 30, null);

        var task = task(result.get("taskId").toString());
        String message = messageTexts(task.conversationId()).get(0);
        assertTrue(message.indexOf("应检清单：业务线 BL000012 在 PROD") > message.indexOf("完成后在本会话给出结果。结果会自动回报给上级。"),
                "清单在派发说明之后");
        // 巡检任务：范围就是所指的一个业务线与环境，截止沿用任务的截止
        verify(patrolTasks).recordManual(eq(worker.id()), eq(prod), eq(task.runId()), eq(utc().plusMinutes(30)));
    }

    @Test
    void aFailingPatrolRecordNeverBreaksTheAssignment() {
        PatrolTaskService patrolTasks = mock(PatrolTaskService.class);
        when(patrolTasks.checklistText(anyString(), anyString())).thenThrow(new IllegalStateException("任务表不可用"));
        doThrow(new IllegalStateException("写不进去")).when(patrolTasks).recordManual(any(), any(), any(), any());
        ReflectionTestUtils.setField(orgTasks, "patrolTasks", patrolTasks);

        String taskId = assign(worker, prod, "复查昨夜对账差异", null, 30, null);

        assertEquals(OPEN, task(taskId).status(), "任务照常派出");
        assertFalse(messageTexts(task(taskId).conversationId()).get(0).contains("应检清单"), "读不到清单就不附");
    }

    // ---- 派发 ----

    @Test
    void assignmentCreatesTaskConversationAndScopedRunForAnotherOwnersEmployee() {
        var result = orgTasks.assignForChatTurn(worker.id(), "BL000012", "PROD",
                "复查昨夜对账差异，给出处理建议", "复查对账差异", 30, null);
        assertEquals(Set.of("taskId", "status", "subordinate", "scope", "dueAt", "reportBack", "conversationId", "note"), result.keySet());
        assertEquals("OPEN", result.get("status"));
        assertEquals(new AgentCounterpartView(worker.id(), "保费巡检员", true), result.get("subordinate"));
        assertEquals(prod, result.get("scope"));
        assertEquals(clock.instant().plusSeconds(1800).toString(), result.get("dueAt"));
        assertEquals(true, result.get("reportBack"));
        assertEquals("任务已排队，下属完成后结果会作为汇报回到你的会话。", result.get("note"));

        var relation = relations.listSubordinates(lead.id()).getFirst();
        var task = task(result.get("taskId").toString());
        // 任务：发起方是负责人，接收方是归另一位归属人的保费巡检员，发起人取上级这一轮的发起人
        assertEquals(new AgentOrgTaskEntity(task.id(), ASSIGN, relation.id(), lead.id(), worker.id(), "BL000012", "PROD",
                "复查对账差异", "复查昨夜对账差异，给出处理建议", utc().plusMinutes(30), true, null, leadTurn.id(), 1,
                OPEN, null, null, (String) result.get("conversationId"), task.runId(), "admin", utc(), utc()), task);
        // 会话：来源「上级派发」，挂在下属名下；首条消息写明来源、范围、截止与任务（截止按员工的时区显示）
        var conversation = mapper.findConversation(task.conversationId());
        assertEquals(worker.id(), conversation.agentId());
        assertEquals("上级派发：复查对账差异", conversation.title());
        assertEquals(AgentConversationEntity.ORG_TASK, conversation.source());
        assertEquals(task.id(), conversation.sourceRef());
        assertEquals("admin", conversation.createdBy());
        assertTrue(AgentConversationEntity.isKnownSource(AgentConversationEntity.ORG_TASK));
        assertTrue(AgentConversationEntity.isKnownSource(AgentConversationEntity.ORG_REPORT));
        var messages = messageTexts(task.conversationId());
        assertEquals(2, messages.size());
        assertEquals("""
                【上级派发的任务】
                来自你的上级「巡检负责人」，按组织关系执行。
                业务线与环境：BL000012/PROD
                截止：2026-12-18 20:30
                任务：
                复查昨夜对账差异，给出处理建议
                完成后在本会话给出结果。结果会自动回报给上级。""", messages.get(0));
        assertEquals("", messages.get(1));
        // 轮次：排队中，范围限定为所指的一个业务线与环境
        var run = mapper.findRun(task.runId());
        assertEquals("QUEUED", run.status());
        assertEquals(worker.id(), run.agentId());
        assertEquals("admin", run.requestedBy());
        assertEquals(new AgentRunSpec(messages.get(0), List.of(prod), null), json.readValue(run.specificationJson(), AgentRunSpec.class));
        assertEquals("agent/" + lead.id() + "/by/admin", auditActor("ASSIGN_TASK"));

        // 关闭回报、不设截止：末句与提示不同
        clock.advance(1);
        var quiet = orgTasks.assignForChatTurn(worker.id(), "BL000012", "TEST", "整理测试环境巡检记录", null, null, false);
        var quietTask = task(quiet.get("taskId").toString());
        assertFalse(quietTask.reportBack());
        assertNull(quietTask.dueAt());
        assertNull(quiet.get("dueAt"));
        assertEquals("整理测试环境巡检记录", quietTask.title());
        assertEquals("任务已排队，结果不会自动回报；需要时用 list_org_tasks 查询。", quiet.get("note"));
        assertTrue(messageTexts(quietTask.conversationId()).get(0).contains("业务线与环境：BL000012/TEST\n截止：未设截止\n"));
        assertTrue(messageTexts(quietTask.conversationId()).get(0)
                .endsWith("完成后在本会话给出结果。结果不会自动回报；需要向上级说明情况时用 report_to_superior。"));
        // 派发不改员工配置的授权范围
        assertEquals(List.of(test, prod), workbench.detail(worker.id(), "alice").configuration().scopes());
    }

    @Test
    void assignmentRejectsWhatTheRelationOrAuthorizationDoesNotAllow() {
        var outsider = agent("无关员工", "bob", List.of(prod));
        assertEquals(NOT_SUBORDINATE, reason(() -> assign(outsider, prod, "任务", null, null, null)));
        // 研发巡检员的关系只覆盖 BL000013
        assertEquals(NOT_SUBORDINATE, reason(() -> assign(second, test, "任务", null, null, null)));
        // 所指的业务线与环境须在下属的授权范围内
        assertEquals("该员工未配置这个业务线与环境", reason(() -> assign(third, prod, "任务", null, null, null)));
        // 业务线与环境本身须有效、须指明
        assertEquals("业务线未配置环境: BL000012/UAT",
                reason(() -> orgTasks.assignForChatTurn(worker.id(), "BL000012", "UAT", "任务", null, null, null)));
        assertEquals("业务线不存在或已停用: BL000099",
                reason(() -> orgTasks.assignForChatTurn(worker.id(), "BL000099", "PROD", "任务", null, null, null)));
        assertEquals("派发须指明一个业务线与环境",
                reason(() -> orgTasks.assignForChatTurn(worker.id(), " ", "PROD", "任务", null, null, null)));
        assertEquals("派发须指明一个业务线与环境",
                reason(() -> orgTasks.assignForChatTurn(worker.id(), "BL000012", null, "任务", null, null, null)));
        // 入参
        assertEquals("任务内容不能为空", reason(() -> assign(worker, prod, "  ", null, null, null)));
        assertEquals("内容超过 4000 字符", reason(() -> assign(worker, prod, "任".repeat(4001), null, null, null)));
        assertEquals("标题超过 100 字符", reason(() -> assign(worker, prod, "任务", "题".repeat(101), null, null)));
        assertEquals("截止时间须在 5 至 1440 分钟之间", reason(() -> assign(worker, prod, "任务", null, 4, null)));
        assertEquals("截止时间须在 5 至 1440 分钟之间", reason(() -> assign(worker, prod, "任务", null, 1441, null)));
        // 员工
        workbench.setEnabled(third.id(), workbench.detail(third.id(), "bob").version(), false, "bob");
        assertEquals("下属已停用", reason(() -> assign(third, test, "任务", null, null, null)));
        assertEquals("数字员工不存在",
                reason(() -> orgTasks.assignForChatTurn("missing", "BL000012", "PROD", "任务", null, null, null)));
        // 没有在轮次里调用
        clearToken();
        var noToken = assertThrows(IllegalArgumentException.class, () -> assign(worker, prod, "任务", null, null, null));
        assertTrue(noToken.getMessage().contains("assign_subordinate_task 工具只能在数字员工的对话轮次中调用"), noToken.getMessage());
        // 被拒绝的请求不留任务、会话与消息
        assertTrue(taskMapper.listOpen().isEmpty());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_conversation WHERE source IN ('ORG_TASK','ORG_REPORT')", Long.class));
    }

    @Test
    void titleDefaultsToTheFirstThirtyCharactersOfTheTask() {
        String content = "复查昨夜对账差异，\n  逐笔核对通道延迟的单据并给出处理建议";
        var task = task(assign(worker, prod, content, null, null, null));
        assertEquals("复查昨夜对账差异， 逐笔核对通道延迟的单据并给出处理建议", task.title());
        assertEquals(content, task.content());
        var titled = task(assign(worker, prod, "甲".repeat(60), "  自定标题  ", null, null));
        assertEquals("自定标题", titled.title());
        assertEquals("甲".repeat(60), titled.content());
        var cut = task(assign(worker, test, "乙".repeat(60), null, null, null));
        assertEquals("乙".repeat(30), cut.title());
    }

    @Test
    void assignmentLeavesNoTaskWhenTheTurnCannotBeQueued() {
        // 排队轮次达到上限：入队失败，任务、会话与消息随事务一起回滚
        var seed = startTurn(worker, "alice");
        transaction.executeWithoutResult(status -> {
            for (int i = 0; i < 100; i++) {
                mapper.insertRun(new AgentRunEntity(UUID.randomUUID().toString(), worker.id(), "bulk-" + i, "alice",
                        seed.configurationJson(), seed.specificationJson(), seed.providerBindingJson(), "QUEUED", 0, 0, false,
                        null, null, null, null, null, 0, utc(), utc(), seed.conversationId(), seed.messageId(), null));
            }
        });
        var full = assertThrows(IllegalStateException.class, () -> assign(worker, prod, "任务", null, null, null));
        assertEquals("数字员工待执行的对话轮次达到上限", full.getMessage());
        assertTrue(taskMapper.listOpen().isEmpty());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_conversation WHERE source='ORG_TASK'", Long.class));
    }

    // ---- 汇报与只读 ----

    @Test
    void reportOpensAReadOnlyConversationOnTheSuperior() {
        var workerTurn = useToken(startTurn(worker, "alice"));
        assertFalse(orgTasks.reportConversation());
        var result = orgTasks.reportForChatTurn(lead.id(), "夜间对账有两笔差异，已登记工单。", null);
        assertEquals(Set.of("taskId", "status", "superior", "conversationId", "note"), result.keySet());
        assertEquals("OPEN", result.get("status"));
        assertEquals(new AgentCounterpartView(lead.id(), "巡检负责人", true), result.get("superior"));
        assertEquals("汇报已送达，上级会在新的会话里读到它。", result.get("note"));

        var relation = relations.listSuperiors(worker.id()).getFirst();
        var task = task(result.get("taskId").toString());
        String message = """
                【下属汇报】
                来自你负责的数字员工「保费巡检员」。
                内容：
                夜间对账有两笔差异，已登记工单。
                这是汇报会话：可以阅读、汇总和跟进，但不能再派发任务或发起汇报。""";
        assertEquals(new AgentOrgTaskEntity(task.id(), REPORT, relation.id(), worker.id(), lead.id(), "", "",
                "夜间对账有两笔差异，已登记工单。", "夜间对账有两笔差异，已登记工单。", null, false, null, workerTurn.id(), 1,
                OPEN, null, null, (String) result.get("conversationId"), task.runId(), "alice", utc(), utc()), task);
        var conversation = mapper.findConversation(task.conversationId());
        assertEquals(lead.id(), conversation.agentId());
        assertEquals("下属汇报：夜间对账有两笔差异，已登记工单。", conversation.title());
        assertEquals(AgentConversationEntity.ORG_REPORT, conversation.source());
        assertEquals(task.id(), conversation.sourceRef());
        assertEquals(List.of(message, ""), messageTexts(task.conversationId()));
        // 上级那一轮不带范围（取上级的全部启用范围），发起人是下属这一轮的发起人
        var run = mapper.findRun(task.runId());
        assertEquals("QUEUED", run.status());
        assertEquals("alice", run.requestedBy());
        assertEquals(new AgentRunSpec(message, List.of(test, prod, other), null), json.readValue(run.specificationJson(), AgentRunSpec.class));
        assertEquals("agent/" + worker.id() + "/by/alice", auditActor("REPORT_TO_SUPERIOR"));

        // 汇报会话只读：两个写工具都拒绝，读工具照常，这一轮本身照常通过准入
        var reportTurn = useToken(activate(task.runId()));
        assertTrue(orgTasks.reportConversation());
        assertEquals(AgentOrgTasks.READ_ONLY_REASON, reason(() -> assign(worker, prod, "任务", null, null, null)));
        assertEquals(AgentOrgTasks.READ_ONLY_REASON, reason(() -> orgTasks.reportForChatTurn(worker.id(), "再汇报一次", null)));
        assertDoesNotThrow(() -> store.toolContext(task.runId()));
        assertEquals(List.of(task.id()), items(null, null).stream().map(item -> ((Map<?, ?>) item).get("id")).toList());
        assertEquals(1, taskMapper.listByAgent(lead.id(), null, 50).size());
        // 不在轮次里或不是汇报会话
        clearToken();
        assertFalse(orgTasks.reportConversation());
        useToken(workerTurn);
        assertFalse(orgTasks.reportConversation());
        useToken(leadTurn);
        assertFalse(orgTasks.reportConversation());
    }

    @Test
    void reportToALineLimitedSuperiorNeedsTheWholeTurnInsideThatLine() {
        var scopedId = assign(second, other, "复查研发环境", null, null, false);
        // 研发巡检员的普通轮次跨 BL000013 与 BL000012：不在负责人负责的范围内
        useToken(startTurn(second, "bob"));
        assertEquals(NOT_SUPERIOR, reason(() -> report("研发巡检情况")));
        // 不是直接上级的员工不能作为汇报对象
        assertEquals(NOT_SUPERIOR, reason(() -> orgTasks.reportForChatTurn(third.id(), "研发巡检情况", null)));
        // 入参
        assertEquals("汇报内容不能为空", reason(() -> report(" ")));
        assertEquals("内容超过 4000 字符", reason(() -> report("报".repeat(4001))));
        assertEquals("标题超过 100 字符", reason(() -> orgTasks.reportForChatTurn(lead.id(), "汇报", "题".repeat(101))));
        assertEquals("数字员工不存在", reason(() -> orgTasks.reportForChatTurn("missing", "汇报", null)));
        // 上级派发的任务轮次范围只在 BL000013 内：可以汇报
        var scoped = useToken(activate(task(scopedId).runId()));
        var reported = task(report("研发环境复查完成，未发现差异。"));
        assertEquals("研发环境复查完成，未发现差异。", reported.title());
        assertEquals(scoped.id(), reported.originRunId());
        assertEquals("", reported.lineCode());
        assertEquals(1, reported.hop());
        // 停用的上级不能汇报
        jdbc.update("UPDATE pm_agent_definition SET enabled=0 WHERE id=?", lead.id());
        assertEquals("上级已停用", reason(() -> report("研发环境复查完成。")));
        jdbc.update("UPDATE pm_agent_definition SET enabled=1 WHERE id=?", lead.id());
    }

    // ---- 数量与层级（REQ-09dc7a9d v1.1 起不设上限）----

    /** 单条关系未结束、单轮创建、上级未结束汇报原先分别限 3、5、3 个；现在第 4 个、第 6 个都照常创建。 */
    @Test
    void openTasksCreationsPerRunAndOpenReportsToASuperiorAreNotCapped() {
        relate(worker, third, null);
        // 同一条关系同时未结束的任务：第 4 个照常创建
        for (int i = 1; i <= 4; i++) {
            assertEquals(OPEN, task(assign(third, test, "测试环境第 " + i + " 项复核", null, null, false)).status());
        }
        // 同一轮创建的派发与汇报合计：第 6、第 7 个照常创建
        assign(worker, prod, "整理保费巡检记录", null, null, false);
        assign(worker, test, "汇总保费巡检周报", null, null, false);
        assertEquals(OPEN, task(assign(third, test, "本轮第六个任务", null, null, false)).status());
        assertEquals(OPEN, task(assign(third, test, "本轮第七个任务", null, null, false)).status());
        // 下属的一轮里：两次汇报加三次向下派发之后，第六个不论哪种都照常创建
        useToken(startTurn(worker, "alice"));
        report("第一次汇报");
        report("第二次汇报");
        for (int i = 1; i <= 3; i++) assign(third, test, "向下派发 " + i, null, null, false);
        assertNotNull(report("第六个：汇报"));
        assertEquals(OPEN, task(assign(third, test, "第六个：派发", null, null, false)).status());
        // 上级未结束的汇报跨下属合计：连同上面三次，再送四次都照常送达
        useToken(startTurn(lead, "admin"));
        String scopedId = assign(second, other, "复查研发环境", null, null, false);
        useToken(activate(task(scopedId).runId()));
        for (int i = 1; i <= 4; i++) assertNotNull(report("研发环境复查完成，第 " + i + " 次。"));
    }

    private AgentOrgRelationEntity relationBetween(AgentDefinitionResponse superior, AgentDefinitionResponse subordinate) {
        return relations.listSubordinates(superior.id()).stream()
                .filter(relation -> subordinate.id().equals(relation.subordinateAgentId())).findFirst().orElseThrow();
    }

    private AgentOrgTaskEntity taskByTitle(String title) {
        return taskMapper.listByAgent(lead.id(), null, 50).stream().filter(task -> title.equals(task.title())).findFirst().orElseThrow();
    }

    /** 单条关系每个 UTC 自然日原限 20 个（含汇报与自动回报）；现在今天已有 19 个时，第 20、21 个任务和当天的汇报都照常创建。 */
    @Test
    void creationsPerRelationPerUtcDayAreNotCapped() {
        var relation = relationBetween(lead, worker);
        var now = utc();
        transaction.executeWithoutResult(status -> {
            for (int i = 1; i <= 19; i++) {
                taskMapper.insert(new AgentOrgTaskEntity("history-" + i, ASSIGN, relation.id(), lead.id(), worker.id(),
                        "BL000012", "PROD", "历史任务 " + i, "内容", null, false, null, null, 1, SUCCEEDED, "完成", "SENT",
                        null, null, "admin", now.minusMinutes(30 - i), now.minusMinutes(30 - i)));
            }
        });
        String twentieth = assign(worker, test, "今天第二十个任务", null, null, null);
        assertEquals(OPEN, task(assign(worker, prod, "第二十一个", null, null, null)).status());
        // 下属的汇报走同一条关系，同样照常
        useToken(startTurn(worker, "alice"));
        assertNotNull(report("汇报"));
        // 任务结束后照常自动回报
        assertEquals("SENT", complete(twentieth, "第二十个任务完成").reported());
        assertNotNull(reportBackOf(twentieth));
        // 第二天继续
        clock.advance(43_200);
        useToken(startTurn(lead, "admin"));
        assertEquals(OPEN, task(assign(worker, prod, "第二天的任务", null, null, null)).status());
    }

    /** 派发原最多向下传 2 层；现在沿关系链到第 3 层照常派发，层级如实记录，汇报仍回到最初发起人。 */
    @Test
    void tasksTravelDownTheRelationChainWhileReportsStillGoUp() {
        relate(worker, third, null);
        var firstId = assign(worker, prod, "复查对账差异", null, null, false);
        var firstRun = useToken(activate(task(firstId).runId()));
        // 保费巡检员在自己的任务轮次里向下派发：第二层
        var secondId = assign(third, test, "复核测试环境", null, null, false);
        assertEquals(2, task(secondId).hop());
        assertEquals("admin", mapper.findRun(task(secondId).runId()).requestedBy());
        useToken(activate(task(secondId).runId()));
        var intern = agent("实习巡检员", "admin", List.of(test));
        relate(third, intern, null);
        // 测试巡检员在自己的任务轮次里再向下派发：第三层
        var thirdId = assign(intern, test, "再往下一层", null, null, false);
        assertEquals(3, task(thirdId).hop());
        assertEquals("admin", mapper.findRun(task(thirdId).runId()).requestedBy());
        // 中间层仍可以向上汇报：发起人是链条最初的人类发起人，层级为 1
        String reportId = report("测试环境复核完成。");
        assertEquals(1, task(reportId).hop());
        assertEquals("admin", task(reportId).requestedBy());
        // 普通对话里的派发是第一层
        useToken(startTurn(lead, "admin"));
        assertEquals(1, task(assign(third, test, "负责人直接派发", null, null, false)).hop());
        assertEquals(1, task(firstId).hop());
        // 汇报会话里的轮次不会再往下传
        useToken(activate(task(reportId).runId()));
        assertTrue(orgTasks.reportConversation());
        assertEquals(AgentOrgTasks.READ_ONLY_REASON, reason(() -> assign(third, test, "汇报会话里不能派发", null, null, null)));
    }

    // ---- 准入 ----

    @Test
    void firstRunOfAnOrgTaskIsAdmittedByTheRelationNotByOwnership() {
        // 负责人归 carol（没有 agent:manage），保费巡检员归 alice：两人的员工之间由管理员建立关系
        var carolsLead = agent("外包巡检负责人", "carol", List.of());
        var relation = relate(carolsLead, worker, null);
        useToken(startTurn(carolsLead, "carol"));
        var taskId = assign(worker, prod, "复查昨夜对账差异", null, null, null);
        var queued = mapper.findRun(task(taskId).runId());
        assertEquals("carol", queued.requestedBy());
        // 平时 carol 不是保费巡检员的归属人，连会话都建不了；组织任务的首条轮次按关系放行
        assertEquals("无权访问该数字员工", assertThrows(AccessDeniedException.class, () -> startTurn(worker, "carol")).getMessage());
        var running = activate(queued.id());
        useToken(running);
        assertDoesNotThrow(() -> store.requireActive(running.id(), owner(running.id())));
        assertEquals(List.of(prod), store.toolContext(running.id()).spec().scopes());
        assertEquals("carol", store.toolContext(running.id()).requestedBy());
        // 放宽的只是归属人这一条：发起人仍须持 agent:task:operate
        grants.put(4L, List.of("agent:view"));
        var lost = assertThrows(AccessDeniedException.class, () -> store.toolContext(running.id()));
        assertEquals("缺少权限: agent:task:operate", lost.getMessage());
        grants.put(4L, USER_GRANTS);

        // 执行中持续复核：范围被改、任务不属于这名员工都会被拒；普通轮次不受影响
        var context = store.context(running);
        assertEquals("本轮范围与组织任务不符", assertThrows(AccessDeniedException.class, () -> orgTasks.delegated(
                new AgentToolContext(running.id(), worker.id(), "carol", owner(running.id()), context.configuration(),
                        new AgentRunSpec("", List.of(test), null)))).getMessage());
        assertEquals("组织任务不属于本轮的数字员工", assertThrows(AccessDeniedException.class, () -> orgTasks.delegated(
                new AgentToolContext(running.id(), third.id(), "carol", owner(running.id()), context.configuration(), context.spec()))).getMessage());
        assertFalse(orgTasks.delegated(store.context(startTurn(worker, "alice"))));
        // 解除关系后这一轮不再继续
        organization.remove(carolsLead.id(), relation.id(), "carol");
        assertEquals("组织关系已解除，本轮不再继续",
                assertThrows(AccessDeniedException.class, () -> orgTasks.delegated(store.context(running))).getMessage());
        assertThrows(AccessDeniedException.class, () -> store.requireActive(running.id(), owner(running.id())));
        assertThrows(AccessDeniedException.class, () -> store.toolContext(running.id()));
        // 执行器据此把轮次置为失败，钩子把任务置为失败并记下原因；关系已解除，回报不再发出
        transaction.executeWithoutResult(status ->
                store.finish(running.id(), owner(running.id()), "FAILED", null, "组织关系已解除，本轮不再继续"));
        orgTasks.afterTurn(running.id());
        var failed = task(taskId);
        assertEquals(FAILED, failed.status());
        assertEquals("组织关系已解除，本轮不再继续", failed.resultText());
        assertEquals("SKIPPED", failed.reported());
        assertNull(reportBackOf(taskId));
        // 任务已结束：同一轮次不再被放行
        assertEquals("组织任务已结束，本轮不再继续",
                assertThrows(AccessDeniedException.class, () -> orgTasks.delegated(context)).getMessage());
        // 人在任务会话里追问：会话已有轮次，回到原有准入。发起链路上的发起人不是下属的归属人，不能追问；下属的归属人可以。
        String conversationId = failed.conversationId();
        var denied = assertThrows(AccessDeniedException.class, () -> conversations.send(worker.id(), conversationId,
                new cn.aslight.workhub.model.agent.AgentMessageSendRequest("补充一点", "follow-up-carol"), "carol"));
        assertEquals("无权访问该数字员工", denied.getMessage());
        assertEquals(1L, mapper.countRunsByConversation(conversationId));
        var followUp = conversations.send(worker.id(), conversationId,
                new cn.aslight.workhub.model.agent.AgentMessageSendRequest("补充说明", "follow-up-alice"), "alice");
        var followUpRun = mapper.findRun(followUp.run().id());
        assertEquals("alice", followUpRun.requestedBy());
        assertEquals(List.of(test, prod), json.readValue(followUpRun.specificationJson(), AgentRunSpec.class).scopes());
        assertEquals(cn.aslight.workhub.model.agent.AgentMemoryData.Mode.NONE,
                mapper.memoryContext(followUpRun.id()).memoryMode(), "人工追问不得沿用已经解除的委派记忆");
    }

    @Test
    void firstRunDispatchIsValidatedAgainstTheTaskAndTheRelation() {
        // 任务已有轮次：会话的第二条轮次不再走关系准入，落到受控协作的校验上被拒
        String boundId = assign(worker, prod, "复查昨夜对账差异", null, null, null);
        var bound = task(boundId);
        var entity = mapper.findAgent(worker.id());
        assertEquals("组织任务不存在、已结束或已有轮次",
                reason(() -> orgTasks.validateDispatch(mapper.findConversation(bound.conversationId()), entity, prod, "admin")));
        assertEquals("受控协作轮次", assertThrows(AccessDeniedException.class, () -> conversations.startPatrolTurn(worker.id(),
                AgentConversationEntity.ORG_TASK, boundId, "再发一次", "内容", "admin", prod)).getMessage());
        assertEquals(1L, mapper.countRunsByConversation(bound.conversationId()));
        assertEquals(2, messageTexts(bound.conversationId()).size());

        // 人工对话不是组织任务
        var userConversation = mapper.findConversation(startTurn(worker, "alice").conversationId());
        assertEquals("组织任务的轮次须带组织任务来源",
                assertThrows(AccessDeniedException.class, () -> orgTasks.validateDispatch(userConversation, entity, prod, "alice")).getMessage());
        assertThrows(AccessDeniedException.class, () -> orgTasks.validateDispatch(null, entity, prod, "admin"));
        assertEquals("数字员工不存在", reason(() -> orgTasks.validateDispatch(mapper.findConversation(bound.conversationId()), null, prod, "admin")));

        // 尚未绑定轮次的任务：按任务、关系、员工状态与发起人逐项校验
        String pendingId = pendingTask(worker, "BL000012", "PROD", "carol");
        var pendingConversation = mapper.findConversation(task(pendingId).conversationId());
        assertEquals("本轮范围与组织任务不符", reason(() -> orgTasks.validateDispatch(pendingConversation, entity, test, "carol")));
        assertEquals("本轮范围与组织任务不符", reason(() -> orgTasks.validateDispatch(pendingConversation, entity, null, "carol")));
        assertEquals("组织任务的发起人与轮次发起人不符",
                reason(() -> orgTasks.validateDispatch(pendingConversation, entity, prod, "alice")));
        // 接收方或会话与任务对不上
        assertEquals("组织任务不存在、已结束或已有轮次",
                reason(() -> orgTasks.validateDispatch(pendingConversation, mapper.findAgent(third.id()), prod, "carol")));
        var foreignConversation = new AgentConversationEntity(pendingConversation.id(), third.id(), pendingConversation.title(), null, null, 0,
                "carol", pendingConversation.version(), pendingConversation.createdAt(), pendingConversation.updatedAt(),
                AgentConversationEntity.ORG_TASK, pendingId);
        assertEquals("组织任务不存在、已结束或已有轮次",
                reason(() -> orgTasks.validateDispatch(foreignConversation, entity, prod, "carol")));
        // 准入用的是入队时锁定的员工行：这里重新读取
        jdbc.update("UPDATE pm_agent_definition SET enabled=0 WHERE id=?", worker.id());
        var disabled = mapper.findAgent(worker.id());
        assertEquals("数字员工已停用", reason(() -> orgTasks.validateDispatch(pendingConversation, disabled, prod, "carol")));
        jdbc.update("UPDATE pm_agent_definition SET enabled=1 WHERE id=?", worker.id());
        organization.remove(lead.id(), relationBetween(lead, worker).id(), "admin");
        assertEquals("组织关系已解除", reason(() -> orgTasks.validateDispatch(pendingConversation, entity, prod, "carol")));
        // 关系重建后任务指向新的关系
        jdbc.update("UPDATE pm_agent_org_task SET relation_id=? WHERE id=?", relate(lead, worker, null).id(), pendingId);

        // 校验通过：不是归属人的发起人经系统路径给这一轮入队
        var turn = conversations.startPatrolTurn(worker.id(), AgentConversationEntity.ORG_TASK, pendingId, "上级派发：待发任务",
                "内容", "carol", prod);
        assertEquals("carol", turn.run().requestedBy());
        assertNull(turn.run().ownerToken());
        assertEquals(List.of(prod), json.readValue(turn.run().specificationJson(), AgentRunSpec.class).scopes());
        // 会话已有轮次之后再发起：回到原有准入
        assertEquals("受控协作轮次", assertThrows(AccessDeniedException.class, () -> conversations.startPatrolTurn(worker.id(),
                AgentConversationEntity.ORG_TASK, pendingId, "再发一次", "内容", "carol", prod)).getMessage());
    }

    /** 直接写入一条尚未绑定轮次的派发任务和它的会话，用来逐项验证入队时的准入。 */
    private String pendingTask(AgentDefinitionResponse subordinate, String line, String environment, String requestedBy) {
        var relation = relationBetween(lead, subordinate);
        String taskId = UUID.randomUUID().toString();
        String conversationId = UUID.randomUUID().toString();
        var now = utc();
        transaction.executeWithoutResult(status -> {
            mapper.insertConversation(new AgentConversationEntity(conversationId, subordinate.id(), "上级派发：待发任务",
                    null, null, 0, requestedBy, 0, now, now, AgentConversationEntity.ORG_TASK, taskId));
            taskMapper.insert(new AgentOrgTaskEntity(taskId, ASSIGN, relation.id(), lead.id(), subordinate.id(), line, environment,
                    "待发任务", "内容", null, true, null, leadTurn.id(), 1, OPEN, null, null, conversationId, null, requestedBy, now, now));
        });
        return taskId;
    }

    // ---- 结果、回报与对账 ----

    @Test
    void runOutcomeBecomesTheTaskResultAndIsReportedBackToTheSuperior() {
        String taskId = assign(worker, prod, "五分钟内给出对账结论", null, 5, null);
        var running = activate(task(taskId).runId());
        // 还在执行：钩子与对账都不动它
        orgTasks.afterTurn(running.id());
        orgTasks.reconcile();
        assertTrue(task(taskId).open());
        assertNull(task(taskId).reported());

        // 超过截止时间后完成
        clock.advance(6 * 60);
        transaction.executeWithoutResult(status ->
                store.finishChat(running.id(), owner(running.id()), "对账差异已核对，两笔均为通道延迟。", null, null, null));
        orgTasks.afterTurn(running.id());
        var finished = task(taskId);
        assertEquals(SUCCEEDED, finished.status());
        assertEquals("对账差异已核对，两笔均为通道延迟。", finished.resultText());
        assertEquals("SENT", finished.reported());
        assertEquals(utc(), finished.updatedAt());
        // 回报：上级名下一条汇报任务与新会话，发起人是原任务发起链路上的那个人
        var back = reportBackOf(taskId);
        assertNotNull(back);
        String message = """
                【任务结果】
                你派给「保费巡检员」的任务《五分钟内给出对账结论》已完成（超过截止时间）。
                结果：
                对账差异已核对，两笔均为通道延迟。""";
        assertEquals(new AgentOrgTaskEntity(back.id(), REPORT, finished.relationId(), worker.id(), lead.id(), "", "",
                "任务结果：五分钟内给出对账结论", message, null, false, taskId, null, 1, OPEN, null, null,
                back.conversationId(), back.runId(), "admin", utc(), utc()), back);
        var conversation = mapper.findConversation(back.conversationId());
        assertEquals(lead.id(), conversation.agentId());
        assertEquals("任务结果：五分钟内给出对账结论", conversation.title());
        assertEquals(AgentConversationEntity.ORG_REPORT, conversation.source());
        assertEquals(back.id(), conversation.sourceRef());
        assertEquals(List.of(message, ""), messageTexts(back.conversationId()));
        assertEquals("QUEUED", mapper.findRun(back.runId()).status());
        assertEquals("system", auditActor("TASK_FINISHED"));
        assertEquals("system", auditActor("TASK_REPORT_BACK"));

        // 重复触发与对账都只有一次生效；回报开启时一次派发最多两轮运行
        orgTasks.afterTurn(running.id());
        orgTasks.reconcile();
        assertEquals(1, taskMapper.listByAgent(lead.id(), null, 50).stream().filter(task -> taskId.equals(task.originTaskId())).count());
        assertEquals(1L, mapper.countRunsByConversation(task(taskId).conversationId()));
        assertEquals(1L, mapper.countRunsByConversation(back.conversationId()));
    }

    @Test
    void failureCancellationAndLengthLimitsFollowTheRunStatus() {
        // 失败：结果取失败原因，回报写「执行失败」
        String failedId = assign(worker, test, "补查商户对账单", null, null, null);
        fail(failedId, "AI 调用已超时");
        var failed = task(failedId);
        assertEquals(FAILED, failed.status());
        assertEquals("AI 调用已超时", failed.resultText());
        assertEquals("SENT", failed.reported());
        assertEquals("""
                【任务结果】
                你派给「保费巡检员」的任务《补查商户对账单》执行失败。
                原因：
                AI 调用已超时""", reportBackOf(failedId).content());

        // 结果超过 4000 字截断；失败原因超过 1000 字截断；列表摘要取前 500 字
        String longId = assign(worker, prod, "长回复", null, null, false);
        complete(longId, "结".repeat(4500));
        assertEquals(4000, task(longId).resultText().length());
        assertEquals("结".repeat(500), ((Map<?, ?>) item(items(null, null), longId)).get("resultPreview"));
        String errorId = assign(worker, test, "长原因", null, null, null);
        fail(errorId, "因".repeat(2500));
        assertEquals(1000, task(errorId).resultText().length());
        assertTrue(reportBackOf(errorId).content().endsWith("原因：\n" + "因".repeat(1000)));

        // 排队中被停止：不经钩子，由对账补齐，任务置为已停止、没有结果
        String cancelledId = assign(worker, prod, "被停止的任务", null, null, null);
        workbench.cancel(worker.id(), task(cancelledId).runId(), mapper.findRun(task(cancelledId).runId()).version(), "alice");
        assertTrue(task(cancelledId).open());
        orgTasks.reconcile();
        var cancelled = task(cancelledId);
        assertEquals(CANCELLED, cancelled.status());
        assertNull(cancelled.resultText());
        assertEquals("SENT", cancelled.reported());
        assertEquals("""
                【任务结果】
                你派给「保费巡检员」的任务《被停止的任务》已停止。
                结果：
                （没有留下内容）""", reportBackOf(cancelledId).content());
        assertEquals(List.of(cancelledId), items("cancelled", null).stream().map(item -> ((Map<?, ?>) item).get("id")).toList());
    }

    @Test
    void reportBackCanBeTurnedOffOrSkippedWithoutLosingTheResult() {
        // 关闭回报：记为关闭，不产生汇报
        String offId = assign(worker, test, "不需要回报的任务", null, null, false);
        complete(offId, "完成");
        assertEquals("OFF", task(offId).reported());
        assertNull(reportBackOf(offId));
        assertEquals(0L, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_audit WHERE action='TASK_REPORT_BACK'", Long.class));

        // 上级已停用：记为未能发出
        String skippedId = assign(worker, test, "上级停用期间结束的任务", null, null, null);
        var skippedRun = activate(task(skippedId).runId());
        jdbc.update("UPDATE pm_agent_definition SET enabled=0 WHERE id=?", lead.id());
        clock.advance(1);
        transaction.executeWithoutResult(status -> store.finishChat(skippedRun.id(), owner(skippedRun.id()), "停用期间完成", null, null, null));
        orgTasks.afterTurn(skippedRun.id());
        assertEquals(SUCCEEDED, task(skippedId).status());
        assertEquals("停用期间完成", task(skippedId).resultText());
        assertEquals("SKIPPED", task(skippedId).reported());
        assertNull(reportBackOf(skippedId));
        jdbc.update("UPDATE pm_agent_definition SET enabled=1 WHERE id=?", lead.id());

        // 回报发不出（发起人已无 agent:task:operate）：原任务的终态与结果照常保留，只记日志
        String unsentId = assign(worker, test, "发起人失权期间结束的任务", null, null, null);
        var unsentRun = activate(task(unsentId).runId());
        clock.advance(1);
        transaction.executeWithoutResult(status -> store.finishChat(unsentRun.id(), owner(unsentRun.id()), "失权期间完成", null, null, null));
        grants.put(1L, List.of("agent:view", "agent:manage"));
        orgTasks.afterTurn(unsentRun.id());
        grants.put(1L, OWNER_GRANTS);
        var unsent = task(unsentId);
        assertEquals(SUCCEEDED, unsent.status());
        assertEquals("失权期间完成", unsent.resultText());
        assertEquals("SKIPPED", unsent.reported());
        assertNull(reportBackOf(unsentId));
        // 上级仍能用 list_org_tasks 读到结果
        assertEquals("失权期间完成", item(items(null, null), unsentId).get("resultPreview"));
        // 没有组织任务的轮次：钩子什么都不做
        var plain = startTurn(worker, "alice");
        assertDoesNotThrow(() -> orgTasks.afterTurn(plain.id()));
        assertDoesNotThrow(() -> orgTasks.afterTurn("missing"));
        assertNull(orgTasks.taskIdOfRun(plain.id()));
        assertEquals(skippedId, orgTasks.taskIdOfRun(skippedRun.id()));
    }

    @Test
    void aRunCarriesAtMostOneOrgTask() {
        String taskId = assign(worker, prod, "复查对账差异", null, null, null);
        var task = task(taskId);
        var now = utc();
        // 任务表的 run_id 唯一：同一轮次不能再挂第二条任务
        assertThrows(org.springframework.dao.DuplicateKeyException.class, () -> transaction.executeWithoutResult(status ->
                taskMapper.insert(new AgentOrgTaskEntity("duplicate", REPORT, task.relationId(), worker.id(), lead.id(), "", "",
                        "重复挂载", "内容", null, false, taskId, null, 1, OPEN, null, null, null, task.runId(), "admin", now, now))));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_org_task WHERE run_id=?", Integer.class, task.runId()));
    }

    @Test
    void reconcileOnlyTouchesTasksWhoseRunHasEnded() {
        String endedId = assign(worker, prod, "轮次已结束未收尾", null, null, null);
        String runningId = assign(worker, test, "仍在执行", null, null, null);
        String queuedId = assign(third, test, "仍在排队", null, null, null);
        // 服务重启等情况：轮次已到终态而任务未结束
        jdbc.update("UPDATE pm_agent_run SET status='FAILED', error_message='服务重启前已失败' WHERE id=?", task(endedId).runId());
        var running = activate(task(runningId).runId());
        orgTasks.reconcile();
        assertEquals(FAILED, task(endedId).status());
        assertEquals("服务重启前已失败", task(endedId).resultText());
        assertTrue(task(runningId).open());
        assertTrue(task(queuedId).open());
        assertNull(task(runningId).reported());
        // 等待输入、等待资源按失败处理；没有留下原因时写明轮次的原始状态
        jdbc.update("UPDATE pm_agent_run SET status='WAITING_INPUT' WHERE id=?", running.id());
        orgTasks.reconcile();
        assertEquals(FAILED, task(runningId).status());
        assertEquals("轮次未正常结束（WAITING_INPUT）", task(runningId).resultText());
        assertTrue(task(queuedId).open());
    }

    // ---- 列表与清理 ----

    @Test
    void listToolShowsSentAndReceivedTasksAndFeedsTheSettingsPage() {
        clearToken();
        var noToken = assertThrows(IllegalArgumentException.class, () -> orgTasks.listForChatTurn(null, null));
        assertTrue(noToken.getMessage().contains("list_org_tasks 工具只能在数字员工的对话轮次中调用"), noToken.getMessage());
        useToken(leadTurn);
        assertEquals("status 只能是 OPEN、SUCCEEDED、FAILED 或 CANCELLED", reason(() -> orgTasks.listForChatTurn("DONE", null)));
        assertEquals(Map.of("count", 0, "items", List.of()), orgTasks.listForChatTurn(null, null));

        String overdueId = assign(worker, prod, "五分钟内给出对账结论", null, 5, null);
        clock.advance(60);
        String openId = assign(second, other, "复查研发环境", null, null, null);
        assertEquals(false, item(items("open", null), openId).get("overdue"));
        clock.advance(5 * 60);
        assertEquals(true, item(items("OPEN", null), overdueId).get("overdue"));
        complete(overdueId, "对账无差异");
        assertEquals(false, item(items(null, null), overdueId).get("overdue"));

        var listed = orgTasks.listForChatTurn(null, null);
        assertEquals(Set.of("count", "items"), listed.keySet());
        assertEquals(3, listed.get("count"));
        // 按创建时间倒序：回报、研发的派发、已完成的派发
        var back = item(items(null, null), reportBackOf(overdueId).id());
        assertEquals(Set.of("id", "kind", "direction", "counterpart", "scope", "title", "status", "runStatus", "overdue",
                "reportBack", "createdAt", "finishedAt", "resultPreview", "conversationId"), back.keySet());
        assertEquals(java.util.Arrays.asList(REPORT, "RECEIVED", new AgentCounterpartView(worker.id(), "保费巡检员", true), null,
                "任务结果：五分钟内给出对账结论", OPEN, "QUEUED", false, false, clock.instant().toString(), null, null,
                reportBackOf(overdueId).conversationId()),
                java.util.Arrays.asList(back.get("kind"), back.get("direction"), back.get("counterpart"), back.get("scope"), back.get("title"),
                        back.get("status"), back.get("runStatus"), back.get("overdue"), back.get("reportBack"), back.get("createdAt"),
                        back.get("finishedAt"), back.get("resultPreview"), back.get("conversationId")));
        var open = item(items(null, null), openId);
        assertEquals(List.of(ASSIGN, "SENT", new AgentCounterpartView(second.id(), "研发巡检员", true), other, "复查研发环境", OPEN, "QUEUED", false, true),
                List.of(open.get("kind"), open.get("direction"), open.get("counterpart"), open.get("scope"), open.get("title"),
                        open.get("status"), open.get("runStatus"), open.get("overdue"), open.get("reportBack")));
        var done = item(items(null, null), overdueId);
        assertEquals(List.of(ASSIGN, "SENT", SUCCEEDED, "COMPLETED", "对账无差异", clock.instant().toString()),
                List.of(done.get("kind"), done.get("direction"), done.get("status"), done.get("runStatus"), done.get("resultPreview"), done.get("finishedAt")));
        // 条数上限 50、下限 1；状态筛选不分大小写
        assertEquals(3, items(null, 50).size());
        assertEquals(1, items(null, 1).size());
        assertEquals(1, items("SUCCEEDED", null).size());
        assertEquals(2, items("open", null).size());

        // 配置页的近期任务与工具看到的一致
        var views = orgTasks.recentViews(lead.id(), 10);
        assertEquals(3, views.size());
        assertEquals(List.of("RECEIVED", "SENT", "SENT"), views.stream().map(AgentOrgTaskView::direction).toList());
        assertEquals(List.of(back.get("id"), openId, overdueId), views.stream().map(AgentOrgTaskView::id).toList());
        assertEquals(views, organization.organization(lead.id(), "admin").tasks());
        var sent = views.get(2);
        assertEquals(new AgentCounterpartView(worker.id(), "保费巡检员", true), sent.counterpart());
        assertEquals(prod, sent.scope());
        assertEquals("对账无差异", sent.resultPreview());
        assertEquals(1, orgTasks.recentViews(lead.id(), 1).size());

        // 对方一侧看到的是收到
        var workerTurn = useToken(startTurn(worker, "alice"));
        var received = (Map<?, ?>) items("SUCCEEDED", null).getFirst();
        assertEquals(List.of("RECEIVED", new AgentCounterpartView(lead.id(), "巡检负责人", true)),
                List.of(received.get("direction"), received.get("counterpart")));
        // 轮次结束后令牌失效
        transaction.executeWithoutResult(status -> store.finish(workerTurn.id(), owner(workerTurn.id()), "FAILED", null, "已停止"));
        assertThrows(IllegalArgumentException.class, () -> orgTasks.listForChatTurn(null, null));
    }

    @Test
    void deletingAConversationOrAnAgentRemovesItsTasksAndRelations() {
        String taskId = assign(worker, prod, "复查对账差异", null, null, null);
        complete(taskId, "对账无差异");
        var back = reportBackOf(taskId);
        assertEquals(2, taskMapper.listByAgent(lead.id(), null, 50).size());
        // 删除汇报会话：它的任务一并删除，原任务的回报记录保留
        workbench.cancel(lead.id(), back.runId(), mapper.findRun(back.runId()).version(), "admin");
        orgTasks.reconcile();
        assertEquals(CANCELLED, task(back.id()).status());
        var conversation = mapper.findConversation(back.conversationId());
        conversations.delete(lead.id(), conversation.id(), conversation.version(), "admin");
        assertNull(taskMapper.find(back.id()));
        assertEquals("SENT", task(taskId).reported());
        assertEquals(1, taskMapper.listByAgent(lead.id(), null, 50).size());

        // 删除下属：它作为下级的关系、发出或收到的任务一并删除，条数写进删除审计
        var current = workbench.detail(worker.id(), "alice");
        workbench.setEnabled(worker.id(), current.version(), false, "alice");
        workbench.deleteAgent(worker.id(), workbench.detail(worker.id(), "alice").version(), "alice");
        assertNull(mapper.findAgent(worker.id()));
        assertNull(taskMapper.find(taskId));
        assertEquals(List.of(second.id(), third.id()),
                organization.subordinateViews(lead.id()).stream().map(view -> view.agentId()).toList());
        var payload = json.readTree(jdbc.queryForObject(
                "SELECT CAST(payload_json AS VARCHAR) FROM pm_agent_audit WHERE object_type='AGENT' AND action='DELETE' AND object_id=?",
                String.class, worker.id()));
        assertEquals(1, payload.path("deletedOrgRelations").asInt());
        assertEquals(1, payload.path("deletedOrgTasks").asInt());
        // 上级的指引里不再有这名下属
        assertFalse(organization.guideSection(lead.id(), leadTurn.id(), AgentPlatformGuide.Channel.CLI_WITH_MCP).contains("保费巡检员"));
    }

    @Test
    void assignmentNamesTheBusinessLineAsNameAndCodeWhenItsNameIsKnown() {
        orgTasks.setBusinessLineNames(BusinessLineNames.fixed(Map.of("BL000012", "测试业务线")));

        var result = orgTasks.assignForChatTurn(worker.id(), "BL000012", "PROD",
                "复查昨夜对账差异，给出处理建议", "复查对账差异", 30, null);

        assertTrue(messageTexts(task(result.get("taskId").toString()).conversationId()).get(0)
                .contains("业务线与环境：测试业务线（BL000012）/PROD\n"));
        assertEquals(prod, result.get("scope"), "范围仍是编码与环境");
    }
}
