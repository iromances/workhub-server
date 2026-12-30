package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.dao.ops.OpsMonitorMapper;
import cn.aslight.workhub.model.ops.OpsMonitorEntity;
import cn.aslight.workhub.service.ops.OpsMonitorSchemaInitializer;
import cn.aslight.workhub.service.ops.SeedFunctionCalls;
import cn.aslight.workhub.service.ops.XxlJobDatabaseQueryClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * xxl-job 任务失败采集（REQ-c7c6b289，T-05、T-07、T-11）：新失败按日志 ID 水位增量读、卡死按时间窗口查、静默任务按任务写，
 * 都经统一入口落到 H2 上的信号表。查询端用按 SQL 内容分发回执的假实现，并记下渲染后的 SQL 供断言。
 * 基座时钟是 2026-12-19T02:00:00Z，本机时区下是上午 10:00；xxl-job 库里的时间是库端本地时间，与它同口径。
 */
class XxlJobTaskSignalCollectorTest extends PatrolSignalTestBase {
    private static final String CURSOR = XxlJobTaskSignalCollector.CURSOR_PREFIX + "7";
    private static final DateTimeFormatter SQL_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final DateTimeFormatter ROUND_KEY = DateTimeFormatter.ofPattern("yyyyMMddHHmm");
    /** xxl-job 库里的时间是库端本地时间：和采集它的这台机器同口径，所以按本机时区从基座时钟换算。 */
    private static final LocalDateTime NOW = LocalDateTime.ofInstant(Instant.parse("2026-12-19T02:00:00Z"), ZoneId.systemDefault());

    private OpsMonitorMapper monitorLookup;
    private final ScriptedXxlJob client = new ScriptedXxlJob();
    private XxlJobTaskSignalCollector collector;

    @BeforeEach
    void collectorIsWired() throws Exception {
        applyXxlJobTaskSourceMigration();
        monitorLookup = mock(OpsMonitorMapper.class);
        collector = new XxlJobTaskSignalCollector(monitorLookup, mock(OpsMonitorSchemaInitializer.class), SeedFunctionCalls.with(client),
                sources, ingest, cursorMapper, notifier, incidentMapper, lifecycle, clock);
        monitors(monitor(7, "xxl_job", null));
    }

    private void monitors(OpsMonitorEntity... list) {
        when(monitorLookup.findAll("XXL_JOB", null, null, null, true, null, null)).thenReturn(List.of(list));
    }

    // ---- 新失败 ----

    @Test
    void theFirstRunOnlyOpensTheCursorAndDoesNotBackfill() {
        client.maxId = 500;

        var scan = collector.collect();

        assertEquals(new XxlJobTaskSignalCollector.Scan(1, 0, 0, 0, 0), scan);
        assertEquals(500L, cursorMapper.find(CURSOR), "以当前最大日志 ID 为基线");
        assertEquals(0, count("ops_system_alert_event"));
        verify(audit).operation(eq(SignalSupport.SYSTEM_ACTOR), any(), eq("SIGNAL_XXL_TASK_CURSOR_INIT"), eq("OPS_MONITOR"), eq("7"),
                isNull(), any(), eq("SUCCESS"), isNull(), isNull());
    }

    @Test
    void newFailuresBecomeOneSignalRowEachWithTheTaskAndTheExecutor() {
        client.maxId = 500;
        collector.collect();
        client.maxId = 502;
        client.failures.addAll(List.of(
                row("logId", 501L, "jobId", 23L, "jobDesc", "日终对账", "executorAppName", "scf-pay", "executorParam", "{}",
                        "triggerTime", "2026-12-19 09:58:00", "triggerCode", 200, "triggerMsg", "调度成功",
                        "handleTime", LocalDateTime.of(2026, 12, 19, 9, 59, 30), "handleCode", 500,
                        "handleMsg", "任务执行异常：java.lang.NullPointerException: Cannot invoke \"Order.getId()\" because \"order\" is null\n"
                                + "\tat com.demo.pay.SettleJob.run(SettleJob.java:88)\n\tat com.demo.pay.Main.main(Main.java:10)"),
                row("logId", 502L, "jobId", 41L, "jobDesc", "优惠券同步", "executorAppName", "scf-order",
                        "triggerTime", "2026-12-19 09:59:00", "triggerCode", 500, "triggerMsg", "connect timed out", "handleCode", 0)));

        var scan = collector.collect();

        assertEquals(new XxlJobTaskSignalCollector.Scan(1, 2, 2, 0, 0), scan);
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM ops_system_alert_event ORDER BY id");
        var execution = rows.get(0);
        assertEquals("XXL_JOB_TASK", execution.get("source_type"));
        assertEquals("xxl_job:501", execution.get("source_event_id"));
        assertEquals(LINE, execution.get("business_line_code"));
        assertEquals(ENV, execution.get("environment_code"));
        assertEquals("scf-pay", execution.get("service_name"), "服务是执行器的 app 名，也就是系统");
        assertEquals("job#23 日终对账", execution.get("title"));
        assertEquals("XXL_JOB_FAILURE", execution.get("event_category"));
        assertEquals("ERROR", execution.get("log_level"));
        assertEquals("任务执行异常：\njava.lang.NullPointerException: Cannot invoke \"Order.getId()\" because \"order\" is null\n"
                + "\tat com.demo.pay.SettleJob.run(SettleJob.java:88)\n\tat com.demo.pay.Main.main(Main.java:10)", execution.get("message"),
                "首行的中文前缀与异常类拆成两行，其余原样保留");
        assertEquals(execution.get("message"), execution.get("stack_trace"), "执行失败的堆栈与消息相同，指纹解析从里面取异常类与应用帧");
        assertNull(execution.get("error_type"), "执行失败不指定异常类型，由堆栈解析");
        assertEquals(LocalDateTime.of(2026, 12, 19, 9, 59, 30), occurredAt(execution), "发生时间是执行结果的时间");

        var trigger = rows.get(1);
        assertEquals("xxl_job:502", trigger.get("source_event_id"));
        assertEquals("job#41 优惠券同步", trigger.get("title"));
        assertEquals("scf-order", trigger.get("service_name"));
        assertEquals("调度失败：connect timed out", trigger.get("message"));
        assertNull(trigger.get("stack_trace"), "调度失败没有堆栈");
        assertEquals(LocalDateTime.of(2026, 12, 19, 9, 59, 0), occurredAt(trigger), "字符串形式的时间也按库端本地时间解析");

        assertEquals(502L, cursorMapper.find(CURSOR), "没读到上限时推进到本轮开始时的最大 ID");
        String page = client.sqls.getLast();
        assertTrue(page.contains("FROM `xxl_job`.`xxl_job_log` l"), page);
        assertTrue(page.contains("l.id > 500 AND l.id <= 502"), page);
        assertTrue(page.contains("LIMIT 5000"), page);
        assertFalse(page.contains("g.app_name IN"), "没配执行器条件时不按执行器过滤");
        assertEquals(LINE + "/" + ENV, client.scopes.getLast(), "按监测配置的业务线与环境路由到目标库");
    }

