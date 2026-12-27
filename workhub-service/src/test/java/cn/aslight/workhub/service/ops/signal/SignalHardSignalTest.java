package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.service.project.BusinessLineNames;
import cn.aslight.workhub.model.ops.signal.MonitorStatusTransitionEntity;
import cn.aslight.workhub.model.ops.signal.SignalIncidentEntity;
import cn.aslight.workhub.model.ops.signal.SignalModels;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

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

/**
 * 硬信号直通与兜底（REQ-8537152e，T-08，AC-10）：xxljob 任务执行失败时在下一次归并扫描内通报值班人，
 * 恢复后通报一次；白名单外的翻转只生成事件；直通开关关闭时不发。
 * 该线已启用并打开直通开关，值班人 oncall-a 是平台启用的用户。
 */
class SignalHardSignalTest extends PatrolSignalTestBase {

    @BeforeEach
    void lineIsReady() {
        enableLine(LINE, ENV, "agent-1", true);
        wireTurnStarter();
        deliverToOncall();
        merge.ingest(); // 第一次运行只建立水位
    }

    private void flip(String status, String message) {
        ingest.recordTransition(new SignalIngestService.TransitionInput("XXL_JOB", "XXL_JOB", 7L, "job-1", LINE, ENV, status, message, null));
    }

    private SignalIncidentEntity hardIncident() {
        List<SignalIncidentEntity> found = incidentMapper.list(LINE, ENV, null, SignalSupport.REASON_HARD_SIGNAL, null, null, 10, 0);
        assertEquals(1, found.size());
        return found.getFirst();
    }

    @Test
    void trendIncludesEarlyErrorButDoesNotCountARecoverySample() {
        flip("ERROR", "首次异常");
        merge.ingest();
        long id = hardIncident().getId();
        var received = nowUtc().minusSeconds(75);
        jdbc.update("UPDATE ops_monitor_status_transition SET created_at = ? WHERE incident_id = ?", received, id);
        flip("UP", "已恢复");
        flip("UP", "再次确认恢复");
        merge.ingest();

        var trend = queries.trend(id);
        assertEquals(received, trend.start());
        assertEquals(1L, trend.expectedCount());
        assertEquals(List.of(1L, 0L), trend.counts());
    }

