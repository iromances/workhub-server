package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.model.ops.signal.SignalBatchEntity;
import cn.aslight.workhub.model.ops.signal.SignalIncidentEntity;
import cn.aslight.workhub.service.ops.ClosedLoopSwitches;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 核实批次的任务文本（REQ-8537152e，T-07，AC-21、AC-22）与平台监控的一轮（SignalMonitorRunner）。
 */
class SignalTurnPromptTest extends PatrolSignalTestBase {
    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 19, 2, 0);

    @BeforeEach
    void lineIsReady() {
        enableLine(LINE, ENV, "agent-1", false);
        merge.ingest(); // 第一次运行只建立水位
    }

    private static SignalBatchEntity batch(long id) {
        SignalBatchEntity batch = new SignalBatchEntity();
        batch.setId(id);
        batch.setBusinessLineCode(LINE);
        batch.setEnvironmentCode(ENV);
        batch.setAgentId("agent-1");
        batch.setSourceRef("SIGNAL:" + LINE + ":" + ENV + ":20806:1");
        batch.setIncidentCount(1);
        batch.setStatus(SignalSupport.BATCH_QUEUED);
        batch.setHasHardSignal(false);
        batch.setCreatedAt(T0);
        batch.setUpdatedAt(T0);
        return batch;
    }

    private static SignalIncidentEntity logIncident(int ordinal, String verification, String summary, Long ticketId, int dispatches) {
        SignalIncidentEntity incident = new SignalIncidentEntity();
        incident.setId((long) ordinal);
        incident.setSignalType(SignalSupport.LOG);
        incident.setSourceCode("ELK");
        incident.setFingerprint(String.format("%064x", (long) ordinal));
        incident.setBusinessLineCode(LINE);
        incident.setEnvironmentCode(ENV);
        incident.setServiceName("service-" + ordinal);
        incident.setStatus(SignalSupport.ACTIVE);
        incident.setReason(SignalSupport.REASON_NEW);
        incident.setFirstSeenAt(T0.minusMinutes(20));
        incident.setLastSeenAt(T0.minusMinutes(1));
        incident.setSignalCount(3L + ordinal);
        incident.setPeakPerMinute(2);
        incident.setRepresentativeMessage("订单 " + ordinal + "23 扣款失败\n\tat com.demo.pay.PayService.deduct(PayService.java:88)");
        incident.setExceptionClass("java.lang.IllegalStateException");
        incident.setAppFrame("com.demo.pay.PayService.deduct");
        incident.setMessageTemplate("订单 <N> 扣款失败");
        incident.setVerificationResult(verification);
        incident.setVerificationSummary(summary);
        incident.setVerifiedAt(verification == null ? null : T0.minusHours(2));
        incident.setRelatedTicketId(ticketId);
        incident.setDispatchCount(dispatches);
        return incident;
    }

    private static SignalIncidentEntity stateIncident(int ordinal) {
        SignalIncidentEntity incident = new SignalIncidentEntity();
        incident.setId((long) ordinal);
        incident.setSignalType(SignalSupport.STATE);
        incident.setSourceCode("XXL_JOB");
        incident.setMonitorType("XXL_JOB");
        incident.setObjectKey("job-" + ordinal);
        incident.setFingerprint(String.format("%064x", (long) ordinal));
        incident.setBusinessLineCode(LINE);
        incident.setEnvironmentCode(ENV);
        incident.setServiceName("job-" + ordinal);
        incident.setStatus(SignalSupport.ACTIVE);
        incident.setReason(SignalSupport.REASON_HARD_SIGNAL);
        incident.setFirstSeenAt(T0.minusMinutes(3));
        incident.setLastSeenAt(T0.minusMinutes(3));
        incident.setSignalCount(1L);
        incident.setPeakPerMinute(1);
        incident.setRepresentativeMessage("执行失败：连接超时");
        incident.setDispatchCount(0);
        return incident;
    }

    @Test
    void theTitleNamesTheLineTheEnvironmentAndTheBatch() {
        assertEquals("信号核实 " + LINE + " " + ENV + " #7", SignalTurnPrompt.title(LINE, ENV, 7));
    }

    @Test
    void thePromptListsEveryIncidentAndAsksForParallelVerificationBySubagents() {
        List<SignalIncidentEntity> incidents = List.of(logIncident(1, null, null, null, 0), logIncident(2, null, null, null, 0));
        SignalBatchEntity batch = batch(7);
        batch.setIncidentCount(2);

        String prompt = SignalTurnPrompt.build(batch, incidents, true);

        assertTrue(prompt.contains("业务线 " + LINE + "，环境 " + ENV + "，批次 #7"));
        assertTrue(prompt.contains("共 2 个事件"));
        assertTrue(prompt.contains("子代理并行核实"), "开关打开：要求主会话为各事件开子代理");
        assertTrue(prompt.contains("只读"));
        assertTrue(prompt.contains("reportType=INSPECTION") && prompt.contains("domain=SYSTEM_ALERT"));
        assertTrue(prompt.contains("signature 原样照抄该事件的指纹"), "签名照抄，后续自动建单才能对上事件");
        int ordinal = 0;
        for (SignalIncidentEntity incident : incidents) {
            ordinal++;
            assertTrue(prompt.contains("### e" + ordinal + " 服务 service-" + ordinal));
            assertTrue(prompt.contains(incident.getFingerprint()), "每个事件的指纹原样出现");
            assertTrue(prompt.contains("次数 " + (3 + ordinal) + " "));
            assertTrue(prompt.contains("已派发 0 次"));
        }
        assertTrue(prompt.contains("上次核实结论：尚未核实过"));
        assertFalse(prompt.contains("关联工单"));
        assertTrue(prompt.length() <= SignalTurnPrompt.MAX_CONTENT);
    }

    @Test
    void withoutTheSwitchThePromptAsksForSequentialVerification() {
        String prompt = SignalTurnPrompt.build(batch(7), List.of(logIncident(1, null, null, null, 0)), false);

        assertTrue(prompt.contains("本轮不使用子代理"));
        assertFalse(prompt.contains("子代理并行核实"));
        assertTrue(prompt.contains("reportType=INSPECTION"), "报告要求不变");
    }

    @Test
    void previousConclusionsTicketsAndDispatchCountsAreShown() {
        SignalIncidentEntity incident = logIncident(1, SignalSupport.RESULT_UNRESOLVED, "扣款服务连不上账户系统，仍在排查", 99L, 2);
        incident.setLastSeenAt(T0.minusHours(5));

        String prompt = SignalTurnPrompt.build(batch(8), List.of(incident), false);

        assertTrue(prompt.contains("上次核实结论：UNRESOLVED（" + incident.getVerifiedAt() + "） 扣款服务连不上账户系统，仍在排查"));
        assertTrue(prompt.contains("关联工单 #99"));
        assertTrue(prompt.contains("已派发 2 次"));
        assertTrue(prompt.contains(incident.getFingerprint()));
        assertTrue(prompt.contains("代表性原始日志（截断）：订单 123 扣款失败 at com.demo.pay"), "多行日志压成一行");
    }

    @Test
    void aStateIncidentShowsItsMonitorTypeAndObjectInsteadOfAService() {
        String prompt = SignalTurnPrompt.build(batch(9), List.of(stateIncident(1)), false);

        assertTrue(prompt.contains("### e1 XXL_JOB ｜ 对象 job-1"));
        assertTrue(prompt.contains("执行失败：连接超时"));
        assertFalse(prompt.contains("服务 job-1"));
    }

    @Test
    void oversizedContentIsCutToTheMessageLimit() {
        List<SignalIncidentEntity> incidents = new ArrayList<>();
        for (int ordinal = 1; ordinal <= 12; ordinal++) {
            SignalIncidentEntity incident = logIncident(ordinal, SignalSupport.RESULT_UNRESOLVED, "很长的结论".repeat(120), 99L, 2);
            incident.setRepresentativeMessage("订单 123 扣款失败，".repeat(400));
            incident.setMessageTemplate("模板".repeat(300));
            incidents.add(incident);
        }
        SignalBatchEntity batch = batch(10);
        batch.setIncidentCount(12);

        String prompt = SignalTurnPrompt.build(batch, incidents, true);

        assertTrue(prompt.length() <= SignalTurnPrompt.MAX_CONTENT, "任务文本不超过使用者消息的上限");
        assertTrue(prompt.contains("共 12 个事件"));
        assertTrue(prompt.contains("已截断"), "放不下的事件截断并提示去事件页看详情");
        assertTrue(prompt.trim().endsWith("请开始核实，完成后提交正式报告。"));
    }

    @Test
    void theMonitorRoundReturnsDisabledWhileTheSwitchIsOff() {
        SignalMonitorRunner runner = new SignalMonitorRunner(new ClosedLoopSwitches(true, true, false, false, "platform-owner", 24),
                merge, dispatch, batchService, notifier);
        distinctSignal(0, "订单 1 扣款失败");

        assertEquals("disabled", runner.runOnce());

        assertEquals(0, count("ops_signal_incident"), "开关关闭时不归并");
        verify(audit, never()).operation(anyString(), anyString(), eq("SIGNAL_INCIDENT_CREATE"), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void theMonitorRoundMergesDispatchesAndReconciles() {
        wireTurnStarter();
        distinctSignal(0, "订单 1 扣款失败");
        SignalMonitorRunner runner = new SignalMonitorRunner(switches, merge, dispatch, batchService, notifier);

        assertEquals("rows=1, transitions=0, incidents=1, batches=0", runner.runOnce(), "攒批窗口没到，先不派人");
        clock.advance(61);
        assertEquals("rows=0, transitions=0, incidents=0, batches=1", runner.runOnce());
        assertEquals(1, count("ops_signal_batch"));
        when(agentMapper.findRun("run-1")).thenReturn(run("run-1", "RUNNING"));
        runner.runOnce();
        assertEquals(SignalSupport.BATCH_RUNNING, batchMapper.findById(1L).getStatus(), "每一轮顺带对未结束的批次对账");
    }

    @Test
    void aFailingRoundIsAuditedAndRethrownSoTheNextOneRetries() {
        distinctSignal(0, "订单 1 扣款失败");
        jdbc.execute("ALTER TABLE ops_signal_incident ADD CONSTRAINT reject_all CHECK (signal_count < 1)");
        SignalMonitorRunner runner = new SignalMonitorRunner(switches, merge, dispatch, batchService, notifier);

        assertThrows(RuntimeException.class, runner::runOnce);

        verify(audit).operation(eq("system"), anyString(), eq("SIGNAL_MERGE_FAILED"), eq("SIGNAL_JOB"), eq("OPS_SIGNAL_MERGE"),
                isNull(), isNull(), eq("FAILURE"), contains("Check constraint"), isNull());
        jdbc.execute("ALTER TABLE ops_signal_incident DROP CONSTRAINT reject_all");
        assertEquals("rows=1, transitions=0, incidents=1, batches=0", runner.runOnce(), "水位没前进，下一轮重读这一行");
    }
}