    @Test
    void rowsReadAgainAfterALostCursorAdvanceAreRejectedByTheUniqueKey() {
        client.maxId = 500;
        collector.collect();
        client.failures.add(failure(501));
        collector.collect();
        assertEquals(1, count("ops_system_alert_event"));

        // 模拟“行已写入、水位没推进”的那一轮：把水位拨回去再采一次
        jdbc.update("UPDATE ops_signal_cursor SET last_id = 500 WHERE name = ?", CURSOR);

        var scan = collector.collect();

        assertEquals(1, scan.rows());
        assertEquals(0, scan.written());
        assertEquals(1, scan.duplicates());
        assertEquals(1, count("ops_system_alert_event"), "不产生重复的信号行");
    }

    @Test
    void reachingTheLimitOnlyAdvancesToTheLastRowRead() {
        client.maxId = 500;
        collector.collect();
        for (long id = 501; id <= 500 + XxlJobTaskSignalCollector.MAX_ROWS; id++) client.failures.add(failure(id));
        client.maxId = 9000;

        var scan = collector.collect();

        assertEquals(XxlJobTaskSignalCollector.MAX_ROWS, scan.rows());
        assertEquals(XxlJobTaskSignalCollector.MAX_ROWS, scan.written());
        assertEquals(500L + XxlJobTaskSignalCollector.MAX_ROWS, cursorMapper.find(CURSOR), "读到上限时只推进到最后一行，不越过它");
    }

    @Test
    void aRowWithoutALogIdIsCountedAsRejectedAndDoesNotBlockTheOthers() {
        client.maxId = 500;
        collector.collect();
        client.maxId = 502;
        client.failures.add(row("jobId", 23L, "jobDesc", "没有日志 ID"));
        client.failures.add(failure(502));

        var scan = collector.collect();

        assertEquals(1, scan.rejected());
        assertEquals(1, scan.written());
        assertEquals(1, count("ops_system_alert_event"));
        assertEquals(502L, cursorMapper.find(CURSOR), "坏行不挡住水位");
    }

    @Test
    void aConfiguredExecutorNarrowsTheQueryToThatSystem() {
        monitors(monitor(7, "xxl_job", "scf-pay,scf-order"));
        client.maxId = 500;

        collector.collect();
        collector.collect();

        assertTrue(client.sqls.getLast().contains("AND g.app_name IN ('scf-pay','scf-order')"), client.sqls.getLast());
    }

    @Test
    void aDisabledSourceSkipsTheWholeRoundWithoutTouchingTheCursor() {
        client.maxId = 500;
        collector.collect();
        client.failures.add(failure(501));
        client.maxId = 501;
        jdbc.update("UPDATE ops_signal_source SET enabled = 0 WHERE source_code = 'XXL_JOB_TASK'");

        assertEquals(new XxlJobTaskSignalCollector.Scan(0, 0, 0, 0, 0), collector.collect());
        assertEquals(0, collector.ingestStuck(monitor(7, "xxl_job", null)));
        assertEquals(0, collector.ingestSilent(monitor(7, "xxl_job", null)));
        assertEquals(500L, cursorMapper.find(CURSOR), "水位不动");
        assertEquals(1, client.sqls.size(), "停用后不再查询：只有建立水位那一轮的一条");

        jdbc.update("UPDATE ops_signal_source SET enabled = 1 WHERE source_code = 'XXL_JOB_TASK'");
        assertEquals(1, collector.collect().written(), "重新启用后从原水位继续，停用期间的失败不丢");
    }

    @Test
    void oneFailingDatabaseDoesNotStopTheOthersAndAllFailingFailsTheJob() {
        monitors(monitor(7, "broken", null), monitor(8, "xxl_job", null));
        client.failForDatabase = "broken";

        var scan = collector.collect();

        assertEquals(2, scan.monitors());
        assertNull(cursorMapper.find(XxlJobTaskSignalCollector.CURSOR_PREFIX + "7"), "失败的库水位不动（这次连基线都没建）");
        assertEquals(1000L, cursorMapper.find(XxlJobTaskSignalCollector.CURSOR_PREFIX + "8"), "另一个库照常");
        verify(audit).operation(eq(SignalSupport.SYSTEM_ACTOR), any(), eq("SIGNAL_XXL_TASK_COLLECT_FAILED"), eq("OPS_MONITOR"), eq("7"),
                isNull(), isNull(), eq("FAILURE"), eq("IllegalStateException: 目标库不可达"), isNull());

        client.failForDatabase = null;
        client.failure = new IllegalStateException("MCP 目标不可用");
        assertThrows(IllegalStateException.class, () -> collector.collect(), "一个库都没读成时任务记为失败");
    }

