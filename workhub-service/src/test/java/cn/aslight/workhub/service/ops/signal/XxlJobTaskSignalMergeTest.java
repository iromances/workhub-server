package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.service.ops.signal.SignalFingerprint.Input;
import cn.aslight.workhub.service.ops.signal.SignalFingerprint.MergeRule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * xxl-job 任务失败信号归并后的结果（REQ-c7c6b289，T-09，AC-01、AC-02、AC-11）：事件按「系统 × 任务 × 异常」归并，
 * 任务写在事件的 logger 位；走「新指纹」的分流、进批次派核实，且不是硬信号；ELK 事件的指纹与加任务成分之前一致。
 */
class XxlJobTaskSignalMergeTest extends PatrolSignalTestBase {
    private static final String SERVICE = "scf-pay";
    private static final String TASK = "job#23 日终对账";
    private static final String OTHER_TASK = "job#41 优惠券同步";
    private static final String NPE = "java.lang.NullPointerException: order is null\n\tat com.demo.pay.SettleJob.run(SettleJob.java:88)";
    private static final String TIMEOUT = "java.net.SocketTimeoutException: Read timed out\n\tat com.demo.pay.SettleJob.run(SettleJob.java:88)";

    @BeforeEach
    void lineIsReady() throws Exception {
        applyXxlJobTaskSourceMigration();
        enableLine(LINE, ENV, "agent-1", false);
        merge.ingest(); // 第一次运行只建立信号的水位
    }

    private List<Map<String, Object>> incidents() {
        return jdbc.queryForList("SELECT service_name, logger_name, exception_class, signal_count, reason, fingerprint, source_code, "
                + "direct_notified_at FROM ops_signal_incident ORDER BY id");
    }

    private String elkFingerprint(String title, String message, String stack) {
        List<MergeRule> rules = ruleMapper.listEnabled().stream().map(rule -> SignalMergeService.toMergeRule(rule, json)).toList();
        return new SignalFingerprint(List.of()).of(new Input(SERVICE, ENV, null, stack, message, title), rules);
    }

    @Test
    void twoTasksOfOneLineFormTwoIncidentsEachCarryingItsTask() {
        taskSignal(SERVICE, TASK, "失败", NPE);
        taskSignal(SERVICE, OTHER_TASK, "调度失败：connect timed out", null);

        merge.ingest();

        var incidents = incidents();
        assertEquals(2, incidents.size(), "两个任务各自失败，是两条事件");
        assertEquals(SERVICE, incidents.get(0).get("service_name"), "服务是执行器，也就是系统");
        assertEquals(TASK, incidents.get(0).get("logger_name"), "带堆栈的事件也带着任务");
        assertEquals("java.lang.NullPointerException", incidents.get(0).get("exception_class"));
        assertEquals("XXL_JOB_TASK", incidents.get(0).get("source_code"));
        assertEquals(OTHER_TASK, incidents.get(1).get("logger_name"));
        assertEquals("XXL_JOB_TASK", incidents.get(1).get("source_code"));
        assertNotEquals(incidents.get(0).get("fingerprint"), incidents.get(1).get("fingerprint"));
    }

    @Test
    void aRenameKeepsTheSameIncidentAndTheSameJobNumberInAnotherDatabaseIsIndependent() {
        long initial = taskSignal(SERVICE, TASK, "失败", NPE);
        long other = taskSignal(SERVICE, TASK, "失败", NPE);
        jdbc.update("UPDATE ops_system_alert_event SET source_event_id='alpha:17' WHERE id=?", initial);
        jdbc.update("UPDATE ops_system_alert_event SET source_event_id='beta:17' WHERE id=?", other);
        merge.ingest();
        long renamed = taskSignal(SERVICE, "job#23 新版日终对账", "失败", NPE);
        jdbc.update("UPDATE ops_system_alert_event SET source_event_id='alpha:18' WHERE id=?", renamed);
        merge.ingest();
        var events = incidents();
        assertEquals(2, events.size());
        assertEquals(2L, events.get(0).get("signal_count"));
        assertEquals(1L, events.get(1).get("signal_count"));
        assertNotEquals(events.get(0).get("fingerprint"), events.get(1).get("fingerprint"));
        assertEquals(1, incidentMapper.taskWatches(LINE, ENV, "alpha").size());
        assertEquals(1, incidentMapper.taskWatches(LINE, ENV, "beta").size());
    }

