package cn.aslight.workhub.service.ops.patrol;

import cn.aslight.workhub.service.project.BusinessLineNames;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentEventEntity;
import cn.aslight.workhub.service.agent.FindingDecision;
import cn.aslight.workhub.service.agent.PatrolReportAction;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels.LineReconcile;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels.PatrolReconcileView;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels.RequiredCheck;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels.SuperiorOption;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels.TaskBrief;
import cn.aslight.workhub.model.ops.signal.PatrolTaskEntity;
import cn.aslight.workhub.model.ops.signal.SignalConfigEntity;
import cn.aslight.workhub.service.ops.patrol.PatrolReconcileService.Exceptions;
import cn.aslight.workhub.service.ops.signal.PatrolSignalTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 巡检负责人的对账与例外回报（REQ-8537152e，T-11，AC-14）：常规回报只落库，负责人按定时读到对账事实；
 * 轮次失败与 P0 即时回报、每个任务一次；超时与积压每个对账窗口每个负责人至多一次；
 * 没有上级、上级停用或回报发不出时不回报也不报错。组织关系：巡检负责人 boss-1 → 巡检员工甲 agent-1（BL000012/PROD）。
 * 当前时间 2026-12-19T02:00Z。
 */
class PatrolReconcileServiceTest extends PatrolSignalTestBase {
    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 19, 2, 0);
    private static final String LINE_SCOPE = "[{\"businessLineCode\":\"" + LINE + "\",\"environmentCode\":\"" + ENV + "\"}]";

    private AgentDefinitionEntity inspector;

    @BeforeEach
    void organization() {
        inspector = scheduled(LINE_SCOPE);
        when(agentMapper.findAgent("boss-1")).thenReturn(staff("boss-1", "巡检负责人", "[]"));
        when(agentMapper.findAgent("agent-1")).thenReturn(inspector);
        var relation = relation("rel-1", "boss-1", "agent-1", "");
        when(relationMapper.listSubordinates("boss-1")).thenReturn(List.of(relation));
        when(relationMapper.listSuperiors("agent-1")).thenReturn(List.of(relation));
        when(relationMapper.listAll()).thenReturn(List.of(relation));
        when(relationMapper.listByLine(LINE)).thenReturn(List.of(relation));
        when(orgTaskService.platformReport(anyString(), anyString(), anyString(), anyString(), anyString(), anyString())).thenReturn("report-run");
        enableLine(LINE, ENV, "agent-1", false);
        merge.ingest(); // 第一次运行只建立水位
    }

    private static AgentDefinitionEntity scheduled(String scopesJson) {
        AgentDefinitionEntity base = staff("agent-1", "巡检员工甲", scopesJson);
        return new AgentDefinitionEntity(base.id(), base.name(), base.configurationJson(), true, "owner-agent-1", 1, base.createdAt(),
                base.updatedAt(), "CRON", "0 * * * * ?", "Asia/Shanghai", "RUN_ONCE", true, T0, "巡检各业务线", T0.minusHours(1), 3);
    }

    /** 记一条定时任务并让它的轮次以失败结束。 */
    private PatrolTaskEntity failedTask(String runId) {
        patrolTasks.recordScheduled(scheduled(LINE_SCOPE), runId);
        when(agentMapper.findRun(runId)).thenReturn(failedRun(runId, "通道不可用"));
        patrolTasks.settle(runId);
        return taskMapper.listByRun(runId).getFirst();
    }

    // ---- 对账视图 ----

    @Test
    void theViewCountsWhatWasDueReportedMissingAndFailedForEachLine() {
        requiredCheck(LINE, ENV, "A", true);
        PatrolTaskEntity done = patrolTasks.recordManual("agent-1", new AgentScope(LINE, ENV), "run-done", null);
        ObjectNode report = json.createObjectNode();
        report.putArray("checks").addObject().put("key", "SOMETHING_ELSE").put("outcome", "PASS");
        when(agentMapper.findRun("run-done")).thenReturn(run("run-done", "COMPLETED"));
        when(reportService.findings("run-done")).thenReturn(report);
        patrolTasks.settle("run-done");
        patrolTasks.recordScheduled(scheduled(LINE_SCOPE), "run-late");
        patrolTasks.recordScheduled(scheduled(LINE_SCOPE), "run-open");
        when(agentMapper.findRun("run-late")).thenReturn(run("run-late", "QUEUED"));
        pendingIncidents(2);
        clock.advance(7200);

        PatrolReconcileView view = patrolReconcile.view("boss-1", 4);

        assertEquals("boss-1", view.superiorAgentId());
        assertEquals("巡检负责人", view.superiorName());
        assertEquals(4, view.windowHours());
        assertEquals(T0.plusHours(2).minusHours(4), view.since());
        assertEquals(T0.plusHours(2), view.asOf());
        assertEquals(1, view.lines().size());
        LineReconcile line = view.lines().getFirst();
        assertEquals(LINE, line.businessLineCode());
        assertEquals(ENV, line.environmentCode());
        assertEquals("agent-1", line.subordinateAgentId());
        assertEquals("巡检员工甲", line.subordinateName());
        assertEquals(List.of(new RequiredCheck("A", "检查 A", "P1")), line.requiredChecks());
        assertTrue(line.schedule().startsWith("CRON 0 * * * * ?"), line.schedule());
        assertEquals(2, line.scheduledTasks());
        assertEquals(1, line.reportedTasks());
        assertEquals(List.of(done.getTaskNo()), line.missing().stream().map(TaskBrief::taskNo).toList(), "报告没提 A：已交但有缺项");
        assertEquals(2, line.failedOrOverdue().size(), "两条过了截止时间还没交报告的定时任务");
        assertEquals(2, line.activeIncidents());
        assertEquals(2, line.pendingIncidents());
        assertEquals(0, line.unfinishedBatches());
        assertEquals(0, line.openTickets());
        assertFalse(line.backlog());
    }

    @Test
    void theViewDefaultsToTheConfiguredWindowAndRejectsUnknownAgents() {
        assertEquals(24, patrolReconcile.view("boss-1", null).windowHours());
        assertEquals(1, patrolReconcile.view("boss-1", 0).windowHours(), "窗口至少一小时");
        assertEquals(24 * 30, patrolReconcile.view("boss-1", 9999).windowHours(), "窗口至多三十天");
        assertThrows(IllegalArgumentException.class, () -> patrolReconcile.view("nobody", null), "不是任何人的负责人、也不是员工：报错");
    }

    @Test
    void reconcileTextIsEmptyWithoutSubordinatesAndSummarizesEachLineOtherwise() {
        when(relationMapper.listSubordinates("lonely")).thenReturn(List.of());
        assertEquals("", patrolReconcile.reconcileText("lonely"), "不是任何人的上级：不附对账");

        String quiet = patrolReconcile.reconcileText("boss-1");
        assertTrue(quiet.contains("【巡检对账】平台按最近 24 小时算好的事实"));
        assertTrue(quiet.contains("业务线 " + LINE + "/" + ENV + "（下属：巡检员工甲）：应交检查 0 项"));
        assertTrue(quiet.contains("窗口内定时 0 次，已交报告 0 次；缺项 0 次；失败或超时 0 次"));
        assertFalse(quiet.contains("事件积压"));

        requiredCheck(LINE, ENV, "A", true);
        patrolTasks.recordScheduled(scheduled(LINE_SCOPE), "run-late");
        PatrolTaskEntity late = taskMapper.listByRun("run-late").getFirst();
        PatrolTaskEntity failed = failedTask("run-f");
        clock.advance(90 * 60);

        String text = patrolReconcile.reconcileText("boss-1");

        assertTrue(text.contains("应交检查 1 项"));
        assertTrue(text.contains("窗口内定时 2 次，已交报告 0 次；缺项 0 次；失败或超时 2 次"));
        assertTrue(text.contains("· 超时或失败 " + late.getTaskNo() + "（定时巡检，状态 QUEUED）"), text);
        assertTrue(text.contains("· 超时或失败 " + failed.getTaskNo() + "（定时巡检，状态 FAILED）"), text);
        assertTrue(text.contains("用 assign_subordinate_task 派发"));
    }

    @Test
    void superiorsListsTheAgentsThatHaveSubordinates() {
        assertEquals(List.of(new SuperiorOption("boss-1", "巡检负责人", true, 1)), patrolReconcile.superiors());

        when(relationMapper.listAll()).thenReturn(List.of(relation("rel-1", "boss-1", "agent-1", ""),
                relation("rel-2", "boss-1", "agent-2", LINE), relation("rel-3", "deleted-boss", "agent-3", "")));

        assertEquals(2, patrolReconcile.superiors().getFirst().subordinates(), "同一名负责人的多条关系算在一起");
        assertEquals(1, patrolReconcile.superiors().size(), "已删除的员工不列");
    }

    // ---- 即时回报 ----

    @Test
    void aFailedTurnIsReportedAtOnceAndOnlyOnce() {
        PatrolTaskEntity task = failedTask("run-f");

        assertEquals(new Exceptions(1, 0, 0), patrolReconcile.reportExceptions());

        verify(orgTaskService).platformReport(eq("boss-1"), eq("agent-1"), eq("rel-1"), eq(LINE),
                eq("[巡检例外] 下属轮次失败：巡检员工甲"),
                contains("没有正常结束。\n原因：通道不可用\n请判断是否需要重新派发或升级给人"));
        assertEquals(T0, taskMapper.findById(task.getId()).getExceptionReportedAt());
        assertEquals(T0, taskMapper.findById(task.getId()).getExceptionCheckedAt(), "回报了也算检查完了");
        assertEquals(new Exceptions(0, 0, 0), patrolReconcile.reportExceptions(), "回报过的任务不再回报");
        verify(orgTaskService, times(1)).platformReport(any(), any(), any(), any(), any(), any());
        verify(coordinator).drain();
    }

    @Test
    void aTaskWhoseTurnNeverStartedIsReportedAsFailed() {
        PatrolTaskEntity task = patrolTasks.create(PatrolTaskService.SIGNAL, LINE, ENV, "agent-1", 9L, null, null, null, T0.plusMinutes(45));
        taskMapper.updateStatus(task.getId(), PatrolTaskService.FAILED, null, null, null, T0.plusSeconds(1), null);

        assertEquals(new Exceptions(1, 0, 0), patrolReconcile.reportExceptions());

        verify(orgTaskService).platformReport(eq("boss-1"), eq("agent-1"), eq("rel-1"), eq(LINE), eq("[巡检例外] 下属轮次失败：巡检员工甲"),
                contains("原因：轮次没有启动"));
    }

    @Test
    void aP0FindingIsReportedAtOnceWhileLowerLevelsAndResolvedOnesAreNot() {
        patrolTasks.recordScheduled(scheduled(LINE_SCOPE), "run-p0");
        when(agentMapper.findRun("run-p0")).thenReturn(run("run-p0", "COMPLETED"));
        when(reportService.findings("run-p0")).thenReturn(findings("支付网关全部超时", "P0", "OPEN", "sig-1"));
        commitFinding("run-p0", ENV, "P0", "sig-1");
        patrolTasks.settle("run-p0");
        patrolTasks.recordScheduled(scheduled(LINE_SCOPE), "run-p1");
        when(agentMapper.findRun("run-p1")).thenReturn(run("run-p1", "COMPLETED"));
        when(reportService.findings("run-p1")).thenReturn(findings("某接口偶发超时", "P1", "OPEN", "sig-2"));
        commitFinding("run-p1", ENV, "P1", "sig-2");
        patrolTasks.settle("run-p1");
        patrolTasks.recordScheduled(scheduled(LINE_SCOPE), "run-old");
        when(agentMapper.findRun("run-old")).thenReturn(run("run-old", "COMPLETED"));
        when(reportService.findings("run-old")).thenReturn(findings("早已修复的故障", "P0", "RESOLVED", "sig-3"));
        patrolTasks.settle("run-old");

        assertEquals(new Exceptions(1, 0, 0), patrolReconcile.reportExceptions());

        verify(orgTaskService).platformReport(eq("boss-1"), eq("agent-1"), eq("rel-1"), eq(LINE), eq("[巡检例外] P0 发现：支付网关全部超时"),
                contains("请核对值班通知回执和关联工单。\n发现：支付网关全部超时\n签名：sig-1"));
        // 检查过、无需回报的任务打的是「已检查」，不是「已回报」：之后不再每轮重查它的报告，页面上也不会显示成已回报
        assertEquals(T0, taskMapper.listByRun("run-p0").getFirst().getExceptionReportedAt(), "有 P0 的任务回报了");
        for (String runId : List.of("run-p1", "run-old")) {
            PatrolTaskEntity task = taskMapper.listByRun(runId).getFirst();
            assertNotNull(task.getExceptionCheckedAt(), runId);
            assertNull(task.getExceptionReportedAt(), runId + " 没有可回报的例外");
        }
        assertEquals(0, taskMapper.listUnhandled(T0.plusYears(1), 500).size(), "没有待处理的任务");
    }

    @Test
    void aCleanReportIsCheckedWithoutBeingMarkedReported() {
        patrolTasks.recordScheduled(scheduled(LINE_SCOPE), "run-clean");
        when(agentMapper.findRun("run-clean")).thenReturn(run("run-clean", "COMPLETED"));
        when(reportService.findings("run-clean")).thenReturn(json.createObjectNode());
        patrolTasks.settle("run-clean");

        assertEquals(new Exceptions(0, 0, 0), patrolReconcile.reportExceptions());

        verify(orgTaskService, never()).platformReport(any(), any(), any(), any(), any(), any());
        PatrolTaskEntity task = taskMapper.listByRun("run-clean").getFirst();
        assertNull(task.getExceptionReportedAt(), "正常交了报告、没有缺项：没有向负责人回报过");
        assertEquals(nowUtc(), task.getExceptionCheckedAt(), "但检查过了，之后的轮次不再看它");
        assertEquals(0, taskMapper.listUnhandled(T0.plusYears(1), 500).size());
    }

    @Test
    void uncommittedPendingOrOtherEnvironmentP0CannotReachTheSupervisor() {
        for (var id : List.of("pending", "unknown", "other", "missing")) {
            patrolTasks.recordScheduled(scheduled(LINE_SCOPE), id);
            when(agentMapper.findRun(id)).thenReturn(run(id, "COMPLETED"));
            var report = findings("待核实", "P0", "unknown".equals(id) ? "UNKNOWN" : "OPEN", "sig-1");
            if ("pending".equals(id)) ((ObjectNode) report.path("findings").get(0)).put("verificationStatus", "UNVERIFIED");
            when(reportService.findings(id)).thenReturn(report);
            if (!"missing".equals(id)) commitFinding(id, "other".equals(id) ? "SIT" : ENV, "P0", "sig-1");
            patrolTasks.settle(id);
        }
        assertEquals(new Exceptions(0, 0, 0), patrolReconcile.reportExceptions());
        verify(orgTaskService, never()).platformReport(any(), any(), any(), any(), any(), any());
    }

    private void commitFinding(String id, String env, String severity, String signature) {
        var action = new PatrolReportAction("f1", new AgentScope(LINE, env), signature, FindingDecision.Outcome.OPEN,
                severity, 1L, null, T0);
        when(agentMapper.findEventByKey(id, PatrolReportAction.EVENT_KEY)).thenReturn(new AgentEventEntity("event", id,
                PatrolReportAction.EVENT_KEY, 1, "REPORT_TICKETS_INGESTED",
                json.writeValueAsString(Map.of("actions", List.of(action))), "agent-runtime", T0));
    }

    private ObjectNode findings(String title, String severity, String disposition, String signature) {
        ObjectNode report = json.createObjectNode();
        report.putArray("findings").addObject().put("domain", "SYSTEM_ALERT")
                .put("key", "f1").put("verificationStatus", "VERIFIED").put("title", title).put("severity", severity).put("disposition", disposition)
                .put("signature", signature);
        return report;
    }

    // ---- 汇总回报 ----

    @Test
    void anOverdueTaskIsDigestedOncePerWindow() {
        requiredCheck(LINE, ENV, "A", true);
        patrolTasks.recordScheduled(scheduled(LINE_SCOPE), "run-late");
        PatrolTaskEntity late = taskMapper.listByRun("run-late").getFirst();
        when(agentMapper.findRun("run-late")).thenReturn(run("run-late", "QUEUED"));
        clock.advance(90 * 60); // 计划时间后 60 分钟要交报告，现在过了
        when(orgTaskMapper.countReportsToSince(eq("boss-1"), eq("[巡检对账]"), any())).thenReturn(0L, 1L, 0L);

        assertEquals(new Exceptions(0, 1, 0), patrolReconcile.reportExceptions());
        verify(orgTaskService).platformReport(eq("boss-1"), eq("agent-1"), eq("rel-1"), eq(LINE), eq("[巡检对账] 超时、缺项与积压"),
                contains(late.getTaskNo() + "：巡检员工甲 定时巡检，业务线 " + LINE + "/" + ENV + "，状态 QUEUED，截止 " + T0.plusMinutes(60)));
        assertEquals(T0.plusMinutes(90), taskMapper.findById(late.getId()).getExceptionReportedAt());

        // 窗口内又出现一个超时任务：不单独再报，留到下一个窗口
        PatrolTaskEntity second = patrolTasks.create(PatrolTaskService.SCHEDULE, LINE, ENV, "agent-1", null, "run-late-2", null, null,
                nowUtc().minusMinutes(1));
        assertEquals(new Exceptions(0, 0, 0), patrolReconcile.reportExceptions());
        assertNull(taskMapper.findById(second.getId()).getExceptionReportedAt(), "被窗口压下的留到下一轮再看");
        assertNull(taskMapper.findById(second.getId()).getExceptionCheckedAt(), "也还没检查完");

        clock.advance(25 * 3600);
        assertEquals(new Exceptions(0, 1, 0), patrolReconcile.reportExceptions());
        verify(orgTaskService).platformReport(eq("boss-1"), eq("agent-1"), eq("rel-1"), eq(LINE), eq("[巡检对账] 超时、缺项与积压"),
                contains(second.getTaskNo()));
        assertNotNull(taskMapper.findById(second.getId()).getExceptionReportedAt());
    }

    @Test
    void aReportWithMissingItemsIsHeldUntilTheDeadlinePasses() {
        requiredCheck(LINE, ENV, "A", true);
        patrolTasks.recordScheduled(scheduled(LINE_SCOPE), "run-done");
        PatrolTaskEntity done = taskMapper.listByRun("run-done").getFirst();
        when(agentMapper.findRun("run-done")).thenReturn(run("run-done", "COMPLETED"));
        when(reportService.findings("run-done")).thenReturn(json.createObjectNode());
        patrolTasks.settle("run-done");

        assertEquals(new Exceptions(0, 0, 0), patrolReconcile.reportExceptions(), "刚交的报告有缺项但还没过截止时间：不算超时");
        assertNull(taskMapper.findById(done.getId()).getExceptionCheckedAt(), "也不打标：过了截止时间还没补上再汇总回报");
        clock.advance(61 * 60);
        when(orgTaskMapper.countReportsToSince(eq("boss-1"), eq("[巡检对账]"), any())).thenReturn(0L);

        assertEquals(new Exceptions(0, 1, 0), patrolReconcile.reportExceptions());
        verify(orgTaskService).platformReport(eq("boss-1"), eq("agent-1"), eq("rel-1"), eq(LINE), eq("[巡检对账] 超时、缺项与积压"),
                contains("缺项 A 检查 A"));
    }

    @Test
    void aBacklogIsDigestedEvenWithoutOverdueTasks() {
        SignalConfigEntity config = configMapper.find(LINE, ENV);
        config.setBacklogThreshold(2);
        configMapper.update(config);
        pendingIncidents(3);
        when(orgTaskMapper.countReportsToSince(eq("boss-1"), eq("[巡检对账]"), any())).thenReturn(0L);

        assertEquals(new Exceptions(0, 1, 0), patrolReconcile.reportExceptions());

        verify(orgTaskService).platformReport(eq("boss-1"), eq("agent-1"), eq("rel-1"), eq(LINE), anyString(),
                contains("业务线 " + LINE + "/" + ENV + " 有 3 个事件等待核实，超过积压阈值"));
        assertTrue(patrolReconcile.view("boss-1", null).lines().getFirst().backlog());
        assertTrue(patrolReconcile.reconcileText("boss-1").contains("事件积压已超过阈值"));
    }

    // ---- 不回报的情形 ----

    @Test
    void subordinatesWithoutASuperiorAreNotReportedAndNothingFails() {
        when(relationMapper.listSuperiors("agent-1")).thenReturn(List.of());
        when(relationMapper.listAll()).thenReturn(List.of());
        PatrolTaskEntity task = failedTask("run-f");

        assertEquals(new Exceptions(0, 0, 1), patrolReconcile.reportExceptions());

        verify(orgTaskService, never()).platformReport(any(), any(), any(), any(), any(), any());
        assertNotNull(taskMapper.findById(task.getId()).getExceptionCheckedAt(), "没处可报的不再重试");
        assertNull(taskMapper.findById(task.getId()).getExceptionReportedAt(), "没有回报过，就不显示成已回报");
    }

    @Test
    void aDisabledSuperiorOrAFullInboxIsCountedAsUnreportedWithoutFailing() {
        when(agentMapper.findAgent("boss-1")).thenReturn(new AgentDefinitionEntity("boss-1", "巡检负责人", "{}", false, "owner-boss-1",
                1, T0.minusDays(1), T0.minusDays(1)));
        PatrolTaskEntity first = failedTask("run-f");

        assertEquals(new Exceptions(0, 0, 1), patrolReconcile.reportExceptions(), "上级已停用：发不出");
        assertNotNull(taskMapper.findById(first.getId()).getExceptionCheckedAt());
        assertNull(taskMapper.findById(first.getId()).getExceptionReportedAt());

        when(agentMapper.findAgent("boss-1")).thenReturn(staff("boss-1", "巡检负责人", "[]"));
        when(orgTaskService.platformReport(any(), any(), any(), any(), any(), any())).thenReturn(null);
        PatrolTaskEntity second = failedTask("run-g");

        assertEquals(new Exceptions(0, 0, 1), patrolReconcile.reportExceptions(), "回报发不出（上级启用但没有归属人）：不记已回报");
        assertNotNull(taskMapper.findById(second.getId()).getExceptionCheckedAt());
        assertNull(taskMapper.findById(second.getId()).getExceptionReportedAt());
    }

    @Test
    void manualTasksAreNeverReportedHere() {
        PatrolTaskEntity overdue = patrolTasks.recordManual("agent-1", new AgentScope(LINE, ENV), "run-m", nowUtc().minusMinutes(5));
        PatrolTaskEntity failed = patrolTasks.recordManual("agent-1", new AgentScope(LINE, ENV), "run-m2", null);
        when(agentMapper.findRun("run-m2")).thenReturn(failedRun("run-m2", "x"));
        patrolTasks.settle("run-m2");
        assertTrue(overdue.getDueAt().isBefore(nowUtc()));
        assertEquals(PatrolTaskService.FAILED, taskMapper.findById(failed.getId()).getStatus());

        assertEquals(new Exceptions(0, 0, 0), patrolReconcile.reportExceptions());

        verify(orgTaskService, never()).platformReport(any(), any(), any(), any(), any(), any());
        // 即时派发的任务有自己的回报，这里不打标：视图里照常能看到
        assertEquals(2, patrolReconcile.view("boss-1", null).lines().getFirst().failedOrOverdue().size());
    }

    @Test
    void theReconcileTextTheUrgentReportAndTheDigestNameTheBusinessLineAsNameAndCode() {
        patrolReconcile.setBusinessLineNames(BusinessLineNames.fixed(Map.of(LINE, "测试业务线")));
        String label = "测试业务线（" + LINE + "）";

        assertTrue(patrolReconcile.reconcileText("boss-1").contains("业务线 " + label + "/" + ENV + "（下属：巡检员工甲）："));

        failedTask("run-f");
        assertEquals(new Exceptions(1, 0, 0), patrolReconcile.reportExceptions());
        verify(orgTaskService).platformReport(eq("boss-1"), eq("agent-1"), eq("rel-1"), eq(LINE), eq("[巡检例外] 下属轮次失败：巡检员工甲"),
                contains("，业务线 " + label + "/" + ENV + "，没有正常结束。\n原因：通道不可用"));

        patrolTasks.recordScheduled(scheduled(LINE_SCOPE), "run-late");
        when(agentMapper.findRun("run-late")).thenReturn(run("run-late", "QUEUED"));
        clock.advance(90 * 60);
        when(orgTaskMapper.countReportsToSince(eq("boss-1"), eq("[巡检对账]"), any())).thenReturn(0L);
        assertEquals(new Exceptions(0, 1, 0), patrolReconcile.reportExceptions());
        verify(orgTaskService).platformReport(eq("boss-1"), eq("agent-1"), eq("rel-1"), eq(LINE), eq("[巡检对账] 超时、缺项与积压"),
                contains("，业务线 " + label + "/" + ENV + "，状态 QUEUED"));
    }
}