    @Test
    void aDatabaseThatKeepsFailingIsAuditedWhenItStartsAndThenEveryTenthRound() {
        monitors(monitor(7, "broken", null), monitor(8, "xxl_job", null));
        client.failForDatabase = "broken";

        collector.collect();

        assertEquals(1, failureAudits("7"), "刚开始失败：记一条");
        for (int round = 2; round < XxlJobTaskSignalCollector.FAILURE_REPEAT_ROUNDS; round++) collector.collect();
        assertEquals(1, failureAudits("7"), "连续失败期间不再记");
        assertEquals(0, failureAudits("8"), "读得通的库不记");

        collector.collect();

        assertEquals(2, failureAudits("7"), "到间隔轮数再记一条");
        verify(audit).operation(eq(SignalSupport.SYSTEM_ACTOR), any(), eq("SIGNAL_XXL_TASK_COLLECT_FAILED"), eq("OPS_MONITOR"), eq("7"),
                isNull(), isNull(), eq("FAILURE"),
                eq("连续 " + XxlJobTaskSignalCollector.FAILURE_REPEAT_ROUNDS + " 轮失败：IllegalStateException: 目标库不可达"), isNull());
    }

    @Test
    void aRoundThatReadsWellMakesTheNextFailureCountFromOneAgain() {
        monitors(monitor(7, "broken", null), monitor(8, "xxl_job", null));
        client.failForDatabase = "broken";
        collector.collect();
        collector.collect();

        client.failForDatabase = null;
        collector.collect();
        client.failForDatabase = "broken";
        collector.collect();

        assertEquals(2, failureAudits("7"), "中间读成了一轮，再失败按新的失败记");
        verify(audit, Mockito.times(2)).operation(eq(SignalSupport.SYSTEM_ACTOR), any(), eq("SIGNAL_XXL_TASK_COLLECT_FAILED"), eq("OPS_MONITOR"), eq("7"),
                isNull(), isNull(), eq("FAILURE"), eq("IllegalStateException: 目标库不可达"), isNull());
    }

    @Test
    void eachMonitorCountsItsOwnConsecutiveRounds() {
        monitors(monitor(7, "broken", null), monitor(8, "xxl_job", null));
        client.failForDatabase = "broken";
        for (int round = 1; round <= XxlJobTaskSignalCollector.FAILURE_REPEAT_ROUNDS; round++) collector.collect();

        client.failForDatabase = "xxl_job";
        collector.collect();

        assertEquals(2, failureAudits("7"));
        assertEquals(1, failureAudits("8"), "另一个库刚开始失败，照常记一条");
        verify(audit).operation(eq(SignalSupport.SYSTEM_ACTOR), any(), eq("SIGNAL_XXL_TASK_COLLECT_FAILED"), eq("OPS_MONITOR"), eq("8"),
                isNull(), isNull(), eq("FAILURE"), eq("IllegalStateException: 目标库不可达"), isNull());
    }

    // ---- 采集通道不可用 ----

    @Test
    void aDatabaseThatCannotBeReadAlsoRaisesAChannelEvent() {
        monitors(monitor(7, "broken", null), monitor(8, "xxl_job", null));
        client.failForDatabase = "broken";

        collector.collect();

        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM ops_system_alert_event");
        assertEquals(1, rows.size(), "读得通的库没有新失败，这一轮只有通道事件");
        var row = rows.getFirst();
        assertEquals("XXL_JOB_TASK", row.get("source_type"));
        assertEquals(SignalSupport.XXL_TASK_CHANNEL_TITLE, row.get("title"));
        assertEquals("目标库不可达", row.get("message"), "消息是失败原因：归并按它分开，事件列也显示它");
        assertEquals("IllegalStateException", row.get("error_type"));
        assertNull(row.get("stack_trace"), "通道事件没有堆栈，不会被当成业务异常解析");
        assertEquals(SignalSupport.XXL_TASK_CHANNEL_SERVICE, row.get("service_name"));
        assertEquals(SignalSupport.XXL_TASK_CHANNEL_LINE, row.get("business_line_code"), "通道是平台自己的事，记在工作台名下");
        assertEquals(ENV, row.get("environment_code"), "环境沿用监测配置的");
        assertEquals("XXL_JOB_FAILURE", row.get("event_category"));
        assertTrue(String.valueOf(row.get("source_event_id")).startsWith("channel:"), String.valueOf(row.get("source_event_id")));
        assertEquals(NOW, occurredAt(row), "发生时间是记录时的本机时间");
    }

    @Test
    void theChannelEventFollowsTheFailureCadenceAndRestartsAfterTheDatabaseReadsAgain() {
        monitors(monitor(7, "broken", null), monitor(8, "xxl_job", null));
        client.failForDatabase = "broken";
        collector.collect();
        for (int round = 2; round < XxlJobTaskSignalCollector.FAILURE_REPEAT_ROUNDS; round++) {
            clock.advance(60);
            collector.collect();
        }
        assertEquals(1, count("ops_system_alert_event"), "连续失败期间不每轮都写");

        clock.advance(60);
        collector.collect();
        assertEquals(2, count("ops_system_alert_event"), "到间隔轮数再写一行，事件靠它保持活跃");

        client.failForDatabase = null;
        collector.collect();
        assertEquals(2, count("ops_system_alert_event"), "读通了就没有新行，两轮都成功后处理通道事件");

        client.failForDatabase = "broken";
        clock.advance(60);
        collector.collect();
        assertEquals(3, count("ops_system_alert_event"), "读成一轮之后再失败，按新的失败写");
    }

