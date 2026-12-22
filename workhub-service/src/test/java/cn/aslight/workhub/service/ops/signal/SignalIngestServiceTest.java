package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.model.ops.signal.MonitorStatusTransitionEntity;
import cn.aslight.workhub.model.ops.signal.SignalRowEntity;
import cn.aslight.workhub.model.ops.signal.SignalModels;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 统一信号接入入口（REQ-8537152e，T-05）与监测状态落库（T-08）：唯一键幂等、映射不到业务线或环境不入库并计数、
 * 翻转流水只在状态变化时写一行。
 */
class SignalIngestServiceTest extends PatrolSignalTestBase {
    private static final LocalDateTime OCCURRED = LocalDateTime.of(2026, 12, 19, 9, 58, 0);

    private static SignalIngestService.LogInput log(String sourceCode, String sourceEventId, String line, String environment) {
        return new SignalIngestService.LogInput(sourceCode, sourceEventId, line, environment, "demo-pay", null,
                "cn.demo.PayService", "订单 123 扣款失败", null, null, null, null, null, null, OCCURRED);
    }

    private SignalSourceService.Stats stats(String code) {
        return sources.stats().stream().filter(stat -> code.equals(stat.sourceCode())).findFirst().orElseThrow();
    }

    @Test
    void aLogSignalIsStoredWithDefaults() {
        SignalIngestService.Result result = ingest.ingestLog(log("elk", "evt-1", " " + LINE + " ", "prod"));

        assertEquals(SignalIngestService.Outcome.ACCEPTED, result.outcome());
        SignalRowEntity row = rowMapper.findById(result.id());
        assertNotNull(row);
        assertEquals(LINE, row.getBusinessLineCode());
        assertEquals("PROD", row.getEnvironmentCode(), "环境统一成大写");
        assertEquals("ELK", row.getSourceType(), "来源编码统一成大写，source_type 填来源编码");
        assertEquals("evt-1", row.getSourceEventId());
        assertEquals("ERROR", row.getLogLevel());
        assertEquals("SYSTEM_ERROR", row.getEventCategory());
        assertEquals("cn.demo.PayService", row.getTitle());
        assertEquals(OCCURRED, row.getOccurredAt());
        assertEquals(1L, stats("ELK").accepted());
    }

    @Test
    void aDuplicateSourceEventIdIsIgnored() {
        ingest.ingestLog(log("ELK", "evt-1", LINE, ENV));

        SignalIngestService.Result again = ingest.ingestLog(log("ELK", "evt-1", LINE, ENV));

        assertEquals(SignalIngestService.Outcome.DUPLICATE, again.outcome());
        assertEquals(1, count("ops_system_alert_event"), "唯一键拦住重复写入");
        assertEquals(1L, stats("ELK").accepted());
        assertEquals(1L, stats("ELK").duplicates());
    }

    @Test
    void aSignalWithoutALineOrEnvironmentIsRejectedAndCounted() {
        assertThrows(IllegalArgumentException.class, () -> ingest.ingestLog(log("ELK", "evt-1", " ", ENV)));
        assertThrows(IllegalArgumentException.class, () -> ingest.ingestLog(log("ELK", "evt-2", LINE, null)));
        assertThrows(IllegalArgumentException.class, () -> ingest.ingestLog(
                new SignalIngestService.LogInput("ELK", "evt-3", LINE, ENV, "demo-pay", null, " ", " ", null, null, null, null, null, null, OCCURRED)));

        assertEquals(0, count("ops_system_alert_event"), "映射不到业务线或环境的信号不入库");
        assertEquals(3L, stats("ELK").rejected());
    }