    @Test
    void aLegacyFingerprintIsReusedOnlyForItsOriginalDatabase() {
        long initial = taskSignal(SERVICE, TASK, "失败", NPE);
        merge.ingest();
        String hash = incidents().getFirst().get("fingerprint").toString();
        jdbc.update("UPDATE ops_system_alert_event SET source_event_id='alpha:17' WHERE id=?", initial);
        long other = taskSignal(SERVICE, TASK, "失败", NPE);
        long same = taskSignal(SERVICE, TASK, "失败", NPE);
        jdbc.update("UPDATE ops_system_alert_event SET source_event_id='beta:18' WHERE id=?", other);
        jdbc.update("UPDATE ops_system_alert_event SET source_event_id='alpha:19' WHERE id=?", same);
        merge.ingest();
        var events = incidents();
        assertEquals(2, events.size());
        assertEquals(hash, events.getFirst().get("fingerprint"));
        assertEquals(2L, events.getFirst().get("signal_count"));
        assertNotEquals(hash, events.getLast().get("fingerprint"));
    }

    @Test
    void oneTaskSplitsByExceptionAndTheSameExceptionAccumulates() {
        taskSignal(SERVICE, TASK, "失败", NPE);
        taskSignal(SERVICE, TASK, "又失败", NPE);
        taskSignal(SERVICE, TASK, "失败", TIMEOUT);

        merge.ingest();

        var incidents = incidents();
        assertEquals(2, incidents.size(), "同一任务两种异常是两条事件");
        assertEquals("java.lang.NullPointerException", incidents.get(0).get("exception_class"));
        assertEquals(2L, incidents.get(0).get("signal_count"), "同一任务同一异常的第二次失败归进同一个事件");
        assertEquals("java.net.SocketTimeoutException", incidents.get(1).get("exception_class"));
        assertEquals(1L, incidents.get(1).get("signal_count"));
        assertEquals(TASK, incidents.get(0).get("logger_name"));
        assertEquals(TASK, incidents.get(1).get("logger_name"));
        assertNotEquals(incidents.get(0).get("fingerprint"), incidents.get(1).get("fingerprint"));
    }

    @Test
    void taskIncidentsAreNewFingerprintsSentForVerificationNotHardSignals() {
        taskSignal(SERVICE, TASK, "失败", NPE);

        merge.ingest();

        var incident = incidents().getFirst();
        assertEquals(SignalSupport.REASON_NEW, incident.get("reason"), "没核实过的新指纹走「新指纹」");
        assertNull(incident.get("direct_notified_at"), "任务失败不直通通报值班人");
        assertEquals(TASK, jdbc.queryForObject("SELECT logger_name FROM ops_signal_fingerprint", String.class), "字典条目也带着任务");
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM ops_signal_fingerprint", Long.class));

        clock.advance(61); // 攒批窗口 60 秒
        wireTurnStarter();
        var dispatched = dispatch.dispatch();

        assertEquals(1, dispatched.batches(), "攒批窗口到了就进批次派给巡检员工");
        assertEquals(1L, jdbc.queryForObject("SELECT dispatch_count FROM ops_signal_incident", Long.class));
    }