    @Test
    void monitorsFailingForTheSameReasonInOneRoundShareOneChannelEvent() {
        monitors(monitor(7, "broken", null), monitor(8, "xxl_job", null));
        client.failure = new IllegalStateException("MCP 目标不可用");

        assertThrows(IllegalStateException.class, () -> collector.collect(), "一个库都没读成时任务记为失败");

        assertEquals(1, count("ops_system_alert_event"), "同一轮里同一条原因只留一行（归并成一条事件，不按库也不按原因拆）");
        assertEquals("MCP 目标不可用", jdbc.queryForObject("SELECT message FROM ops_system_alert_event", String.class));
        assertEquals(2, failureAudits("7") + failureAudits("8"), "每条监测配置的失败审计照旧各记各的");
    }

    @Test
    void aChannelEventThatCannotBeWrittenDoesNotHideTheCollectionFailure() {
        OpsMonitorEntity envless = monitor(9, "xxl_job", null);
        envless.setEnvironmentCode("");
        monitors(envless);
        client.failure = new IllegalStateException("MCP 目标不可用");

        assertThrows(IllegalStateException.class, () -> collector.collect());

        assertEquals(0, count("ops_system_alert_event"), "没有环境的监测配置写不进通道事件");
        assertEquals(1, failureAudits("9"), "失败审计和日志照常记下");
    }

    @Test
    void theExceptionLineIsSplitFromItsChinesePrefixOnly() {
        assertEquals("任务执行异常：\njava.lang.RuntimeException: 超时\n\tat a.B.c(B.java:1)",
                XxlJobTaskSignalCollector.splitExceptionLine("任务执行异常：java.lang.RuntimeException: 超时\n\tat a.B.c(B.java:1)"));
        assertEquals("java.lang.RuntimeException: 超时", XxlJobTaskSignalCollector.splitExceptionLine("java.lang.RuntimeException: 超时"),
                "首行本来以异常类开头的原样返回");
        assertEquals("Cannot invoke \"com.demo.Order.getId()\" because the order is null",
                XxlJobTaskSignalCollector.splitExceptionLine("Cannot invoke \"com.demo.Order.getId()\" because the order is null"),
                "普通消息里出现的类名不拆");
        assertEquals("exit value(1)", XxlJobTaskSignalCollector.splitExceptionLine("exit value(1)"));
        assertEquals("任务执行结果异常:\ncom.demo.BizException: 余额不足",
                XxlJobTaskSignalCollector.splitExceptionLine("任务执行结果异常: com.demo.BizException: 余额不足"), "英文冒号的前缀也拆");
    }

    @Test
    void anInvalidExecutorOrDatabaseNameFailsThatMonitorBeforeQueryingWithIt() {
        assertThrows(IllegalArgumentException.class, () -> XxlJobTaskSignalCollector.executorFilter("scf-pay; DROP TABLE x"));
        monitors(monitor(7, "xxl_job", "scf-pay; DROP TABLE x"));
        client.maxId = 500;
        assertEquals(0, collector.collect().rows(), "建立水位那一轮还用不到执行器条件");
        int before = client.sqls.size();
        assertThrows(IllegalStateException.class, () -> collector.collect(), "唯一一条监测采集失败时任务记为失败");
        assertEquals(before + 1, client.sqls.size(), "读上界之后、读失败页之前就被拒了");
        assertEquals(500L, cursorMapper.find(CURSOR), "失败的那一轮水位不动");

        monitors(monitor(8, "xxl job", null));
        assertThrows(IllegalStateException.class, () -> collector.collect(), "库名只允许字母、数字和下划线");
        assertEquals(before + 1, client.sqls.size(), "库名不合法时连上界都不查");
    }

    // ---- 卡死 ----

    @Test
    void stuckExecutionsAreWrittenOncePerTaskWithinTheLookbackWindow() {
        client.stuck.add(row("logId", 900L, "jobId", 23L, "jobDesc", "日终对账", "executorAppName", "scf-pay",
                "triggerTime", SQL_TIME.format(NOW.minusHours(3)), "triggerCode", 200, "triggerMsg", "调度成功"));

        assertEquals(1, collector.ingestStuck(monitor(7, "xxl_job", null)));

        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM ops_system_alert_event");
        assertEquals("xxl_job:900:stuck", row.get("source_event_id"));
        assertEquals("job#23 日终对账", row.get("title"));
        assertEquals("scf-pay", row.get("service_name"));
        assertEquals("STUCK", row.get("error_type"));
        assertEquals("卡死（回调丢失）：任务触发成功后超过 120 分钟仍没有执行结果", row.get("message"));
        assertEquals(NOW.minusHours(1), occurredAt(row), "算作卡死的时刻：触发时间加阈值");
        String sql = client.sqls.getLast();
        assertTrue(sql.contains("l.trigger_code = 200 AND (l.handle_code = 0 OR l.handle_code IS NULL)"), sql);
        assertTrue(sql.contains("l.trigger_time < '" + SQL_TIME.format(NOW.minusHours(2)) + "' AND l.trigger_time >= '"
                + SQL_TIME.format(NOW.minusHours(8)) + "'"), "卡死阈值线往前回看 6 小时：" + sql);

        assertEquals(0, collector.ingestStuck(monitor(7, "xxl_job", null)), "同一行下一轮再查到时不重复写入");
        assertEquals(1, count("ops_system_alert_event"));
    }

    // ---- 静默任务 ----

