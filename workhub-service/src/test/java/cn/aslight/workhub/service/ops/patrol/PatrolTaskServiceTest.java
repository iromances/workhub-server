package cn.aslight.workhub.service.ops.patrol;

import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentReportRows;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels.MissingCheck;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels.RequiredCheck;
import cn.aslight.workhub.model.ops.signal.PatrolTaskEntity;
import cn.aslight.workhub.service.ops.signal.PatrolSignalTestBase;
import cn.aslight.workhub.service.project.BusinessLineNames;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * 巡检任务的统一记录与缺项计算（REQ-8537152e，T-10、T-11，AC-13）：定时与即时派发的任务记录、应检清单快照、
 * 按报告算缺项的三种情形与边界、对账收口。信号任务的收口在批次服务的测试里。当前时间 2026-12-19T02:00Z。
 */
class PatrolTaskServiceTest extends PatrolSignalTestBase {
    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 19, 2, 0);
    private static final String LINE_SCOPE = "[{\"businessLineCode\":\"" + LINE + "\",\"environmentCode\":\"" + ENV + "\"}]";

    /** 一名有定时的员工：本次计划时间 next，上次执行基线 last。 */
    private static AgentDefinitionEntity scheduled(String id, String scopesJson, LocalDateTime last, LocalDateTime next) {
        AgentDefinitionEntity base = staff(id, "巡检员工" + id, scopesJson);
        return new AgentDefinitionEntity(base.id(), base.name(), base.configurationJson(), true, "owner-" + id, 1, base.createdAt(),
                base.updatedAt(), "CRON", "0 0 * * * ?", "Asia/Shanghai", "RUN_ONCE", true, next, "巡检各业务线", last, 3, null);
    }

    /** 一份报告的 checks：每对参数是一项的 key 与结论。 */
    private ObjectNode reportWithChecks(String... keyOutcome) {
        ObjectNode report = json.createObjectNode();
        var checks = report.putArray("checks");
        for (int index = 0; index < keyOutcome.length; index += 2) checks.addObject().put("key", keyOutcome[index]).put("outcome", keyOutcome[index + 1]);
        return report;
    }

    private void completedTurn(String runId, ObjectNode report) {
        when(agentMapper.findRun(runId)).thenReturn(run(runId, "COMPLETED"));
        when(reportService.findings(runId)).thenReturn(report);
        when(reportMapper.find(runId)).thenReturn(new AgentReportRows.Report("report-" + runId, runId, "agent-1", 2, "INSPECTION",
                "巡检报告", "结论", "评估", "{}", "[]", null, "hash", T0));
    }

    // ---- 应检清单快照与文本 ----

    @Test
    void theSnapshotAndChecklistOnlyContainTheEnabledChecksOfThatLineAndEnvironment() {
        requiredCheck(LINE, ENV, "XXL_JOB_FAILED", true, "{\"job\":\"settle\"}", "截图执行器日志");
        requiredCheck(LINE, ENV, "DISK_USAGE", false);
        requiredCheck(LINE, "TEST", "ONLY_IN_TEST", true);
        requiredCheck(OTHER_LINE, "PROD", "OTHER_LINE_CHECK", true);

        String snapshot = patrolTasks.snapshot(LINE, ENV);
        assertTrue(snapshot.contains("\"XXL_JOB_FAILED\"") && snapshot.contains("\"severity\":\"P1\""));
        assertTrue(snapshot.contains("\"title\":\"检查 XXL_JOB_FAILED\""));
        assertTrue(!snapshot.contains("DISK_USAGE") && !snapshot.contains("ONLY_IN_TEST") && !snapshot.contains("OTHER_LINE_CHECK"));
        assertEquals("[]", patrolTasks.snapshot("BL000099", ENV), "没有启用的检查项时是空数组");

        String text = patrolTasks.checklistText(LINE, ENV);
        assertTrue(text.contains("应检清单：业务线 " + LINE + " 在 " + ENV + " 必须检查下面这些项"));
        assertTrue(text.contains("1. XXL_JOB_FAILED 检查 XXL_JOB_FAILED；参数：{\"job\":\"settle\"}；证据：截图执行器日志"));
        assertTrue(text.contains("逐项写进报告的 checks，key 用给定的编号"));
        assertTrue(text.contains("平台会按这份清单逐项核对缺项"));
        assertTrue(!text.contains("DISK_USAGE") && !text.contains("ONLY_IN_TEST"));
        String test = patrolTasks.checklistText(LINE, "TEST");
        assertTrue(test.contains("1. ONLY_IN_TEST 检查 ONLY_IN_TEST") && !test.contains("XXL_JOB_FAILED"), "只列这个环境的");
        assertEquals("", patrolTasks.checklistText("BL000099", ENV), "没有启用的检查项时不补");
    }

    @Test
    void theChecklistFollowsTheAuthorizedScopesOfTheAgentAndIsEmptyWithoutThem() {
        requiredCheck(LINE, ENV, "A", true);
        requiredCheck(OTHER_LINE, "PROD", "B", true);
        String both = "[{\"businessLineCode\":\"" + LINE + "\",\"environmentCode\":\"" + ENV + "\"},"
                + "{\"businessLineCode\":\"" + OTHER_LINE + "\",\"environmentCode\":\"PROD\"}]";

        String text = patrolTasks.checklistText(staff("agent-9", "巡检员工", both).configurationJson());

        assertTrue(text.contains("业务线 " + LINE + " 在 " + ENV) && text.contains("1. A 检查 A"));
        assertTrue(text.contains("业务线 " + OTHER_LINE + " 在 PROD") && text.contains("1. B 检查 B"));
        assertEquals("", patrolTasks.checklistText(null), "没有配置授权范围：不补清单");
        assertEquals("", patrolTasks.checklistText("{\"scopes\":[]}"));
        assertEquals("", patrolTasks.checklistText("不是 JSON"));
    }

    // ---- 记录 ----

    @Test
    void aScheduledTurnRecordsOneTaskPerAuthorizedScopeWithTheWindowAndDueTime() {
        requiredCheck(LINE, ENV, "A", true);
        LocalDateTime last = T0.minusHours(1);
        LocalDateTime next = T0.minusMinutes(5);
        String both = "[{\"businessLineCode\":\"" + LINE + "\",\"environmentCode\":\"" + ENV + "\"},"
                + "{\"businessLineCode\":\"" + OTHER_LINE + "\",\"environmentCode\":\"PROD\"}]";

        assertEquals(2, patrolTasks.recordScheduled(scheduled("agent-2", both, last, next), "run-s"));

        List<PatrolTaskEntity> tasks = taskMapper.listByRun("run-s");
        assertEquals(2, tasks.size());
        PatrolTaskEntity first = tasks.get(0);
        assertEquals("PT20261219-0001", first.getTaskNo());
        assertEquals(PatrolTaskService.SCHEDULE, first.getTriggerType());
        assertEquals(LINE, first.getBusinessLineCode());
        assertEquals(ENV, first.getEnvironmentCode());
        assertEquals("agent-2", first.getAgentId());
        assertNull(first.getBatchId());
        assertEquals(PatrolTaskService.QUEUED, first.getStatus());
        assertEquals(last, first.getWindowStart(), "数据窗口从上次定时执行开始");
        assertEquals(next, first.getWindowEnd(), "到本次计划时间为止");
        assertEquals(T0.plusMinutes(60), first.getDueAt(), "轮次实际开始后 60 分钟内要交报告");
        assertEquals(T0, first.getCreatedAt());
        assertTrue(first.getRequiredChecksJson().contains("\"A\""), "带上这条线的应检清单快照");
        PatrolTaskEntity second = tasks.get(1);
        assertEquals(OTHER_LINE, second.getBusinessLineCode());
        assertEquals("PT20261219-0002", second.getTaskNo());
        assertEquals("[]", second.getRequiredChecksJson(), "另一条线没有启用的检查项");
    }

    @Test
    void anUnrestrictedAgentGetsOneTaskAndALegacyRunLimitNoLongerLiftsTheDueTime() {
        AgentDefinitionEntity base = scheduled("agent-3", "[]", T0.minusHours(1), null);
        // 员工已没有单轮最长执行时间（REQ-09dc7a9d）：存量配置里残留的 maxRunSeconds 不再抬时限
        AgentDefinitionEntity longRuns = new AgentDefinitionEntity(base.id(), base.name(),
                base.configurationJson().replace("\"maxRunSeconds\":1800", "\"maxRunSeconds\":7200"), true, "owner-agent-3", 1,
                base.createdAt(), base.updatedAt(), "CRON", "0 0 * * * ?", "Asia/Shanghai", "RUN_ONCE", true, null,
                "巡检各业务线", T0.minusHours(1), 3, null);

        assertEquals(1, patrolTasks.recordScheduled(longRuns, "run-long"));

        PatrolTaskEntity task = taskMapper.listByRun("run-long").getFirst();
        assertEquals("*", task.getBusinessLineCode(), "没有授权范围：记成全部范围一条");
        assertEquals("*", task.getEnvironmentCode());
        assertNull(task.getWindowEnd(), "没有计划时间");
        assertEquals(T0.minusHours(1), task.getWindowStart());
        assertEquals(T0.plusMinutes(60), task.getDueAt(), "时限只取配置的 60 分钟");
    }

    @Test
    void aManualTaskUsesTheAssignedScopeAndItsDueTime() {
        requiredCheck(LINE, ENV, "A", true);

        PatrolTaskEntity task = patrolTasks.recordManual("agent-1", new AgentScope(LINE, ENV), "run-m", T0.plusMinutes(90));

        assertEquals(PatrolTaskService.MANUAL, task.getTriggerType());
        assertEquals(LINE + "/" + ENV, task.getBusinessLineCode() + "/" + task.getEnvironmentCode());
        assertEquals("agent-1", task.getAgentId());
        assertEquals(T0.plusMinutes(90), task.getDueAt(), "截止沿用上级给的截止");
        assertEquals(PatrolTaskService.QUEUED, task.getStatus());
        assertNull(task.getWindowStart());
        assertTrue(task.getRequiredChecksJson().contains("\"A\""));
        assertEquals(T0.plusMinutes(60), patrolTasks.recordManual("agent-1", new AgentScope(LINE, ENV), "run-m2", null).getDueAt(),
                "上级没给截止时按默认时限");
    }

    // ---- 缺项：AC-13 的三种情形 ----

    @Test
    void aFailedTurnLeavesEveryRequiredCheckMissing() {
        requiredCheck(LINE, ENV, "A", true);
        requiredCheck(LINE, ENV, "B", true);
        patrolTasks.recordScheduled(scheduled("agent-1", LINE_SCOPE, T0.minusHours(1), T0), "run-f");
        when(agentMapper.findRun("run-f")).thenReturn(failedRun("run-f", "通道不可用"));

        patrolTasks.settle("run-f");

        PatrolTaskEntity task = taskMapper.listByRun("run-f").getFirst();
        assertEquals(PatrolTaskService.FAILED, task.getStatus());
        assertEquals(T0, task.getEndedAt());
        assertEquals(List.of(new MissingCheck("A", "检查 A", "MISSING"), new MissingCheck("B", "检查 B", "MISSING")),
                PatrolCheckJson.missing(task.getMissingJson(), json));
    }

    @Test
    void aCompletedTurnWithoutAFormalReportCountsAsFailed() {
        requiredCheck(LINE, ENV, "A", true);
        patrolTasks.recordScheduled(scheduled("agent-1", LINE_SCOPE, T0.minusHours(1), T0), "run-c");
        when(agentMapper.findRun("run-c")).thenReturn(run("run-c", "COMPLETED"));
        when(reportService.findings("run-c")).thenReturn(null);

        patrolTasks.settle("run-c");

        PatrolTaskEntity task = taskMapper.listByRun("run-c").getFirst();
        assertEquals(PatrolTaskService.FAILED, task.getStatus(), "轮次正常结束但没有正式报告：按失败收口");
        assertNull(task.getReportId());
        assertEquals(List.of(new MissingCheck("A", "检查 A", "MISSING")), PatrolCheckJson.missing(task.getMissingJson(), json));
    }

    @Test
    void checksAbsentFromTheReportOrMarkedNotVerifiedAreMissing() {
        requiredCheck(LINE, ENV, "A", true);
        requiredCheck(LINE, ENV, "B", true);
        requiredCheck(LINE, ENV, "C", true);
        patrolTasks.recordScheduled(scheduled("agent-1", LINE_SCOPE, T0.minusHours(1), T0), "run-p");
        // 报告没有提 A；B 标为未验证；C 查了且不通过（是发现，不是缺项）
        completedTurn("run-p", reportWithChecks("B", "NOT_VERIFIED", "C", "FAIL"));

        patrolTasks.settle("run-p");

        PatrolTaskEntity task = taskMapper.listByRun("run-p").getFirst();
        assertEquals(PatrolTaskService.REPORTED, task.getStatus());
        assertEquals("report-run-p", task.getReportId());
        assertNotNull(task.getEndedAt());
        assertEquals(List.of(new MissingCheck("A", "检查 A", "MISSING"), new MissingCheck("B", "检查 B", "NOT_VERIFIED")),
                PatrolCheckJson.missing(task.getMissingJson(), json));
    }

    @Test
    void aReportCoveringEveryCheckHasNoMissingItems() {
        requiredCheck(LINE, ENV, "A", true);
        requiredCheck(LINE, ENV, "B", true);
        patrolTasks.recordScheduled(scheduled("agent-1", LINE_SCOPE, T0.minusHours(1), T0), "run-ok");
        completedTurn("run-ok", reportWithChecks("A", "PASS", "B", "PARTIAL"));

        patrolTasks.settle("run-ok");

        PatrolTaskEntity task = taskMapper.listByRun("run-ok").getFirst();
        assertEquals(PatrolTaskService.REPORTED, task.getStatus());
        assertNull(task.getMissingJson());
    }

    // ---- 缺项：两个边界 ----

    @Test
    void checksDisabledAfterTheTaskWasCreatedAreNotCounted() {
        requiredCheck(LINE, ENV, "A", true);
        var b = requiredCheck(LINE, ENV, "B", true);
        patrolTasks.recordScheduled(scheduled("agent-1", LINE_SCOPE, T0.minusHours(1), T0), "run-d");
        b.setEnabled(false);
        requiredCheckMapper.update(b);
        when(agentMapper.findRun("run-d")).thenReturn(failedRun("run-d", "x"));

        patrolTasks.settle("run-d");

        PatrolTaskEntity task = taskMapper.listByRun("run-d").getFirst();
        assertEquals(List.of(new MissingCheck("A", "检查 A", "MISSING")), PatrolCheckJson.missing(task.getMissingJson(), json),
                "快照里有 B，但它在收口前被停用：不再计为缺项");
    }

    @Test
    void tasksWithoutRequiredChecksNeverHaveMissingItemsAndSettlingIsIdempotent() {
        patrolTasks.recordScheduled(scheduled("agent-1", LINE_SCOPE, T0.minusHours(1), T0), "run-n");
        when(agentMapper.findRun("run-n")).thenReturn(failedRun("run-n", "x"));
        patrolTasks.settle("run-none");
        patrolTasks.settle(null);

        patrolTasks.settle("run-n");
        patrolTasks.settle("run-n");

        PatrolTaskEntity task = taskMapper.listByRun("run-n").getFirst();
        assertEquals(PatrolTaskService.FAILED, task.getStatus());
        assertNull(task.getMissingJson(), "没有应检项就没有缺项");
        assertEquals(T0, task.getEndedAt());
    }

    // ---- 对账收口 ----

    @Test
    void reconcileClosesTasksWhoseTurnNeverStartedAndRunsQueuedOnes() {
        requiredCheck(LINE, ENV, "A", true);
        patrolTasks.recordScheduled(scheduled("agent-1", LINE_SCOPE, T0.minusHours(1), T0), "run-ghost");
        when(agentMapper.findRun("run-ghost")).thenReturn(null);

        patrolTasks.reconcile();

        assertEquals(PatrolTaskService.QUEUED, taskMapper.listByRun("run-ghost").getFirst().getStatus(), "轮次没起来不到 10 分钟不收口");
        clock.advance(11 * 60);
        patrolTasks.reconcile();

        PatrolTaskEntity ghost = taskMapper.listByRun("run-ghost").getFirst();
        assertEquals(PatrolTaskService.FAILED, ghost.getStatus(), "建了任务但轮次始终没起来：按失败收口");
        assertEquals(List.of(new MissingCheck("A", "检查 A", "MISSING")), PatrolCheckJson.missing(ghost.getMissingJson(), json));

        patrolTasks.recordManual("agent-1", new AgentScope(LINE, ENV), "run-q", null);
        when(agentMapper.findRun("run-q")).thenReturn(run("run-q", "RUNNING"));
        patrolTasks.reconcile();

        assertEquals(PatrolTaskService.RUNNING, taskMapper.listByRun("run-q").getFirst().getStatus(), "排队中的任务轮次已在执行：转为进行中");
    }

    @Test
    void aTurnLeftWaitingForResourceFailsItsTaskOnTheNextReconcileAndStaysFailed() {
        requiredCheck(LINE, ENV, "A", true);
        requiredCheck(LINE, ENV, "B", true);
        patrolTasks.recordScheduled(scheduled("agent-1", LINE_SCOPE, T0.minusHours(1), T0), "run-w");
        when(agentMapper.findRun("run-w")).thenReturn(run("run-w", "WAITING_RESOURCE"));

        patrolTasks.reconcile();
        patrolTasks.reconcile();

        PatrolTaskEntity task = taskMapper.listByRun("run-w").getFirst();
        assertEquals(PatrolTaskService.FAILED, task.getStatus(), "轮次搁置在等待资源：平台不会再动它，任务按失败收口");
        assertEquals(T0, task.getEndedAt(), "重复对账不改写结束时间");
        assertEquals(List.of(new MissingCheck("A", "检查 A", "MISSING"), new MissingCheck("B", "检查 B", "MISSING")),
                PatrolCheckJson.missing(task.getMissingJson(), json));

        patrolTasks.recordManual("agent-1", new AgentScope(LINE, ENV), "run-w2", null);
        when(agentMapper.findRun("run-w2")).thenReturn(run("run-w2", "WAITING_RESOURCE"));
        patrolTasks.settle("run-w2");
        assertEquals(PatrolTaskService.FAILED, taskMapper.listByRun("run-w2").getFirst().getStatus(), "轮次结束钩子直接收口时同样落失败");
    }

    @Test
    void aTurnWaitingForTheUsersAnswerIsNotTreatedAsEnded() {
        patrolTasks.recordManual("agent-1", new AgentScope(LINE, ENV), "run-i", null);
        when(agentMapper.findRun("run-i")).thenReturn(run("run-i", "WAITING_INPUT"));

        patrolTasks.reconcile();

        assertEquals(PatrolTaskService.QUEUED, taskMapper.listByRun("run-i").getFirst().getStatus(), "数字员工在等人回答：任务不收口");
    }

    @Test
    void anAlreadyClosedTaskOnlyGetsItsMissingItems() {
        requiredCheck(LINE, ENV, "A", true);
        PatrolTaskEntity task = patrolTasks.create(PatrolTaskService.SIGNAL, LINE, ENV, "agent-1", 7L, "run-x", null, null, T0.plusMinutes(45));
        taskMapper.updateStatus(task.getId(), PatrolTaskService.FAILED, "run-x", null, null, T0.plusSeconds(1), null);
        when(agentMapper.findRun("run-x")).thenReturn(failedRun("run-x", "起轮次失败"));

        patrolTasks.settle("run-x");

        PatrolTaskEntity stored = taskMapper.listByRun("run-x").getFirst();
        assertEquals(PatrolTaskService.FAILED, stored.getStatus());
        assertEquals(T0.plusSeconds(1), stored.getEndedAt(), "终态与结束时间是别处写的，不改动");
        assertEquals(List.of(new MissingCheck("A", "检查 A", "MISSING")), PatrolCheckJson.missing(stored.getMissingJson(), json));
    }

    @Test
    void theChecklistNamesTheBusinessLineAsNameAndCode() {
        requiredCheck(LINE, ENV, "XXL_JOB_FAILED", true, "{\"job\":\"settle\"}", "截图执行器日志");
        patrolTasks.setBusinessLineNames(BusinessLineNames.fixed(Map.of(LINE, "测试业务线")));

        assertTrue(patrolTasks.checklistText(LINE, ENV)
                .contains("应检清单：业务线 测试业务线（" + LINE + "） 在 " + ENV + " 必须检查下面这些项"));
    }
}