    @Test
    void unregisteredDisabledOrMismatchedSourcesAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> ingest.ingestLog(log("NOPE", "evt-1", LINE, ENV)), "未登记");
        assertThrows(IllegalArgumentException.class, () -> ingest.ingestLog(log("SENTRY", "evt-1", LINE, ENV)), "已停用");
        assertThrows(IllegalArgumentException.class, () -> ingest.ingestLog(log("XXL_JOB", "evt-1", LINE, ENV)), "形态不符：状态类来源不能写日志");
        assertThrows(IllegalArgumentException.class, () -> ingest.recordTransition(
                new SignalIngestService.TransitionInput("ELK", "ELK", 1L, "x", LINE, ENV, "ERROR", null, null)), "形态不符：日志类来源不能写翻转");
        assertThrows(IllegalArgumentException.class, () -> ingest.recordTransition(
                new SignalIngestService.TransitionInput("MQ", "MQ", 1L, "x", LINE, ENV, "ERROR", null, null)), "MQ 本期不接，停用");
        assertEquals(0, count("ops_system_alert_event"));
        assertEquals(0, count("ops_monitor_status_transition"));
    }

    @Test
    void aTransitionIsRecordedOnlyWhenTheStatusChanges() {
        SignalIngestService.TransitionInput failure = new SignalIngestService.TransitionInput("XXL_JOB", "XXL_JOB", 7L, "job-1", LINE, ENV, "error", "执行失败", OCCURRED);

        SignalIngestService.Result first = ingest.recordTransition(failure);
        assertEquals(SignalIngestService.Outcome.ACCEPTED, first.outcome());
        MonitorStatusTransitionEntity row = transitionMapper.findLatest(LINE, ENV, "XXL_JOB", "job-1");
        assertEquals(first.id(), row.getId());
        assertEquals("ERROR", row.getToStatus(), "状态统一成大写");
        assertNull(row.getFromStatus(), "第一次没有原状态");
        assertEquals("XXL_JOB", row.getMonitorType());
        assertEquals("job-1", row.getObjectKey());
        assertEquals(OCCURRED, row.getOccurredAt());

        SignalIngestService.Result same = ingest.recordTransition(failure);
        assertEquals(SignalIngestService.Outcome.DUPLICATE, same.outcome(), "状态没有变化不写翻转流水");

        SignalIngestService.Result recovered = ingest.recordTransition(new SignalIngestService.TransitionInput(
                "XXL_JOB", "XXL_JOB", 7L, "job-1", LINE, ENV, "OK", "恢复", null));
        assertEquals(SignalIngestService.Outcome.ACCEPTED, recovered.outcome());
        MonitorStatusTransitionEntity latest = transitionMapper.findLatest(LINE, ENV, "XXL_JOB", "job-1");
        assertEquals(recovered.id(), latest.getId());
        assertEquals("ERROR", latest.getFromStatus(), "原状态取这个对象上一次翻转");
        assertEquals("OK", latest.getToStatus());
        assertNotNull(latest.getOccurredAt(), "没给时间时由平台补上");
        assertEquals(2, count("ops_monitor_status_transition"));
        assertEquals(2L, stats("XXL_JOB").accepted());
        assertEquals(1L, stats("XXL_JOB").duplicates());
    }

    @Test
    void olderHealthyTransitionCannotEraseANewerFailure() {
        var failure = ingest.recordTransition(new SignalIngestService.TransitionInput(
                "XXL_JOB", "XXL_JOB", 7L, "job-1", LINE, ENV, "ERROR", "执行失败", OCCURRED));
        var stale = ingest.recordTransition(new SignalIngestService.TransitionInput(
                "XXL_JOB", "XXL_JOB", 7L, "job-1", LINE, ENV, "OK", "迟到的旧状态", OCCURRED.minusSeconds(1)));
        assertEquals(SignalIngestService.Outcome.DUPLICATE, stale.outcome());
        assertEquals(failure.id(), stale.id());
        assertEquals("ERROR", transitionMapper.findLatest(LINE, ENV, "XXL_JOB", "job-1").getToStatus());
        assertEquals(1, count("ops_monitor_status_transition"));
    }

    @Test
    void aTransitionWithoutRequiredFieldsIsRejected() {
        assertThrows(IllegalArgumentException.class, () -> ingest.recordTransition(
                new SignalIngestService.TransitionInput("XXL_JOB", "XXL_JOB", 7L, " ", LINE, ENV, "ERROR", null, null)));
        assertThrows(IllegalArgumentException.class, () -> ingest.recordTransition(
                new SignalIngestService.TransitionInput("XXL_JOB", "XXL_JOB", 7L, "job-1", LINE, ENV, " ", null, null)));
        assertEquals(2L, stats("XXL_JOB").rejected());
    }

    @Test
    void aStatusChangeWritesOneTransitionRow() {
        long monitor = monitor("XXL_JOB", "job-1", "OK");

        assertTrue(monitorStatus.recordResult(monitor, "XXL_JOB", "job-1", LINE, ENV, "ERROR", "执行失败"));

        MonitorStatusTransitionEntity row = transitionMapper.findLatest(LINE, ENV, "XXL_JOB", "job-1");
        assertNotNull(row);
        assertEquals("OK", row.getFromStatus());
        assertEquals("ERROR", row.getToStatus());
        assertEquals(monitor, row.getMonitorId());
        assertEquals(LINE, row.getBusinessLineCode());
        assertEquals(ENV, row.getEnvironmentCode());
        assertEquals("执行失败", row.getMessage());
        assertEquals("ERROR", monitorMapper.lockLastStatus(monitor), "监测行同步更新");
    }

    @Test
    void anUnchangedStatusWritesNothing() {
        long monitor = monitor("XXL_JOB", "job-1", "OK");
        monitorStatus.recordResult(monitor, "XXL_JOB", "job-1", LINE, ENV, "ERROR", "执行失败");

        assertFalse(monitorStatus.recordResult(monitor, "XXL_JOB", "job-1", LINE, ENV, "ERROR", "还是失败"));

        assertEquals(1, count("ops_monitor_status_transition"));
        assertEquals(1, transitionMapper.listRecent("XXL_JOB", LINE, ENV, 10).size());
    }

    @Test
    void aLongStandingErrorIsNotTreatedAsANewFailureAtStartup() {
        long monitor = monitor("XXL_JOB", "job-1", "ERROR");

        assertFalse(monitorStatus.recordResult(monitor, "XXL_JOB", "job-1", LINE, ENV, "ERROR", "还是失败"));

        assertEquals(0, count("ops_monitor_status_transition"), "功能刚上线时，一直失败的任务不算一次新的翻转");
    }

    @Test
    void aFailedCheckIsRecordedButNotAsAJobFailure() {
        long monitor = monitor("XXL_JOB", "job-1", "OK");

        assertTrue(monitorStatus.recordResult(monitor, "XXL_JOB", "job-1", LINE, ENV, "ERROR", "查不到 xxl-job 库", true));
        MonitorStatusTransitionEntity checkFailed = transitionMapper.findLatest(LINE, ENV, "XXL_JOB", "job-1");
        assertEquals("OK", checkFailed.getFromStatus());
        assertEquals(MonitorStatusService.CHECK_FAILED, checkFailed.getToStatus(), "监测本身失败：流水里记 CHECK_FAILED，归并不当成任务失败");

        assertTrue(monitorStatus.recordResult(monitor, "XXL_JOB", "job-1", LINE, ENV, "ERROR", "任务真的失败了"));
        MonitorStatusTransitionEntity real = transitionMapper.findLatest(LINE, ENV, "XXL_JOB", "job-1");
        assertEquals(MonitorStatusService.CHECK_FAILED, real.getFromStatus());
        assertEquals("ERROR", real.getToStatus(), "下一次真实结果到来时正常翻转");

        assertTrue(monitorStatus.recordResult(monitor, "XXL_JOB", "job-1", LINE, ENV, "OK", "恢复"));
        assertEquals(3, count("ops_monitor_status_transition"));
    }

    @Test
    void thePreviousStatusComesFromTheLatestTransitionNotTheMonitorRow() {
        long monitor = monitor("XXL_JOB", "job-1", "OK");
        monitorStatus.recordResult(monitor, "XXL_JOB", "job-1", LINE, ENV, "ERROR", "执行失败");
        jdbc.update("UPDATE ops_monitor_config SET last_status = 'OK' WHERE id = ?", monitor);

        assertFalse(monitorStatus.recordResult(monitor, "XXL_JOB", "job-1", LINE, ENV, "ERROR", "还是失败"),
                "上一次状态以流水为准");
        assertEquals(1, count("ops_monitor_status_transition"));
    }

    @Test
    void aCheckWithoutAMonitorIdOrMonitorTypeWritesNoTransition() {
        assertFalse(monitorStatus.recordResult(null, "XXL_JOB", "job-1", LINE, ENV, "ERROR", "x"));
        long monitor = monitor("HTTP", "api-1", "OK");
        assertFalse(monitorStatus.recordResult(monitor, null, "api-1", LINE, ENV, "ERROR", "x"), "没有监测类型的不进翻转流水");
        assertEquals("ERROR", monitorMapper.lockLastStatus(monitor), "监测行照常更新");
    }

    private long monitor(String type, String key, String lastStatus) {
        jdbc.update("""
                INSERT INTO ops_monitor_config(monitor_type, monitor_key, business_line_code, environment_code, name, enabled, last_status)
                VALUES (?, ?, ?, ?, '测试监测', 1, ?)
                """, type, key, LINE, ENV, lastStatus);
        return jdbc.queryForObject("SELECT MAX(id) FROM ops_monitor_config", Long.class);
    }
}