    @Test
    void silentTasksAreWrittenPerTaskAndAgainEveryRoundWhileTheyStaySilent() {
        client.silent.addAll(List.of(
                row("jobId", 23L, "jobDesc", "日终对账", "executorAppName", "scf-pay", "triggerNextTime", SQL_TIME.format(NOW.minusMinutes(20))),
                row("jobId", 24L, "jobDesc", null, "executorAppName", null, "triggerNextTime", null)));

        assertEquals(2, collector.ingestSilent(monitor(7, "xxl_job", null)));

        List<Map<String, Object>> rows = jdbc.queryForList("SELECT * FROM ops_system_alert_event ORDER BY id");
        assertEquals("xxl_job:job23:s" + NOW.format(ROUND_KEY), rows.get(0).get("source_event_id"), "唯一 ID 带本轮的时间键");
        assertEquals("job#23 日终对账", rows.get(0).get("title"));
        assertEquals("SILENT", rows.get(0).get("error_type"));
        assertEquals("调度停摆（该跑没跑）：任务已启用，但下一次触发时间已过去 20 分钟", rows.get(0).get("message"));
        assertEquals(NOW.minusMinutes(10), occurredAt(rows.get(0)), "算作静默的时刻：下一次触发时间加宽限");
        assertEquals("job#24", rows.get(1).get("title"), "没有描述时只有编号");
        assertEquals("BL000012:PROD:XXL_JOB", rows.get(1).get("service_name"), "关联不到执行器组时退到监测对象");
        assertEquals("调度停摆（该跑没跑）：任务已启用，但没有下一次触发时间", rows.get(1).get("message"));
        assertTrue(client.sqls.getLast().contains("i.trigger_next_time < '" + SQL_TIME.format(NOW.minusMinutes(10)) + "'"), client.sqls.getLast());

        assertEquals(0, collector.ingestSilent(monitor(7, "xxl_job", null)), "同一轮重复执行不重复写入");
        clock.advance(1800);
        assertEquals(2, collector.ingestSilent(monitor(7, "xxl_job", null)), "下一轮巡检再各写一行，事件靠它保持活跃");
        assertEquals(4, count("ops_system_alert_event"));
    }

    @Test
    void tooManySilentTasksCollapseIntoOneWholeDatabaseEvent() {
        for (int id = 1; id <= XxlJobTaskSignalCollector.SILENT_AGGREGATE_ABOVE + 1; id++) {
            client.silent.add(row("jobId", id, "jobDesc", "任务" + id, "executorAppName", "scf-pay", "triggerNextTime", SQL_TIME.format(NOW.minusHours(1))));
        }

        assertEquals(1, collector.ingestSilent(monitor(7, "xxl_job", null)));

        Map<String, Object> row = jdbc.queryForMap("SELECT * FROM ops_system_alert_event");
        assertEquals("xxl_job:jobs:s" + NOW.format(ROUND_KEY), row.get("source_event_id"));
        assertEquals(XxlJobTaskSignalCollector.AGGREGATE_TITLE, row.get("title"));
        assertEquals("BL000012:PROD:XXL_JOB", row.get("service_name"));
        assertEquals("调度停摆（该跑没跑）：这个 xxl-job 库里有超过 20 个启用的任务没有按时触发，多半是调度器本身异常", row.get("message"));
    }

    private void collectFailure(boolean dispatch) {
        merge.ingest();
        client.maxId = 500;
        collector.collect();
        client.maxId = 501;
        client.failures.add(taskFailure(501, dispatch, NOW.minusMinutes(2)));
        collector.collect();
        client.failures.clear();
        merge.ingest();
    }

    private Map<String, Object> taskFailure(long logId, boolean dispatch, LocalDateTime at) {
        return row("logId", logId, "jobId", 23L, "jobDesc", "日终对账", "executorAppName", "scf-pay",
                "triggerTime", at, "triggerCode", dispatch ? 500 : 200, "triggerMsg", "timeout",
                "handleTime", at, "handleCode", dispatch ? 0 : 500, "handleMsg", "java.lang.IllegalStateException: 日终失败");
    }

    private cn.aslight.workhub.model.ops.signal.SignalIncidentEntity latest() {
        return incidentMapper.list(LINE, ENV, null, null, null, null, 1, 0).getFirst();
    }

    @Test
    void onlySubsequentExecutionSuccessStopsExecutionFailureAndClosesItsTicket() {
        collectFailure(false);
        var event = latest();
        var linked = ticket(LINE, event.getFingerprint(), "PENDING_DEV");
        incidentMapper.updateTicket(event.getId(), linked.getId(), nowUtc());
        client.maxId = 502;
        clock.advance(60);
        collector.collect();
        assertEquals("ACTIVE", latest().getStatus(), "没有数据不算恢复");
        var success = row("jobId", 23L, "executorAppName", "scf-pay", "dispatchId", 502L, "dispatchedAt", NOW);
        client.recovery.add(success);
        collector.collect();
        assertEquals("ACTIVE", latest().getStatus(), "仅调度成功不能停止执行失败");
        success.put("executionId", 500L);
        success.put("executedAt", NOW);
        collector.collect();
        assertEquals("ACTIVE", latest().getStatus(), "更早的一次任务晚到的成功回调无效");
        success.put("executionId", 502L);
        success.put("executedAt", NOW.minusMinutes(3));
        collector.collect();
        assertEquals("ACTIVE", latest().getStatus());
        success.put("executedAt", NOW);
        collector.collect();
        assertEquals("STOPPED", latest().getStatus());
        assertEquals("CLOSED", ticketMapper.findById(linked.getId()).getStatus());
        assertEquals(nowUtc(), ticketMapper.findById(linked.getId()).getClosedAt());
        assertTrue(latest().getStopReason().contains("执行成功"));
        assertTrue(client.sqls.getLast().contains("i.id IN (23)"));
        clock.advance(60);
        client.maxId = 503;
        client.failures.add(taskFailure(503, false, NOW.plusMinutes(1)));
        collector.collect();
        merge.ingest();
        assertEquals("RECURRENT", latest().getPhase());
        assertEquals(event.getId(), latest().getPreviousIncidentId());
        assertNull(latest().getRelatedTicketId());
        assertEquals(1, latest().getRecurrenceCount());
        collector.collect();
        assertEquals("ACTIVE", latest().getStatus(), "先前的成功不能覆盖复现");
    }