    @Test
    void failedDeliveryCannotBeRecordedAsSentOrTriggerRecovery() {
        org.mockito.Mockito.doThrow(new IllegalStateException("模拟投递失败")).when(notifications)
                .createSystemNotification(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
        flip("ERROR", "失败");
        merge.ingest();
        assertNull(hardIncident().getDirectNotifiedAt());
        flip("OK", "恢复");
        flip("OK", "恢复复核");
        merge.ingest();
        verify(notifications, never()).createSystemNotification(anyString(), anyString(), contains("状态恢复正常"),
                anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void anXxlJobFailureIsNotifiedOnTheNextScanAndTheRecoveryOnce() {
        flip("ERROR", "执行失败：连接超时");

        SignalMergeService.Scan scan = merge.ingest();

        assertEquals(1, scan.transitions());
        SignalIncidentEntity incident = hardIncident();
        assertEquals(SignalSupport.STATE, incident.getSignalType());
        assertEquals("XXL_JOB", incident.getMonitorType());
        assertEquals("job-1", incident.getObjectKey());
        assertNotNull(incident.getDirectNotifiedAt());
        assertTrue(incident.getPendingDispatch(), "硬信号同时进入攒批，由巡检员工查根因");
        verify(notifications).createSystemNotification(eq("oncall-a"), anyString(), contains("XXL_JOB 状态翻转为 ERROR"),
                contains("监测对象：job-1"), eq(LINE), eq(ENV), eq("INCIDENT:" + incident.getId() + ":HARD"));
        verify(audit).operation(eq("system"), anyString(), eq("SIGNAL_HARD_NOTIFY"), eq("SIGNAL_INCIDENT"),
                eq(String.valueOf(incident.getId())), any(), any(), any(), any(), any());

        merge.ingest();
        verify(notifications, times(1)).createSystemNotification(anyString(), anyString(), contains("状态翻转为 ERROR"),
                anyString(), anyString(), anyString(), anyString());

        flip("OK", "恢复");
        flip("OK", "恢复复核");
        assertEquals(1, merge.ingest().transitions());

        assertEquals(SignalSupport.STOPPED, incidentMapper.findById(incident.getId()).getStatus());
        verify(notifications).createSystemNotification(eq("oncall-a"), anyString(), contains("状态恢复正常"),
                contains("监测对象：job-1"), eq(LINE), eq(ENV), eq("INCIDENT:" + incident.getId() + ":RECOVERED"));

        // 状态没变：不写流水，也不再通报
        assertEquals(SignalIngestService.Outcome.DUPLICATE, ingest.recordTransition(
                new SignalIngestService.TransitionInput("XXL_JOB", "XXL_JOB", 7L, "job-1", LINE, ENV, "OK", "再次检查正常", null)).outcome());
        merge.ingest();
        verify(notifications, times(1)).createSystemNotification(anyString(), anyString(), contains("状态恢复正常"),
                anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void theSameObjectInTwoEnvironmentsHasIndependentTransitionsIncidentsAndTickets() {
        flip("ERROR", "生产失败");
        var testError = new SignalIngestService.TransitionInput("XXL_JOB", "XXL_JOB", 8L, "job-1", LINE, "TEST", "ERROR", "测试失败", null);
        assertEquals(SignalIngestService.Outcome.ACCEPTED, ingest.recordTransition(testError).outcome());
        var fp = SignalSupport.stateFingerprint("XXL_JOB", "job-1");
        var ticket = ticket(LINE, fp, "PENDING_DEV");
        merge.ingest();
        var prod = incidentMapper.findOpen(LINE, ENV, fp);
        var test = incidentMapper.findOpen(LINE, "TEST", fp);
        assertEquals(ticket.getId(), prod.getRelatedTicketId());
        assertNull(test.getRelatedTicketId());
        assertEquals(2, ticketMapper.findById(ticket.getId()).getOccurrenceCount());

        flip("UNKNOWN", "暂时没有样本");
        merge.ingest();
        assertEquals(SignalSupport.ACTIVE, incidentMapper.findById(prod.getId()).getStatus());
        verify(notifications, never()).createSystemNotification(anyString(), anyString(), contains("状态恢复正常"),
                anyString(), anyString(), anyString(), anyString());
        flip("UP", "生产恢复");
        flip("UP", "生产恢复复核");
        merge.ingest();
        assertEquals(SignalSupport.STOPPED, incidentMapper.findById(prod.getId()).getStatus());
        assertEquals(SignalSupport.ACTIVE, incidentMapper.findById(test.getId()).getStatus());
        assertEquals(1L, queries.trend(prod.getId()).counts().stream().mapToLong(Long::longValue).sum());
        queries.dismiss(prod.getId(), "仅生产噪声", "ops");
        assertEquals("AUTO", incidentMapper.findById(prod.getId()).getDisposition());
        assertEquals(SignalSupport.ACTIVE, incidentMapper.findById(test.getId()).getStatus());
        assertEquals(SignalSupport.CATEGORY_UNKNOWN, dictionaryMapper.find(LINE, "TEST", "job-1", fp).getCategory());
    }

    @Test
    void aHardSignalIsNotifiedWithoutWaitingForTheMergeWindowOfOtherIncidents() {
        pendingIncidents(3); // 还在攒批窗口里
        flip("ERROR", "执行失败");

        merge.ingest();
        SignalIncidentEntity hard = hardIncident();
        SignalDispatchService.Dispatched result = dispatch.dispatch();

        assertEquals(1, result.batches(), "硬信号不等待，立即发出");
        SignalIncidentEntity first = incidentMapper.listByBatch(batchMapper.listUnfinished().getFirst().getId()).getFirst();
        assertEquals(hard.getId(), first.getId(), "硬信号排在批次最前");
        assertTrue(batchMapper.findById(batchMapper.listUnfinished().getFirst().getId()).getHasHardSignal());
        reportCovering(incidentMapper.listByBatch(batchMapper.listUnfinished().getFirst().getId()), "RESOLVED");
        batchService.settle(batchMapper.listUnfinished().getFirst().getId(), true, null);
        clock.advance(61);
        assertEquals(1, dispatch.dispatch().batches(), "其余事件攒批窗口到了再发");
        assertEquals(3, unfinishedBatch().getIncidentCount());
        assertFalse(unfinishedBatch().getHasHardSignal());
    }

    @Test
    void flipsOutsideTheWhitelistOnlyCreateAnIncident() {
        sources.create("CONSUMER", new SignalModels.SignalSourceRequest("消费组监测", "STATE", "SCHEDULED", 60, true, "测试用"), "ops");
        ingest.recordTransition(new SignalIngestService.TransitionInput("CONSUMER", "CONSUMER", 9L, "group-1", LINE, ENV, "ERROR", "积压 1000 条", null));

        merge.ingest();

        List<SignalIncidentEntity> found = incidentMapper.list(LINE, ENV, null, null, "group-1", null, 10, 0);
        assertEquals(1, found.size());
        assertEquals(SignalSupport.REASON_NEW, found.getFirst().getReason(), "不在白名单里：不是硬信号");
        assertNull(found.getFirst().getDirectNotifiedAt());
        assertTrue(found.getFirst().getPendingDispatch(), "仍然是需要核实的事件");
        verify(notifications, never()).createSystemNotification(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void nothingIsSentDirectlyWhileTheSwitchIsOff() {
        jdbc.update("UPDATE ops_patrol_signal_config SET direct_notify_enabled = 0 WHERE business_line_code = ? AND environment_code = ?", LINE, ENV);
        flip("ERROR", "执行失败");

        merge.ingest();

        SignalIncidentEntity incident = hardIncident();
        assertTrue(incident.getPendingDispatch(), "直通只影响通报，不影响派人");
        assertNull(incident.getDirectNotifiedAt());
        verify(notifications, never()).createSystemNotification(anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString());

        // 之后再打开开关：同一个活跃事件不补发
        jdbc.update("UPDATE ops_patrol_signal_config SET direct_notify_enabled = 1 WHERE business_line_code = ? AND environment_code = ?", LINE, ENV);
        ingest.recordTransition(new SignalIngestService.TransitionInput("XXL_JOB", "XXL_JOB", 8L, "job-2", LINE, ENV, "ERROR", "另一个任务失败", null));
        merge.ingest();
        verify(notifications, times(1)).createSystemNotification(anyString(), anyString(), contains("状态翻转为 ERROR"),
                anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void aReplayOrFailedCheckIsNotASecondNormalSampleAndRecoveryCancelsDispatch() {
        var fp = SignalSupport.stateFingerprint("XXL_JOB", "job-1");
        var ticket = ticket(LINE, fp, "PENDING_DEV");
        var start = nowUtc();
        java.util.function.BiConsumer<String, Integer> sample = (status, seconds) ->
                ingest.recordTransition(new SignalIngestService.TransitionInput("XXL_JOB", "XXL_JOB", 7L,
                        "job-1", LINE, ENV, status, "测试采样", start.plusSeconds(seconds)));
        sample.accept("ERROR", 0);
        merge.ingest();
        long id = hardIncident().getId();
        sample.accept("ERROR", 1);
        merge.ingest();
        assertEquals("ACTIVE", incidentMapper.findById(id).getPhase());
        sample.accept("OK", 2);
        sample.accept("OK", 2);
        clock.advance(5);
        merge.ingest();
        assertEquals("ACTIVE", incidentMapper.findById(id).getStatus());
        sample.accept("CHECK_FAILED", 3);
        sample.accept("OK", 4);
        merge.ingest();
        assertEquals("PENDING_DEV", ticketMapper.findById(ticket.getId()).getStatus());
        sample.accept("OK", 5);
        merge.ingest();
        var stopped = incidentMapper.findById(id);
        assertEquals("STOPPED", stopped.getStatus());
        assertFalse(stopped.getPendingDispatch());
        assertNull(stopped.getCurrentBatchId());
        assertEquals("CLOSED", ticketMapper.findById(ticket.getId()).getStatus());
        sample.accept("ERROR", 6);
        clock.advance(1);
        merge.ingest();
        var next = incidentMapper.findOpen(LINE, ENV, fp);
        assertEquals("RECURRENT", next.getPhase());
        assertEquals(1, next.getRecurrenceCount());
        assertEquals(id, next.getPreviousIncidentId());
        assertEquals("HARD_SIGNAL", next.getReason());
    }

    @Test
    void serviceRecoveryRequiresTwoDistinctHealthySamplesForOnlyTheAffectedService() {
        jdbc.update("UPDATE ops_signal_source SET enabled=1 WHERE source_code='SERVICE'");
        var fp = SignalSupport.stateFingerprint("SERVICE", "pay");
        var ticket = ticket(LINE, fp, "PENDING_DEV");
        var start = nowUtc();
        java.util.function.BiConsumer<String, Integer> sample = (status, offset) ->
                ingest.recordTransition(new SignalIngestService.TransitionInput("SERVICE", "SERVICE", 8L,
                        "pay", LINE, ENV, status, "服务探测", start.plusSeconds(offset)));
        sample.accept("UNAVAILABLE", 0);
        merge.ingest();
        var failure = incidentMapper.findOpen(LINE, ENV, fp);
        assertEquals("DISCOVERED", failure.getPhase());
        sample.accept("DOWN", 1);
        sample.accept("AVAILABLE", 2);
        sample.accept("HEALTHY", 2);
        clock.advance(60);
        merge.ingest();
        assertEquals("ACTIVE", incidentMapper.findById(failure.getId()).getPhase(), "同一检查时间只计一次");
        sample.accept("CHECK_FAILED", 3);
        sample.accept("UP", 4);
        merge.ingest();
        assertEquals("PENDING_DEV", ticketMapper.findById(ticket.getId()).getStatus());
        sample.accept("AVAILABLE", 5);
        sample.accept("DOWN", 6);
        merge.ingest();
        assertEquals("STOPPED", incidentMapper.findById(failure.getId()).getPhase());
        assertEquals("CLOSED", ticketMapper.findById(ticket.getId()).getStatus());
        var next = incidentMapper.findOpen(LINE, ENV, fp);
        assertEquals("RECURRENT", next.getPhase());
        assertNull(next.getRelatedTicketId());
        assertEquals(failure.getId(), next.getPreviousIncidentId());
    }

    @Test
    void twoFlipsBetweenScansAreBothKept() {
        jdbc.update("""
                INSERT INTO ops_monitor_config(monitor_type, monitor_key, business_line_code, environment_code, name, enabled, last_status)
                VALUES ('XXL_JOB', 'job-2', ?, ?, '测试监测', 1, 'OK')
                """, LINE, ENV);
        long monitorId = jdbc.queryForObject("SELECT MAX(id) FROM ops_monitor_config", Long.class);
        // 两次扫描之间翻转两次：失败、恢复、又失败
        monitorStatus.recordResult(monitorId, "XXL_JOB", "job-2", LINE, ENV, "ERROR", "第一次失败");
        monitorStatus.recordResult(monitorId, "XXL_JOB", "job-2", LINE, ENV, "OK", "恢复");
        monitorStatus.recordResult(monitorId, "XXL_JOB", "job-2", LINE, ENV, "OK", "确认恢复");
        monitorStatus.recordResult(monitorId, "XXL_JOB", "job-2", LINE, ENV, "ERROR", "第二次失败");
        assertEquals(3, count("ops_monitor_status_transition"));

        SignalMergeService.Scan scan = merge.ingest();

        assertEquals(3, scan.transitions(), "流水里的三行都处理，不丢");
        assertEquals(2, scan.created(), "两次翻转为 ERROR 各生成一个事件，中间的恢复只停止事件");
        List<SignalIncidentEntity> history = incidentMapper.list(LINE, ENV, null, null, "job-2", null, 10, 0);
        assertEquals(2, history.size());
        SignalIncidentEntity open = incidentMapper.findOpen(LINE, ENV, SignalSupport.stateFingerprint("XXL_JOB", "job-2"));
        assertNotNull(open);
        assertEquals(SignalSupport.ACTIVE, open.getStatus());
        assertNotNull(open.getPreviousIncidentId(), "新事件关联前一个事件");
        assertEquals(SignalSupport.STOPPED, incidentMapper.findById(open.getPreviousIncidentId()).getStatus());
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM ops_monitor_status_transition WHERE incident_id IS NOT NULL", Integer.class),
                "每一行流水都记下它落到的事件上");
        verify(notifications, times(2)).createSystemNotification(anyString(), anyString(), contains("状态翻转为 ERROR"),
                anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void theHardSignalNoticeAndItsRecoveryNameTheBusinessLineAsNameAndCode() {
        merge.setBusinessLineNames(BusinessLineNames.fixed(Map.of(LINE, "测试业务线")));
        String label = "测试业务线（" + LINE + "）";

        flip("ERROR", "执行失败：连接超时");
        merge.ingest();
        flip("OK", "恢复");
        flip("OK", "恢复复核");
        merge.ingest();

        verify(notifications).createSystemNotification(eq("oncall-a"), anyString(), contains("状态翻转为 ERROR"),
                contains("业务线：" + label + "  环境：" + ENV), eq(LINE), eq(ENV), contains(":HARD"));
        verify(notifications).createSystemNotification(anyString(), anyString(), contains("状态恢复正常"),
                contains("业务线：" + label + "  环境：" + ENV), eq(LINE), eq(ENV), contains(":RECOVERED"));
    }
}
