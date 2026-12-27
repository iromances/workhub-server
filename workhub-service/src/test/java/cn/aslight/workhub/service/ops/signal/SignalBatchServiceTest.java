package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.service.project.BusinessLineNames;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels.MissingCheck;
import cn.aslight.workhub.model.ops.signal.PatrolTaskEntity;
import cn.aslight.workhub.service.ops.patrol.PatrolCheckJson;
import cn.aslight.workhub.model.ops.signal.SignalBatchEntity;
import cn.aslight.workhub.model.ops.signal.SignalBatchItemEntity;
import cn.aslight.workhub.model.ops.signal.SignalIncidentEntity;
import cn.aslight.workhub.model.ticket.IterationTicketEntity;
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
 * 批次收口（REQ-8537152e，T-07、T-08）：轮次结束后把报告结论写回事件、重派与转人工、失败批次的兜底通报、
 * 排队与运行中的批次不兜底。该线已启用并打开直通开关，值班人 oncall-a 是平台启用用户。
 */
class SignalBatchServiceTest extends PatrolSignalTestBase {
    private static final String FALLBACK_TITLE = "信号核实需要人工处理";

    @BeforeEach
    void lineIsReady() {
        enableLine(LINE, ENV, "agent-1", true);
        wireTurnStarter();
        deliverToOncall();
        merge.ingest(); // 第一次运行只建立水位
    }

    /** 派出一批（攒批窗口已到），批次绑在 run-1 上。 */
    private SignalBatchEntity dispatchedBatch(int incidents) {
        pendingIncidents(incidents);
        clock.advance(61);
        assertEquals(1, dispatch.dispatch().batches());
        return unfinishedBatch();
    }

    private void verifyFallback(String content, long batchId, int times) {
        verify(notifications, times(times)).createSystemNotification(eq("oncall-a"), anyString(), contains(FALLBACK_TITLE),
                contains(content), eq(LINE), eq(ENV), eq("BATCH_FALLBACK:" + batchId));
    }

    @Test
    void anUnresolvedIncidentThatCameBackWithinADayIsNotStoppedWhenTheBatchSettles() {
        // 前一轮需明确解决，随后同一问题才进入复现。
        String message = "订单 123 扣款失败";
        jdbc.update("UPDATE ops_patrol_signal_config SET enabled = 0 WHERE business_line_code = ?", LINE);
        signal(LINE, SERVICE, "cn.demo.PayService", message, STACK, null);
        merge.ingest();
        queries.resolve(incidentMapper.list(LINE, ENV, null, null, null, null, 1, 0).getFirst().getId(), "已解决", "ops");
        clock.advance(31 * 60);
        merge.ingest();
        signal(LINE, SERVICE, "cn.demo.PayService", message, STACK, null);
        merge.ingest();
        long secondId = incidentMapper.list(LINE, ENV, null, null, null, null, 1, 0).getFirst().getId();
        assertEquals(2, count("ops_signal_incident"));

        // 重新启用后再来一条：第二段是新问题、待派；另备一个只出现过一次的事件作对照
        jdbc.update("UPDATE ops_patrol_signal_config SET enabled = 1 WHERE business_line_code = ?", LINE);
        signal(LINE, SERVICE, "cn.demo.PayService", message, STACK, null);
        distinctSignal(7, "订单 700 扣款失败");
        merge.ingest();
        clock.advance(61);
        assertEquals(1, dispatch.dispatch().batches());
        SignalBatchEntity batch = unfinishedBatch();
        List<SignalIncidentEntity> members = incidentMapper.listByBatch(batch.getId());
        assertEquals(2, members.size());
        reportCovering(members, "OPEN");
        when(agentMapper.findRun("run-1")).thenReturn(run("run-1", "COMPLETED"));

        clock.advance(40 * 60); // 核实期间没有新信号，早就超过了停止时间
        batchService.afterTurn("run-1");

        SignalIncidentEntity cameBack = incidentMapper.findById(secondId);
        assertEquals(SignalSupport.ACTIVE, cameBack.getStatus(), "24 小时内回来过的事件不按停止时间停下来");
        assertTrue(cameBack.getPendingDispatch(), "仍未解决：隔重派间隔再派");
        for (SignalIncidentEntity member : members) {
            if (member.getId() == secondId) continue;
            assertEquals(SignalSupport.ACTIVE, incidentMapper.findById(member.getId()).getStatus(), "只出现过一次的 ELK 也保留");
        }
    }