    @Test
    void dispatchSuccessCanStopADispatchFailureButLeavesDevelopmentAndExecutionFailureAlone() {
        collectFailure(true);
        var event = latest();
        var linked = ticket(LINE, event.getFingerprint(), "DEVELOPING");
        incidentMapper.updateTicket(event.getId(), linked.getId(), nowUtc());
        client.maxId = 502;
        clock.advance(60);
        client.recovery.add(row("jobId", 23L, "executorAppName", "scf-pay", "dispatchId", 502L, "dispatchedAt", NOW));
        client.failures.add(taskFailure(502, false, NOW.plusSeconds(30)));
        collector.collect();
        merge.ingest();
        assertEquals("STOPPED", incidentMapper.findById(event.getId()).getStatus());
        assertEquals("DEVELOPING", ticketMapper.findById(linked.getId()).getStatus());
        assertEquals("ACTIVE", latest().getStatus());
        assertTrue(!latest().getId().equals(event.getId()));
        client.failures.clear();
        client.maxId = 503;
        client.failures.add(taskFailure(503, true, NOW.plusSeconds(50)));
        collector.collect();
        merge.ingest();
        assertEquals(1, incidentMapper.count(LINE, ENV, "RECURRENT", null, null, null));
    }

    @Test
    void stuckRequiresTheOriginalLogsAndFailureIsForwardedDespiteTheCursor() {
        merge.ingest();
        collector.collect();
        var monitor = monitor(7, "xxl_job", null);
        client.stuck.add(taskFailure(901, false, NOW.minusHours(3)));
        client.stuck.add(taskFailure(902, false, NOW.minusHours(3)));
        assertEquals(2, collector.ingestStuck(monitor));
        merge.ingest();
        var event = latest();
        var one = taskFailure(901, false, NOW);
        one.put("stillStuck", true);
        client.callbacks.add(one);
        collector.collect();
        assertEquals("ACTIVE", latest().getStatus());
        one.put("stillStuck", false);
        collector.collect();
        assertEquals("ACTIVE", latest().getStatus(), "另一条原日志没有回执");
        var two = taskFailure(902, false, NOW);
        two.put("handleCode", 200);
        two.put("stillStuck", false);
        client.callbacks.add(two);
        collector.collect();
        assertEquals("STOPPED", latest().getStatus());
        assertTrue(latest().getStopReason().contains("转为执行失败"));
        merge.ingest();
        assertEquals("ACTIVE", latest().getStatus());
        assertEquals(1, latest().getSignalCount());
        client.stuck.clear();
        clock.advance(3600);
        client.stuck.add(taskFailure(903, false, NOW.minusMinutes(90)));
        collector.ingestStuck(monitor);
        merge.ingest();
        assertEquals(event.getId(), latest().getPreviousIncidentId());
        assertEquals("RECURRENT", latest().getPhase());
    }

    @Test
    void silentTaskMustRemainEnabledAndActuallyTriggerAgain() {
        merge.ingest();
        collector.collect();
        var monitor = monitor(7, "xxl_job", null);
        var task = row("jobId", 23L, "jobDesc", "日终对账", "executorAppName", "scf-pay", "triggerNextTime", NOW.minusHours(1));
        client.silent.add(task);
        collector.ingestSilent(monitor);
        merge.ingest();
        var original = latest();
        clock.advance(60);
        task.put("enabled", 0);
        task.put("triggerNextTime", NOW.plusHours(1));
        task.put("lastTrigger", NOW);
        client.recovery.add(task);
        collector.collect();
        assertEquals("ACTIVE", latest().getStatus());
        task.put("enabled", 1);
        task.remove("lastTrigger");
        collector.collect();
        assertEquals("ACTIVE", latest().getStatus());
        task.put("lastTrigger", NOW);
        collector.collect();
        assertEquals("STOPPED", latest().getStatus());
        clock.advance(3600);
        task.put("triggerNextTime", NOW.plusMinutes(5));
        collector.ingestSilent(monitor);
        merge.ingest();
        assertEquals(original.getId(), latest().getPreviousIncidentId());
        assertEquals("RECURRENT", latest().getPhase());
    }

    @Test
    void channelNeedsTwoCompleteRoundsAndRemovedMonitorsDoNotCountAsRecovered() {
        merge.ingest();
        var a = monitor(7, "broken", null);
        var b = monitor(8, "other", null);
        monitors(a, b);
        client.failForDatabase = "broken";
        collector.collect();
        merge.ingest();
        long id = incidentMapper.channelIncidents(ENV).getFirst();
        monitors(b);
        clock.advance(60);
        collector.collect();
        clock.advance(60);
        collector.collect();
        assertEquals("ACTIVE", incidentMapper.findById(id).getStatus());
        client.failForDatabase = null;
        monitors(a, b);
        clock.advance(60);
        collector.collect();
        collector.collect();
        assertEquals("ACTIVE", incidentMapper.findById(id).getStatus(), "同一分钟重复调用只计一轮");
        client.failForDatabase = "other";
        clock.advance(60);
        collector.collect();
        client.failForDatabase = null;
        clock.advance(60);
        collector.collect();
        assertEquals("ACTIVE", incidentMapper.findById(id).getStatus());
        clock.advance(60);
        collector.collect();
        assertEquals("STOPPED", incidentMapper.findById(id).getStatus());
        assertEquals(0, count("ops_signal_failed_monitor"));
    }