    @Test
    void channelEventsFormOneIncidentWhateverTheFailureReasonUnderTheWorkbenchLine() {
        enableLine(SignalSupport.XXL_TASK_CHANNEL_LINE, ENV, "agent-1", false);
        channelSignal("数据库查询失败：SSH 隧道认证失败", "a");
        channelSignal("数据库查询失败：SSH 隧道连接刚刚失败，请稍后重试", "b");
        channelSignal("数据库查询失败：SSH 隧道认证失败", "c");

        merge.ingest();

        var incidents = jdbc.queryForList("SELECT business_line_code, service_name, logger_name, exception_class, signal_count, reason, "
                + "message_template, representative_message, source_code, direct_notified_at FROM ops_signal_incident ORDER BY id");
        assertEquals(1, incidents.size(), "不按库拆，也不按失败原因拆：通道不可用就是一条事件");
        var incident = incidents.getFirst();
        assertEquals(SignalSupport.XXL_TASK_CHANNEL_LINE, incident.get("business_line_code"), "记在工作台名下，不记到受影响的业务线上");
        assertEquals(SignalSupport.XXL_TASK_CHANNEL_SERVICE, incident.get("service_name"));
        assertEquals(SignalSupport.XXL_TASK_CHANNEL_TITLE, incident.get("logger_name"), "事件的任务位是“采集通道不可用”");
        assertNull(incident.get("exception_class"), "通道事件没有堆栈，不会被解析出业务异常");
        assertEquals(3L, incident.get("signal_count"), "两种原因的三行都归进同一个事件");
        assertEquals(SignalSupport.XXL_TASK_CHANNEL_TITLE, incident.get("message_template"), "消息模板就是“采集通道不可用”本身：事件列只显示这一句，不随原因变");
        assertEquals("数据库查询失败：SSH 隧道认证失败", incident.get("representative_message"), "失败原因留在代表性消息里");
        assertEquals(SignalSupport.REASON_NEW, incident.get("reason"), "走“新指纹”，派给巡检员工核实");
        assertEquals("XXL_JOB_TASK", incident.get("source_code"));
        assertNull(incident.get("direct_notified_at"), "通道不可用不直通通报");
        assertEquals(1L, jdbc.queryForObject("SELECT COUNT(*) FROM ops_signal_fingerprint", Long.class), "字典里也只记一条");
    }

    /** 采集器记录失败时写的那一行：标题固定，消息是失败原因（XxlJobTaskSignalCollectorTest 核对采集器怎么写，这里只管归并）。 */
    private void channelSignal(String reason, String id) {
        ingest.ingestLog(new SignalIngestService.LogInput(SignalSupport.XXL_JOB_TASK, "channel:" + id, SignalSupport.XXL_TASK_CHANNEL_LINE,
                ENV, SignalSupport.XXL_TASK_CHANNEL_SERVICE, null, SignalSupport.XXL_TASK_CHANNEL_TITLE, reason, "ERROR",
                SignalSupport.EVENT_CATEGORY_XXL_JOB_FAILURE, "IllegalArgumentException", null, null, null,
                LocalDateTime.ofInstant(clock.instant(), ZoneId.systemDefault())));
    }

    @Test
    void elkIncidentsKeepTheirFingerprintsAndAnEmptyLogger() {
        signal(LINE, SERVICE, "cn.aslight.pay.PayService", "订单 123 扣款失败", STACK, null);
        taskSignal(SERVICE, TASK, "订单 123 扣款失败", STACK);

        merge.ingest();

        var incidents = incidents();
        assertEquals(2, incidents.size(), "ELK 的信号与任务失败的信号不会并成一个事件");
        var elk = incidents.get(0);
        assertNull(elk.get("logger_name"), "带堆栈的 ELK 事件 logger 仍为空，与改动前一致");
        assertEquals(elkFingerprint("cn.aslight.pay.PayService", "订单 123 扣款失败", STACK), elk.get("fingerprint"), "指纹逐位不变");
        var task = incidents.get(1);
        assertEquals(TASK, task.get("logger_name"));
        List<MergeRule> rules = ruleMapper.listEnabled().stream().map(rule -> SignalMergeService.toMergeRule(rule, json)).toList();
        assertEquals(new SignalFingerprint(List.of()).of(
                new Input(SERVICE, ENV, null, STACK, "订单 123 扣款失败", TASK, TASK), rules), task.get("fingerprint"));
    }

    @Test
    void markingOneTaskAsNoiseLeavesTheOthersAlone() {
        taskSignal(SERVICE, TASK, "失败", NPE);
        taskSignal(SERVICE, OTHER_TASK, "失败", NPE);
        merge.ingest();
        String noise = jdbc.queryForObject("SELECT fingerprint FROM ops_signal_incident WHERE logger_name = ?", String.class, TASK);
        jdbc.update("UPDATE ops_signal_fingerprint SET category = ? WHERE fingerprint = ?", SignalSupport.CATEGORY_NOISE, noise);

        taskSignal(SERVICE, TASK, "失败", NPE);
        taskSignal(SERVICE, OTHER_TASK, "失败", NPE);
        merge.ingest();

        var incidents = incidents();
        assertEquals(2, incidents.size(), "标了噪声的任务不再累加，也没有新事件");
        assertEquals(1L, incidents.get(0).get("signal_count"), "噪声任务的新失败被丢弃");
        assertEquals(2L, incidents.get(1).get("signal_count"), "同一异常的另一个任务不受影响");
    }
}