    @Test
    void resolvedFindingsOnlyVerifyTheFingerprintAndDoNotStopElk() {
        SignalBatchEntity batch = dispatchedBatch(2);
        List<SignalIncidentEntity> members = incidentMapper.listByBatch(batch.getId());
        reportCovering(members, "RESOLVED");
        when(agentMapper.findRun("run-1")).thenReturn(run("run-1", "COMPLETED"));

        // 轮次结束钩子的顺序：先收口批次，再由巡检任务按报告算缺项并落终态
        batchService.afterTurn("run-1");
        assertEquals(SignalSupport.BATCH_QUEUED, taskMapper.findByBatchId(batch.getId()).getStatus(), "批次收口不动有报告的任务");
        patrolTasks.settle("run-1");

        SignalBatchEntity stored = batchMapper.findById(batch.getId());
        assertEquals(SignalSupport.BATCH_REPORTED, stored.getStatus(), "有正式报告的批次记为已出报告");
        assertNotNull(stored.getEndedAt());
        assertTrue(stored.getResultSummary().contains("信号核实报告"));
        assertNull(stored.getFailureReason());
        for (SignalIncidentEntity member : members) {
            SignalIncidentEntity incident = incidentMapper.findById(member.getId());
            assertEquals(SignalSupport.ACTIVE, incident.getStatus(), "报告不改变 ELK 事件状态");
            assertFalse(incident.getPendingDispatch());
            assertNull(incident.getNextDispatchAt());
            assertNull(incident.getCurrentBatchId());
            assertEquals(batch.getId(), incident.getLastBatchId());
            assertEquals(SignalSupport.RESULT_RESOLVED, incident.getVerificationResult());
            assertTrue(incident.getVerificationSummary().contains("发现 e"), "结论取报告里那条发现");
            assertEquals(1, dictionaryMapper.find(LINE, ENV, SERVICE, incident.getFingerprint()).getVerifiedCount());
        }
        List<SignalBatchItemEntity> items = batchMapper.listItems(batch.getId());
        assertEquals("e1", items.get(0).getFindingKey());
        assertEquals("e2", items.get(1).getFindingKey());
        PatrolTaskEntity task = taskMapper.findByBatchId(batch.getId());
        assertEquals(SignalSupport.BATCH_REPORTED, task.getStatus(), "任务收口后记为已出报告");
        assertNotNull(task.getEndedAt());
        assertNull(task.getMissingJson(), "报告没有提应检清单，而这条线没有配应检项：没有缺项");
        verify(audit).operation(eq("system"), anyString(), eq("SIGNAL_BATCH_FINISH"), eq("SIGNAL_BATCH"),
                eq(String.valueOf(batch.getId())), any(), any(), any(), any(), any());
        verify(notifications, never()).createSystemNotification(anyString(), anyString(), contains(FALLBACK_TITLE),
                anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void theTaskRecordsWhichRequiredChecksTheReportDidNotCover() {
        requiredCheck(LINE, ENV, "XXL_JOB_FAILED", true);
        requiredCheck(LINE, ENV, "DISK_USAGE", true);
        SignalBatchEntity batch = dispatchedBatch(1);
        List<SignalIncidentEntity> members = incidentMapper.listByBatch(batch.getId());
        ObjectNode findings = (ObjectNode) reportCovering(members, "OPEN");
        var checks = json.createArrayNode();
        checks.addObject().put("key", "DISK_USAGE").put("outcome", "PASS");
        findings.set("checks", checks);
        when(agentMapper.findRun("run-1")).thenReturn(run("run-1", "COMPLETED"));

        batchService.afterTurn("run-1");
        patrolTasks.settle("run-1");
        LocalDateTime endedAt = taskMapper.findByBatchId(batch.getId()).getEndedAt();
        patrolTasks.settle("run-1");

        PatrolTaskEntity task = taskMapper.findByBatchId(batch.getId());
        assertEquals(SignalSupport.BATCH_REPORTED, task.getStatus());
        assertEquals(endedAt, task.getEndedAt(), "重复收口不改写结束时间");
        assertEquals(List.of(new MissingCheck("XXL_JOB_FAILED", "检查 XXL_JOB_FAILED", "MISSING")),
                PatrolCheckJson.missing(task.getMissingJson(), json), "报告的 checks 里没有的项记为缺项");
    }

    @Test
    void aFailedBatchLeavesItsTaskFailedWithoutWaitingForTheTurnHook() {
        SignalBatchEntity batch = dispatchedBatch(1);
        when(agentMapper.findRun("run-1")).thenReturn(failedRun("run-1", "通道不可用"));

        batchService.afterTurn("run-1");

        PatrolTaskEntity task = taskMapper.findByBatchId(batch.getId());
        assertEquals(SignalSupport.BATCH_FAILED, task.getStatus(), "失败的批次不等任务收口，直接落失败");
        assertNotNull(task.getEndedAt());
        assertEquals("run-1", task.getRunId());
    }

    @Test
    void unresolvedFindingsWithoutATicketLeaveTheIncidentWaitingForARedispatch() {
        SignalBatchEntity batch = dispatchedBatch(1);
        long incidentId = incidentMapper.listByBatch(batch.getId()).getFirst().getId();
        reportCovering(incidentMapper.listByBatch(batch.getId()), "OPEN");

        batchService.settle(batch.getId(), true, null);

        SignalIncidentEntity incident = incidentMapper.findById(incidentId);
        assertEquals(SignalSupport.BATCH_REPORTED, batchMapper.findById(batch.getId()).getStatus());
        assertEquals(SignalSupport.RESULT_UNRESOLVED, incident.getVerificationResult());
        assertTrue(incident.getPendingDispatch(), "仍未解决且没有工单：隔重派间隔再入批");
        assertEquals(nowUtc().plusMinutes(60), incident.getNextDispatchAt());
        assertEquals(SignalSupport.ACTIVE, incident.getStatus());
        verify(notifications, never()).createSystemNotification(anyString(), anyString(), contains("核实多次仍无结论"),
                anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void redispatchDoesNotReactivateAPhysicallyStoppedSignal() {
        var batch = dispatchedBatch(1);
        var members = incidentMapper.listByBatch(batch.getId());
        var id = members.getFirst().getId();
        var report = reportCovering(members, "RESOLVED");
        ((ObjectNode) report.path("findings").get(0)).put("verificationStatus", "UNVERIFIED");
        incidentMapper.stop(id, nowUtc(), "tester", "已解决", nowUtc(), "MANUAL");
        batchService.settle(batch.getId(), true, null);
        var row = incidentMapper.findById(id);
        assertEquals("STOPPED", row.getStatus());
        assertFalse(row.getPendingDispatch());
        assertNull(row.getCurrentBatchId());
        assertNull(row.getVerifiedAt());
        assertEquals(0, queries.incidents(LINE, ENV, "UNVERIFIED", null, null, null, 1, 20).total());
    }

    @Test
    void onlyVerifiedRecoveryOfTheBoundIncidentMayMarkItVerified() {
        SignalBatchEntity batch = dispatchedBatch(8);
        var members = incidentMapper.listByBatch(batch.getId());
        var report = reportCovering(members, "RESOLVED");
        var findings = report.path("findings");
        var evidence = report.path("evidence");
        ((ObjectNode) findings.get(0)).put("verificationStatus", "UNVERIFIED");
        ((ObjectNode) findings.get(1)).put("disposition", "UNKNOWN");
        ((ObjectNode) findings.get(2)).put("key", "wrong-position");
        ((ObjectNode) evidence.get(3)).put("environment", "TEST");
        ((ObjectNode) evidence.get(4)).put("observedAt", clock.instant().minusSeconds(120).toString());
        ((ObjectNode) evidence.get(5)).put("targetType", "CHECK");
        ((ObjectNode) findings.get(6)).put("signature", "another-incident");
        var ticket = ticket(LINE, members.getFirst().getFingerprint(), "PENDING_DEV");
        clock.advance(40 * 60);
        batchService.settle(batch.getId(), true, null);

        for (var member : members.subList(0, 7)) {
            var incident = incidentMapper.findById(member.getId());
            assertEquals(SignalSupport.RESULT_UNVERIFIED, incident.getVerificationResult());
            assertTrue(incident.getPendingDispatch(), "核实失败须重派，即使已经有工单");
            assertNull(incident.getVerifiedAt());
            assertEquals(0, dictionaryMapper.find(LINE, ENV, SERVICE, incident.getFingerprint()).getVerifiedCount());
        }
        assertEquals(ticket.getId(), incidentMapper.findById(members.getFirst().getId()).getRelatedTicketId());
        assertEquals(SignalSupport.RESULT_RESOLVED, incidentMapper.findById(members.getLast().getId()).getVerificationResult());
        var pending = queries.incidents(LINE, ENV, "UNVERIFIED", null, null, null, 1, 20);
        assertEquals(7, pending.total());
        assertEquals(7, pending.items().size());
        assertTrue(pending.items().stream().allMatch(row -> SignalSupport.ACTIVE.equals(row.status())),
                "ELK 保持未解决，仍能按待核实筛选");
    }

    @Test
    void aTicketInAnotherEnvironmentCannotTakeOverTheIncident() {
        SignalBatchEntity batch = dispatchedBatch(1);
        var member = incidentMapper.listByBatch(batch.getId()).getFirst();
        var ticket = ticket(LINE, member.getFingerprint(), "PENDING_DEV");
        jdbc.update("UPDATE pm_iteration_ticket SET environment_code = 'TEST' WHERE id = ?", ticket.getId());
        reportCovering(List.of(member), "OPEN");

        batchService.settle(batch.getId(), true, null);

        var stored = incidentMapper.findById(member.getId());
        assertNull(stored.getRelatedTicketId());
        assertTrue(stored.getPendingDispatch());
    }

    @Test
    void aTicketForTheFingerprintTakesOverTheIncident() {
        SignalBatchEntity batch = dispatchedBatch(1);
        SignalIncidentEntity member = incidentMapper.listByBatch(batch.getId()).getFirst();
        IterationTicketEntity ticket = ticket(LINE, member.getFingerprint(), "PENDING_DEV");
        reportCovering(List.of(member), "OPEN");

        batchService.settle(batch.getId(), true, null);

        SignalIncidentEntity incident = incidentMapper.findById(member.getId());
        assertFalse(incident.getPendingDispatch(), "已经建了工单：不再派，由工单接管");
        assertNull(incident.getNextDispatchAt());
        assertEquals(ticket.getId(), incident.getRelatedTicketId());
        assertEquals(SignalSupport.RESULT_UNRESOLVED, incident.getVerificationResult());
        assertEquals(SignalSupport.ACTIVE, incident.getStatus(), "仍在发生的事件保持活跃");
    }

    @Test
    void anUncoveredIncidentIsRetriedTwiceThenHandedToAHuman() {
        SignalBatchEntity batch = dispatchedBatch(1);
        long incidentId = incidentMapper.listByBatch(batch.getId()).getFirst().getId();
        var emptyReport = json.createObjectNode();
        emptyReport.set("findings", json.createArrayNode());
        when(reportService.count(anyString())).thenReturn(1L);
        when(reportService.findings(anyString())).thenReturn(emptyReport);

        for (int attempt = 1; attempt <= 3; attempt++) {
            batchService.settle(batch.getId(), true, null);
            SignalIncidentEntity incident = incidentMapper.findById(incidentId);
            assertEquals(attempt, incident.getDispatchCount());
            assertEquals(SignalSupport.RESULT_UNVERIFIED, incident.getVerificationResult());
            assertEquals("报告没有覆盖这个事件", incident.getVerificationSummary());
            if (attempt < 3) {
                assertTrue(incident.getPendingDispatch());
                clock.advance(61 * 60);
                assertEquals(1, dispatch.dispatch().batches(), "没有结论的事件再派一次");
                batch = unfinishedBatch();
            }
        }

        SignalIncidentEntity incident = incidentMapper.findById(incidentId);
        assertFalse(incident.getPendingDispatch(), "派满 3 次仍没有结论：不再自动派");
        assertNull(incident.getNextDispatchAt());
        // P2 通报按策略发给业务线成员
        verify(notifications, times(1)).createSystemNotification(eq("member-a"), anyString(), contains("核实多次仍无结论"),
                contains("已派给巡检员工核实 3 次"), eq(LINE), eq(ENV), eq("SIGNAL_UNVERIFIED:" + incidentId));
        clock.advance(24 * 3600);
        assertEquals(0, dispatch.dispatch().batches());
    }

    @Test
    void aFailedTurnFallsBackOncePerBatchAndTheIncidentsAreTriedAgainLater() {
        SignalBatchEntity batch = dispatchedBatch(2);
        List<SignalIncidentEntity> members = incidentMapper.listByBatch(batch.getId());
        when(agentMapper.findRun("run-1")).thenReturn(failedRun("run-1", "员工通道不可用"));

        batchService.afterTurn("run-1");

        SignalBatchEntity stored = batchMapper.findById(batch.getId());
        assertEquals(SignalSupport.BATCH_FAILED, stored.getStatus());
        assertEquals("员工通道不可用", stored.getFailureReason());
        assertNotNull(stored.getEndedAt());
        assertNotNull(stored.getFallbackNotifiedAt());
        for (SignalIncidentEntity member : members) {
            SignalIncidentEntity incident = incidentMapper.findById(member.getId());
            assertTrue(incident.getPendingDispatch(), "执行失败的批次：事件隔重派间隔再入批");
            assertEquals(nowUtc().plusMinutes(60), incident.getNextDispatchAt());
            assertEquals(SignalSupport.RESULT_UNVERIFIED, incident.getVerificationResult());
        }
        assertEquals(SignalSupport.BATCH_FAILED, taskMapper.findByBatchId(batch.getId()).getStatus());
        verifyFallback("员工通道不可用", batch.getId(), 1);
        verify(notifications).createSystemNotification(eq("oncall-a"), anyString(), anyString(), contains(SERVICE), eq(LINE), eq(ENV),
                eq("BATCH_FALLBACK:" + batch.getId()));

        batchService.afterTurn("run-1");
        batchService.reconcile();
        verifyFallback("员工通道不可用", batch.getId(), 1);
    }

    /** 缺陷修正（2026-12-20，批次 #26）：轮次的错误信息带着整段报错，有 1288 个字符，超过批次与事件两列的宽度，收口事务整笔回滚，批次一直停在运行中。 */
    @Test
    void aFailureReasonLongerThanTheColumnIsCutBeforeSettling() {
        SignalBatchEntity batch = dispatchedBatch(1);
        when(agentMapper.findRun("run-1")).thenReturn(failedRun("run-1", "x".repeat(1288)));

        batchService.afterTurn("run-1");

        SignalBatchEntity stored = batchMapper.findById(batch.getId());
        assertEquals(SignalSupport.BATCH_FAILED, stored.getStatus());
        assertEquals(1000, stored.getFailureReason().length(), "失败原因截到列宽");
        SignalIncidentEntity incident = incidentMapper.findById(batchMapper.listItems(batch.getId()).getFirst().getIncidentId());
        assertEquals(1000, incident.getVerificationSummary().length(), "事件上的核实结论同样截到列宽");
        assertTrue(incident.getPendingDispatch());
        assertNotNull(stored.getFallbackNotifiedAt());
    }

    @Test
    void theFallbackIsNotSentWhileDirectNotifyIsOff() {
        jdbc.update("UPDATE ops_patrol_signal_config SET direct_notify_enabled = 0 WHERE business_line_code = ? AND environment_code = ?", LINE, ENV);
        SignalBatchEntity batch = dispatchedBatch(1);
        when(agentMapper.findRun("run-1")).thenReturn(failedRun("run-1", "员工通道不可用"));

        batchService.afterTurn("run-1");

        assertEquals(SignalSupport.BATCH_FAILED, batchMapper.findById(batch.getId()).getStatus());
        assertNull(batchMapper.findById(batch.getId()).getFallbackNotifiedAt());
        verify(notifications, never()).createSystemNotification(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void aRunningBatchIsNeverBackedUp() {
        SignalBatchEntity batch = dispatchedBatch(1);
        when(agentMapper.findRun("run-1")).thenReturn(run("run-1", "RUNNING"));

        batchService.reconcile();

        SignalBatchEntity running = batchMapper.findById(batch.getId());
        assertEquals(SignalSupport.BATCH_RUNNING, running.getStatus());
        assertNotNull(running.getStartedAt());
        assertEquals(SignalSupport.BATCH_RUNNING, taskMapper.findByBatchId(batch.getId()).getStatus());
        clock.advance(3 * 3600);
        batchService.reconcile();
        assertEquals(SignalSupport.BATCH_RUNNING, batchMapper.findById(batch.getId()).getStatus(), "一批多个事件本来就可能要分析很久");
        verify(notifications, never()).createSystemNotification(anyString(), anyString(), contains(FALLBACK_TITLE),
                anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void aQueuedBatchIsBackedUpAfterTenMinutesButKeepsWaiting() {
        SignalBatchEntity batch = dispatchedBatch(1);
        when(agentMapper.findRun("run-1")).thenReturn(run("run-1", "QUEUED"));

        clock.advance(9 * 60);
        batchService.reconcile();
        verify(notifications, never()).createSystemNotification(anyString(), anyString(), contains(FALLBACK_TITLE),
                anyString(), anyString(), anyString(), anyString());

        clock.advance(90);
        batchService.reconcile();
        verifyFallback("仍未开始执行", batch.getId(), 1);
        verify(notifications).createSystemNotification(eq("oncall-a"), anyString(), anyString(), contains(SERVICE), eq(LINE), eq(ENV),
                eq("BATCH_FALLBACK:" + batch.getId()));
        SignalBatchEntity stored = batchMapper.findById(batch.getId());
        assertEquals(SignalSupport.BATCH_QUEUED, stored.getStatus(), "兜底只通报要点，批次本身继续等轮次");
        assertNotNull(stored.getFallbackNotifiedAt());

        batchService.reconcile();
        verifyFallback("仍未开始执行", batch.getId(), 1);
    }

    @Test
    void aBatchLeftBehindWithoutATurnIsFailedAfterTheLimit() {
        pendingIncidents(1);
        SignalIncidentEntity incident = incidentMapper.listPending(nowUtc().plusYears(1), 10).getFirst();
        // 建了批次、事务已提交，但进程在起轮次之前退出
        SignalBatchEntity batch = new SignalBatchEntity();
        batch.setBusinessLineCode(LINE);
        batch.setEnvironmentCode(ENV);
        batch.setAgentId("agent-1");
        batch.setSourceRef("SIGNAL:" + LINE + ":" + ENV + ":1:1");
        batch.setIncidentCount(1);
        batch.setStatus(SignalSupport.BATCH_QUEUED);
        batch.setHasHardSignal(false);
        batch.setCreatedAt(nowUtc());
        batch.setUpdatedAt(nowUtc());
        batchMapper.insert(batch);
        SignalBatchItemEntity item = new SignalBatchItemEntity();
        item.setBatchId(batch.getId());
        item.setIncidentId(incident.getId());
        item.setPosition(1);
        batchMapper.insertItem(item);
        incidentMapper.markDispatched(incident.getId(), batch.getId(), nowUtc());

        clock.advance(10 * 60 - 1);
        batchService.reconcile();
        assertEquals(SignalSupport.BATCH_QUEUED, batchMapper.findById(batch.getId()).getStatus());

        clock.advance(2);
        batchService.reconcile();
        SignalBatchEntity stored = batchMapper.findById(batch.getId());
        assertEquals(SignalSupport.BATCH_FAILED, stored.getStatus());
        assertEquals("批次创建后核实轮次未能启动", stored.getFailureReason());
        SignalIncidentEntity waiting = incidentMapper.findById(incident.getId());
        assertTrue(waiting.getPendingDispatch(), "事件回到待派，轮次恢复后重派");
        clock.advance(61 * 60);
        assertEquals(1, dispatch.dispatch().batches());
    }

    @Test
    void aCompletedTurnWithoutAReportFailsTheBatch() {
        SignalBatchEntity batch = dispatchedBatch(1);
        when(agentMapper.findRun("run-1")).thenReturn(run("run-1", "COMPLETED"));

        batchService.afterTurn("run-1");

        SignalBatchEntity stored = batchMapper.findById(batch.getId());
        assertEquals(SignalSupport.BATCH_FAILED, stored.getStatus());
        assertEquals("轮次结束但没有提交正式报告", stored.getFailureReason());
        SignalIncidentEntity incident = incidentMapper.findById(incidentMapper.listByBatch(batch.getId()).getFirst().getId());
        assertTrue(incident.getPendingDispatch());
        assertEquals(SignalSupport.RESULT_UNVERIFIED, incident.getVerificationResult());
    }

    @Test
    void aCancelledTurnIsSettledAsFailedByTheReconciliation() {
        SignalBatchEntity batch = dispatchedBatch(1);
        when(agentMapper.findRun("run-1")).thenReturn(run("run-1", "CANCELLED"));

        batchService.reconcile();

        assertEquals(SignalSupport.BATCH_FAILED, batchMapper.findById(batch.getId()).getStatus());
        assertTrue(batchMapper.listUnfinished().isEmpty());
    }

    @Test
    void settlingTwiceRecordsOnlyOneFinish() {
        SignalBatchEntity batch = dispatchedBatch(1);
        reportCovering(incidentMapper.listByBatch(batch.getId()), "RESOLVED");

        batchService.settle(batch.getId(), true, null);
        batchService.settle(batch.getId(), true, null);
        batchService.afterTurn("run-1");

        verify(audit, times(1)).operation(eq("system"), anyString(), eq("SIGNAL_BATCH_FINISH"), anyString(), anyString(),
                any(), any(), any(), any(), any());
    }

    @Test
    void aTurnThatIsNotASignalBatchIsIgnored() {
        batchService.afterTurn("run-other");

        verify(audit, never()).operation(anyString(), anyString(), eq("SIGNAL_BATCH_FINISH"), anyString(), anyString(),
                any(), any(), any(), any(), any());
    }

    @Test
    void theFallbackNoticeNamesTheBusinessLineAsNameAndCode() {
        batchService.setBusinessLineNames(BusinessLineNames.fixed(Map.of(LINE, "测试业务线")));
        String label = "测试业务线（" + LINE + "）";
        SignalBatchEntity batch = dispatchedBatch(2);
        when(agentMapper.findRun("run-1")).thenReturn(failedRun("run-1", "员工通道不可用"));

        batchService.afterTurn("run-1");

        verify(notifications).createSystemNotification(eq("oncall-a"), anyString(), contains(FALLBACK_TITLE),
                contains("业务线 " + label + "在 " + ENV + " 的信号核实批次 #" + batch.getId() + " 需要人工处理：员工通道不可用"), eq(LINE), eq(ENV),
                eq("BATCH_FALLBACK:" + batch.getId()));
    }
}