    /** 让真实只读模板跑在本地模拟调度库中，覆盖先写调度、下一轮才补回调的水位边界。 */
    private void useLocalJobDatabase() {
        jdbc.execute("CREATE SCHEMA xxl_job");
        jdbc.execute("CREATE TABLE xxl_job.xxl_job_group(id BIGINT, app_name VARCHAR(64))");
        jdbc.execute("CREATE TABLE xxl_job.xxl_job_info(id BIGINT, job_group BIGINT, job_desc VARCHAR(64), "
                + "trigger_status INT, trigger_next_time DATETIME)");
        jdbc.execute("CREATE TABLE xxl_job.xxl_job_log(id BIGINT PRIMARY KEY, job_id BIGINT, executor_param VARCHAR(64), "
                + "trigger_time DATETIME, trigger_code INT, trigger_msg VARCHAR(64), handle_time DATETIME, "
                + "handle_code INT, handle_msg VARCHAR(128))");
        jdbc.update("INSERT INTO xxl_job.xxl_job_group VALUES (1, 'scf-pay')");
        jdbc.update("INSERT INTO xxl_job.xxl_job_info VALUES (23, 1, '日终对账', 1, ?)", NOW.plusHours(1));
        collector = new XxlJobTaskSignalCollector(monitorLookup, mock(OpsMonitorSchemaInitializer.class),
                SeedFunctionCalls.with((line, env, sql) -> jdbc.queryForList(sql)),
                sources, ingest, cursorMapper, notifier, incidentMapper, lifecycle, clock);
        merge.ingest();
        collector.collect();
    }

    private void execution(long logId, LocalDateTime at, int code) {
        jdbc.update("INSERT INTO xxl_job.xxl_job_log VALUES (?, 23, NULL, ?, 200, NULL, ?, ?, 'java.lang.IllegalStateException: 日终失败')",
                logId, at, code == 0 ? null : at, code);
    }

    @Test
    void callbackAfterCursorAdvancesIsFollowedThroughFailureSuccessAndRecurrence() {
        useLocalJobDatabase();
        execution(501, NOW.minusMinutes(3), 0);
        assertEquals(0, collector.collect().written());
        assertEquals(501L, cursorMapper.find(CURSOR));
        assertEquals(1, count("ops_signal_pending_execution"));
        assertEquals(0, collector.collect().written(), "执行中不能算失败");
        jdbc.update("UPDATE xxl_job.xxl_job_log SET handle_code=500, handle_time=? WHERE id=501", NOW.minusMinutes(2));
        assertEquals(1, collector.collect().written());
        assertEquals(0, count("ops_signal_pending_execution"));
        merge.ingest();
        var original = latest();
        assertEquals("DISCOVERED", original.getPhase());
        execution(502, NOW.minusMinutes(1), 0);
        collector.collect();
        assertEquals("ACTIVE", latest().getStatus());
        jdbc.update("UPDATE xxl_job.xxl_job_log SET handle_code=200, handle_time=? WHERE id=502", NOW);
        collector.collect();
        assertEquals("STOPPED", latest().getPhase());
        assertEquals(0, count("ops_signal_pending_execution"));
        clock.advance(60);
        execution(503, NOW.plusSeconds(1), 0);
        collector.collect();
        jdbc.update("UPDATE xxl_job.xxl_job_log SET handle_code=500, handle_time=? WHERE id=503", NOW.plusSeconds(30));
        assertEquals(1, collector.collect().written());
        assertEquals(0, collector.collect().written(), "失败回调只入库一次");
        merge.ingest();
        assertEquals(original.getId(), latest().getPreviousIncidentId());
        assertEquals("RECURRENT", latest().getPhase());
        assertEquals(2, count("ops_system_alert_event"));
    }

    @Test
    void aPendingTriggerThatFailsThenSucceedsMayRecurEvenWithDifferentErrorText() {
        useLocalJobDatabase();
        jdbc.update("INSERT INTO xxl_job.xxl_job_log VALUES (501, 23, NULL, ?, 0, NULL, NULL, 0, NULL)", NOW.minusMinutes(3));
        assertEquals(0, collector.collect().written());
        assertEquals(1, count("ops_signal_pending_execution"));
        jdbc.update("UPDATE xxl_job.xxl_job_log SET trigger_code=500, trigger_msg='连接失败' WHERE id=501");
        assertEquals(1, collector.collect().written());
        merge.ingest();
        var original = latest();
        assertEquals(0, count("ops_signal_pending_execution"));
        execution(502, NOW.minusMinutes(2), 0);
        collector.collect();
        assertEquals("STOPPED", latest().getPhase(), "调度可以先于执行恢复");
        jdbc.update("INSERT INTO xxl_job.xxl_job_log VALUES (503, 23, NULL, ?, 500, '路由失败', NULL, 0, NULL)", NOW.minusMinutes(1));
        collector.collect();
        merge.ingest();
        assertEquals("RECURRENT", latest().getPhase());
        assertEquals(original.getId(), latest().getPreviousIncidentId());
        assertEquals(1, count("ops_signal_pending_execution"));
    }

