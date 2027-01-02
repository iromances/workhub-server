package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.service.project.BusinessLineNames;
import cn.aslight.workhub.model.ops.signal.SignalBatchEntity;
import cn.aslight.workhub.model.ops.signal.SignalIncidentEntity;
import cn.aslight.workhub.service.ops.ClosedLoopSwitches;
import cn.aslight.workhub.service.ops.patrol.PatrolReconcileService;
import cn.aslight.workhub.service.ops.patrol.PatrolTaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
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
    void xxlJobTaskFailuresSayTaskWhereOtherSourcesSayLogger() {
        SignalIncidentEntity task = logIncident(3, null, null, null, 0);
        task.setSourceCode("XXL_JOB_TASK");
        task.setLoggerName("job#23 日终对账");
        SignalIncidentEntity elk = logIncident(4, null, null, null, 0);
        elk.setLoggerName("cn.aslight.pay.PayService");

        String prompt = SignalTurnPrompt.build(batch(7), List.of(task, elk), true);

        assertTrue(prompt.contains("- 任务：job#23 日终对账"), "xxl-job 任务失败的 logger 位是任务，按任务说");
        assertFalse(prompt.contains("- logger：job#23"));
        assertTrue(prompt.contains("- logger：cn.aslight.pay.PayService"), "其他来源照旧叫 logger");
    }

    @Test
    void productionGuideIsSharedPerBatchAndDoesNotChangeTheReportSchema() {
        SignalBatchEntity batch = batch(7);
        List<SignalIncidentEntity> incidents = List.of(stateIncident(1), logIncident(2, null, null, null, 0));
        String guide = "patrol/severity-standard";
        for (boolean graded : List.of(false, true)) {
            String prompt = SignalTurnPrompt.build(batch, incidents, false, "", LINE, graded);
            assertTrue(prompt.contains("read_workhub_guide") && prompt.contains(guide));
            assertEquals(prompt.indexOf(guide), prompt.lastIndexOf(guide));
            assertTrue(prompt.contains("本批只读一次") && prompt.contains("版本、命中条款和本批证据"));
            assertTrue(prompt.contains("只能命中各级 rules 中列出的条款"));
            assertFalse(prompt.contains("P0-04") || prompt.contains("docs/"), "当前条款来自标准服务，不能在提示词里写死");
            assertTrue(prompt.contains(graded ? "report-v3.schema.json" : "report-schema.json"));
            assertEquals(graded, prompt.contains("risk.ruleEvidence"));
            assertEquals(graded, prompt.contains("automatic.computedOnly"));
            assertTrue(prompt.contains("verificationStatus=UNVERIFIED"));
        }
        batch.setEnvironmentCode("TEST");
        String nonProd = SignalTurnPrompt.build(batch, incidents, false);
        assertFalse(nonProd.contains(guide) || nonProd.contains("P0-04"));
    }

    @Test
    void aChannelIncidentIsExplainedSoItIsNotVerifiedAsABusinessTaskFailure() {
        SignalIncidentEntity channel = logIncident(5, null, null, null, 0);
        channel.setSourceCode("XXL_JOB_TASK");
        channel.setLoggerName(SignalSupport.XXL_TASK_CHANNEL_TITLE);
        SignalIncidentEntity task = logIncident(6, null, null, null, 0);
        task.setSourceCode("XXL_JOB_TASK");
        task.setLoggerName("job#23 日终对账");

        String prompt = SignalTurnPrompt.build(batch(7), List.of(channel, task), true);

        assertTrue(prompt.contains("- 任务：采集通道不可用"));
        assertTrue(prompt.contains("- 说明：这是平台自己采集 xxl-job 任务失败的通道不可用，不是业务系统的任务失败。"),
                "说明这是平台的采集通道，不是业务任务失败，并告诉它怎么核实");
        assertTrue(prompt.contains("查服务监测里 XXL-JOB 监测的上次检查结果和消息"));
        assertEquals(1, prompt.split("不是业务系统的任务失败", -1).length - 1, "说明只跟在通道事件后面，业务任务失败没有");
        assertTrue(prompt.contains("- 任务：job#23 日终对账"));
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
        assertTrue(prompt.contains("待核实项") && prompt.contains("result 只写支持结论的事实"));
        assertTrue(prompt.contains("impact") && prompt.contains("实际影响") && prompt.contains("待核实"));
        assertTrue(prompt.contains("source、locator、environment") && prompt.contains("库表字段"));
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
    void theChecklistIsKeptWholeAndEveryIncidentStaysListed() {
        // 应检清单按最大长度（2400）算，每个事件的原始日志也很长：清单完整保留，事件明细各自截断
        StringBuilder checklist = new StringBuilder("\n\n应检清单：业务线 X 在 PROD 必须检查下面这些项\n");
        for (int index = 1; ; index++) {
            String line = index + ". CHECK_" + index + " 检查第 " + index + " 项；证据：截图执行器日志与监控曲线\n";
            if (checklist.length() + line.length() > 2390) break;
            checklist.append(line);
        }
        checklist.append("平台会按这份清单逐项核对缺项。");
        List<SignalIncidentEntity> incidents = new ArrayList<>();
        for (int index = 0; index < 10; index++) {
            SignalIncidentEntity incident = logIncident(index + 1, "UNRESOLVED", "上次结论很长".repeat(60), null, 0);
            incident.setRepresentativeMessage("日志很长".repeat(2000));
            incidents.add(incident);
        }

        String prompt = SignalTurnPrompt.build(batch(5), incidents, true, checklist.toString());

        assertTrue(checklist.length() > 2000, "清单确实很长");
        assertTrue(prompt.contains(checklist.toString().strip()), "应检清单完整保留，不截断");
        for (int index = 1; index <= 10; index++) assertTrue(prompt.contains("### e" + index + " "), "第 " + index + " 个事件仍在");
        assertTrue(prompt.contains("已截断"), "放不下的是事件明细");
        assertTrue(prompt.trim().endsWith("请开始核实，完成后提交正式报告。"));
        assertTrue(prompt.length() <= SignalTurnPrompt.MAX_CONTENT);
    }

    @Test
    void theMonitorRoundReturnsDisabledWhileTheSwitchIsOff() {
        SignalMonitorRunner runner = new SignalMonitorRunner(new ClosedLoopSwitches(true, true, false, false, "platform-owner", 24),
                merge, dispatch, batchService, notifier, patrolTasks, patrolReconcile);
        distinctSignal(0, "订单 1 扣款失败");

        assertEquals("disabled", runner.runOnce());

        assertEquals(0, count("ops_signal_incident"), "开关关闭时不归并");
        verify(audit, never()).operation(anyString(), anyString(), eq("SIGNAL_INCIDENT_CREATE"), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void theMonitorRoundMergesDispatchesAndReconciles() {
        wireTurnStarter();
        distinctSignal(0, "订单 1 扣款失败");
        SignalMonitorRunner runner = new SignalMonitorRunner(switches, merge, dispatch, batchService, notifier, patrolTasks, patrolReconcile);

        assertEquals("rows=1, transitions=0, incidents=1, batches=0", runner.runOnce(), "攒批窗口没到，先不派人");
        clock.advance(61);
        assertEquals("rows=0, transitions=0, incidents=0, batches=1", runner.runOnce());
        assertEquals(1, count("ops_signal_batch"));
        when(agentMapper.findRun("run-1")).thenReturn(run("run-1", "RUNNING"));
        runner.runOnce();
        assertEquals(SignalSupport.BATCH_RUNNING, batchMapper.findById(1L).getStatus(), "每一轮顺带对未结束的批次对账");
    }

    @Test
    void theMonitorRoundReportsPatrolExceptionsToTheSuperiorWithoutBlockingTheScan() {
        wireTurnStarter();
        when(agentMapper.findAgent("boss-1")).thenReturn(staff("boss-1", "巡检负责人", "[]"));
        when(relationMapper.listSuperiors("agent-1")).thenReturn(List.of(relation("rel-1", "boss-1", "agent-1", "")));
        when(orgTaskService.platformReport(anyString(), anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn("report-run");
        pendingIncidents(1);
        clock.advance(61);
        SignalMonitorRunner runner = new SignalMonitorRunner(switches, merge, dispatch, batchService, notifier, patrolTasks, patrolReconcile);

        assertEquals("rows=0, transitions=0, incidents=0, batches=1", runner.runOnce(), "任务还没结束，没有例外可报");
        when(agentMapper.findRun("run-1")).thenReturn(failedRun("run-1", "员工通道不可用"));
        assertEquals("rows=0, transitions=0, incidents=0, batches=0, patrolReports=1", runner.runOnce(), "轮次失败即时回报给巡检负责人");

        verify(orgTaskService).platformReport(eq("boss-1"), eq("agent-1"), eq("rel-1"), eq(LINE), startsWith("[巡检例外] 下属轮次失败：巡检员工甲"),
                contains("没有正常结束。\n原因：员工通道不可用"));
        assertNotNull(taskMapper.findByBatchId(1L).getExceptionReportedAt(), "回报过的任务不再回报");
        assertEquals("rows=0, transitions=0, incidents=0, batches=0", runner.runOnce());
        verify(coordinator, atLeastOnce()).drain();
        verify(audit, never()).operation(anyString(), anyString(), eq("PATROL_RECONCILE_FAILED"), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void aPatrolReconcileFailureDoesNotFailTheMonitorRound() {
        distinctSignal(0, "订单 1 扣款失败");
        PatrolTaskService broken = mock(PatrolTaskService.class);
        when(broken.reconcile()).thenThrow(new IllegalStateException("任务表不可用"));
        SignalMonitorRunner runner = new SignalMonitorRunner(switches, merge, dispatch, batchService, notifier, broken, patrolReconcile);

        assertEquals("rows=1, transitions=0, incidents=1, batches=0", runner.runOnce(), "巡检对账出错不挡信号扫描，水位照常前进");

        verify(audit).operation(eq("system"), anyString(), eq("PATROL_RECONCILE_FAILED"), eq("PATROL_TASK"), eq("OPS_SIGNAL_MERGE"),
                isNull(), isNull(), eq("FAILURE"), contains("任务表不可用"), isNull());
    }

    @Test
    void aFailingRoundIsAuditedAndRethrownSoTheNextOneRetries() {
        distinctSignal(0, "订单 1 扣款失败");
        jdbc.execute("ALTER TABLE ops_signal_incident ADD CONSTRAINT reject_all CHECK (signal_count < 1)");
        SignalMonitorRunner runner = new SignalMonitorRunner(switches, merge, dispatch, batchService, notifier, patrolTasks, patrolReconcile);

        assertThrows(RuntimeException.class, runner::runOnce);

        verify(audit).operation(eq("system"), anyString(), eq("SIGNAL_MERGE_FAILED"), eq("SIGNAL_JOB"), eq("OPS_SIGNAL_MERGE"),
                isNull(), isNull(), eq("FAILURE"), contains("Check constraint"), isNull());
        jdbc.execute("ALTER TABLE ops_signal_incident DROP CONSTRAINT reject_all");
        assertEquals("rows=1, transitions=0, incidents=1, batches=0", runner.runOnce(), "水位没前进，下一轮重读这一行");
    }

    @Test
    void theTitleAndThePromptTakeTheBusinessLineTextFromTheCaller() {
        String label = "测试业务线（" + LINE + "）";

        assertEquals("信号核实 " + label + " " + ENV + " #7", SignalTurnPrompt.title(label, ENV, 7));

        String prompt = SignalTurnPrompt.build(batch(7), List.of(logIncident(1, null, null, null, 0)), true, "", label);

        assertTrue(prompt.startsWith("【信号核实任务】业务线 " + label + "，环境 " + ENV + "，批次 #7，共 1 个事件。\n"), prompt);
    }
}