    @Test
    void poolSilenceNeedsActualTriggersAndNoRemainingSilentTask() {
        useLocalJobDatabase();
        var monitor = monitor(7, "xxl_job", null);
        for (long id = 24; id <= 43; id++) {
            jdbc.update("INSERT INTO xxl_job.xxl_job_info VALUES (?, 1, '日终处理', 1, NULL)", id);
        }
        jdbc.update("UPDATE xxl_job.xxl_job_info SET trigger_next_time=?", NOW.minusHours(1));
        assertEquals(1, collector.ingestSilent(monitor));
        merge.ingest();
        assertEquals("整库任务", latest().getLoggerName());
        jdbc.update("UPDATE xxl_job.xxl_job_info SET trigger_next_time=? WHERE id<>43", NOW.plusMinutes(30));
        for (long id = 23; id <= 43; id++) {
            jdbc.update("INSERT INTO xxl_job.xxl_job_log VALUES (?, ?, NULL, ?, 200, NULL, ?, 200, NULL)",
                    id, id, NOW.plusSeconds(10), NOW.plusSeconds(11));
        }
        clock.advance(60);
        collector.collect();
        assertEquals("ACTIVE", latest().getStatus(), "仍有一个未恢复的任务");
        jdbc.update("UPDATE xxl_job.xxl_job_info SET trigger_next_time=? WHERE id=43", NOW.plusMinutes(30));
        collector.collect();
        assertEquals("STOPPED", latest().getPhase());
        assertTrue(latest().getStopReason().contains("整库调度已恢复"));
    }

    @Test
    void confirmedStuckCompletionAndCallbackDoNotDoubleCountTheSameFailure() {
        useLocalJobDatabase();
        execution(501, NOW.minusHours(3), 0);
        collector.collect();
        assertEquals(1, collector.ingestStuck(monitor(7, "xxl_job", null)));
        merge.ingest();
        var stuck = latest();
        jdbc.update("UPDATE xxl_job.xxl_job_log SET handle_code=500, handle_time=? WHERE id=501", NOW);
        collector.collect();
        assertEquals("STOPPED", incidentMapper.findById(stuck.getId()).getStatus());
        merge.ingest();
        assertEquals("DISCOVERED", latest().getPhase());
        assertEquals(1, latest().getSignalCount());
        assertEquals(2, count("ops_system_alert_event"));
        assertEquals(0, count("ops_signal_pending_execution"));
    }

    // ---- 测试数据 ----

    /** 某条监测配置到目前为止写了几条采集失败审计。 */
    private int failureAudits(String monitorId) {
        return (int) Mockito.mockingDetails(audit).getInvocations().stream()
                .filter(call -> "SIGNAL_XXL_TASK_COLLECT_FAILED".equals(call.getArgument(2)) && monitorId.equals(call.getArgument(4)))
                .count();
    }

    private static OpsMonitorEntity monitor(long id, String database, String executor) {
        OpsMonitorEntity entity = new OpsMonitorEntity();
        entity.setId(id);
        entity.setMonitorType("XXL_JOB");
        entity.setMonitorKey(LINE + ":" + ENV + ":XXL_JOB");
        entity.setBusinessLineCode(LINE);
        entity.setEnvironmentCode(ENV);
        entity.setName("测试 XXL-JOB");
        entity.setXxlJobDatabaseName(database);
        entity.setExecutorAppName(executor);
        entity.setEnabled(true);
        return entity;
    }

    private static Map<String, Object> failure(long logId) {
        return row("logId", logId, "jobId", 23L, "jobDesc", "日终对账", "executorAppName", "scf-pay", "triggerTime", "2026-12-19 09:58:00",
                "triggerCode", 200, "handleTime", "2026-12-19 09:59:00", "handleCode", 500, "handleMsg", "java.lang.RuntimeException: 失败 " + logId);
    }

    /** H2 的 DATETIME 经 JdbcTemplate 取出来是 Timestamp，统一成本地时间再比较。 */
    private static LocalDateTime occurredAt(Map<String, Object> row) {
        Object value = row.get("occurred_at");
        return value instanceof java.sql.Timestamp timestamp ? timestamp.toLocalDateTime() : (LocalDateTime) value;
    }

    private static Map<String, Object> row(Object... pairs) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (int at = 0; at < pairs.length; at += 2) row.put((String) pairs[at], pairs[at + 1]);
        return row;
    }

    /** 按模板内容分发回执的假查询端；记下渲染后的 SQL 与路由范围供断言。 */
    private static final class ScriptedXxlJob implements XxlJobDatabaseQueryClient {
        long maxId = 1000;
        final List<Map<String, Object>> failures = new ArrayList<>();
        final List<Map<String, Object>> recovery = new ArrayList<>();
        final List<Map<String, Object>> callbacks = new ArrayList<>();
        final List<Map<String, Object>> pool = new ArrayList<>();
        final List<Map<String, Object>> stuck = new ArrayList<>();
        final List<Map<String, Object>> silent = new ArrayList<>();
        final List<String> sqls = new ArrayList<>();
        final List<String> scopes = new ArrayList<>();
        RuntimeException failure;
        String failForDatabase;

        @Override
        public List<Map<String, Object>> runRows(String businessLineCode, String environmentCode, String sql) {
            sqls.add(sql);
            scopes.add(businessLineCode + "/" + environmentCode);
            if (failure != null) throw failure;
            if (failForDatabase != null && sql.contains("`" + failForDatabase + "`.")) throw new IllegalStateException("目标库不可达");
            if (sql.contains("AS executionId")) return List.copyOf(recovery);
            if (sql.contains("AS stillStuck")) return List.copyOf(callbacks);
            if (sql.contains("AS resumed")) return List.copyOf(pool);
            if (sql.contains("MAX(l.id)")) return List.of(row("maxLogId", maxId));
            if (sql.contains("trigger_status = 1")) return List.copyOf(silent);
            if (sql.contains("l.handle_code = 0")) return List.copyOf(stuck);
            if (sql.contains("l.id >")) return List.copyOf(failures);
            throw new IllegalArgumentException("意外的 SQL：" + sql);
        }
    }
}
