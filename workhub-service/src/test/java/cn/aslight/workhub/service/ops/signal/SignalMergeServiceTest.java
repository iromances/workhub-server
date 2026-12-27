package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.model.ops.signal.SignalConfigEntity;
import cn.aslight.workhub.model.ops.signal.SignalFingerprintEntity;
import cn.aslight.workhub.model.ops.signal.SignalIncidentEntity;
import cn.aslight.workhub.model.ops.signal.SignalModels;
import cn.aslight.workhub.service.ops.signal.SignalFingerprint.Input;
import cn.aslight.workhub.service.ops.signal.SignalFingerprint.MergeRule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;

/**
 * 平台持续监控（REQ-8537152e）：水位、指纹写回、字典、事件归并与分流。当前时间 2026-12-19T02:00Z。
 */
class SignalMergeServiceTest extends PatrolSignalTestBase {
    private static final String STACK = "java.lang.IllegalStateException: 订单 123 扣款失败\n\tat com.demo.pay.PayService.deduct(PayService.java:88)";
    private static final String SERVICE = "demo-pay";

    @BeforeEach
    void baseline() {
        // 第一次运行以当前最大 ID 为水位，历史行不回填
        signal(LINE, SERVICE, "log", "历史行", null, null);
        SignalMergeService.Scan first = merge.ingest();
        assertEquals(0, first.rows());
        assertEquals(0, count("ops_signal_incident"));
        assertEquals(jdbc.queryForObject("SELECT MAX(id) FROM ops_system_alert_event", Long.class), cursorMapper.find(SignalSupport.CURSOR_ROWS));
    }

    private String fingerprint(String title, String message, String stack) {
        List<MergeRule> rules = ruleMapper.listEnabled().stream().map(rule -> SignalMergeService.toMergeRule(rule, json)).toList();
        return new SignalFingerprint(List.of()).of(new Input(SERVICE, ENV, null, stack, message, title), rules);
    }

    @Test
    void firstSeenUsesEarliestReceivedSignalNotScanTimeOrPreviousOccurrence() {
        enableLine(LINE, ENV, "agent-1", false);
        var local = LocalDateTime.ofInstant(clock.instant(), java.time.ZoneId.systemDefault());
        for (int minutes : List.of(3, 18, 10)) {
            signal(LINE, ENV, SERVICE, "log", "同一错误", STACK, null, "ELK", local.minusMinutes(minutes));
        }
        merge.ingest();
        var fp = fingerprint("log", "同一错误", STACK);
        var first = incidentMapper.findOpen(LINE, ENV, fp);
        assertEquals(nowUtc().minusMinutes(18), first.getFirstSeenAt());
        incidentMapper.stop(first.getId(), nowUtc(), "tester", "已解决", nowUtc(), "MANUAL");
        clock.advance(120);
        signal(LINE, SERVICE, "log", "同一错误", STACK, null);
        merge.ingest();
        var recurrence = incidentMapper.findOpen(LINE, ENV, fp);
        assertEquals(first.getId(), recurrence.getPreviousIncidentId());
        assertEquals(nowUtc(), recurrence.getFirstSeenAt());
    }

    @Test
    void newFingerprintCreatesOneIncidentMarksItPendingAndWritesTheFingerprintBack() {
        enableLine(LINE, ENV, "agent-1", false);
        long id = signal(LINE, SERVICE, "cn.demo.PayService", "订单 123 扣款失败", STACK, null);
        String expected = fingerprint("cn.demo.PayService", "订单 123 扣款失败", STACK);

        SignalMergeService.Scan scan = merge.ingest();

        assertEquals(1, scan.rows());
        assertEquals(1, scan.created());
        var row = rowMapper.findById(id);
        assertEquals(expected, row.getFingerprint());
        assertNotNull(row.getIncidentId());
        SignalIncidentEntity incident = incidentMapper.findById(row.getIncidentId());
        assertEquals(SignalSupport.ACTIVE, incident.getStatus());
        assertEquals(SignalSupport.REASON_NEW, incident.getReason());
        assertTrue(incident.getPendingDispatch());
        assertEquals(1L, incident.getSignalCount());
        assertEquals("java.lang.IllegalStateException", incident.getExceptionClass());
        assertEquals("com.demo.pay.PayService.deduct", incident.getAppFrame());
        assertEquals("订单 <N> 扣款失败", incident.getMessageTemplate());
        SignalFingerprintEntity dict = dictionaryMapper.find(LINE, ENV, SERVICE, expected);
        assertNotNull(dict);
        assertEquals(SignalSupport.CATEGORY_UNKNOWN, dict.getCategory());
        assertEquals(1L, dict.getTotalCount());
        assertEquals(expected, incident.getFingerprint());
        verify(audit).operation(eq("system"), anyString(), eq("SIGNAL_INCIDENT_CREATE"), eq("SIGNAL_INCIDENT"), anyString(), any(), any(), eq("SUCCESS"), any(), any());
    }

    @Test
    void fiveThousandRowsOfOneFingerprintFormOneIncidentAndEnterOneBatch() {
        enableLine(LINE, ENV, "agent-1", false);
        LocalDateTime created = clock.instant().atZone(java.time.ZoneId.systemDefault()).toLocalDateTime();
        List<Object[]> args = new java.util.ArrayList<>();
        for (int index = 0; index < 5000; index++) {
            args.add(new Object[]{LINE, ENV, SERVICE, STACK, created, "bulk-" + index, created});
        }
        jdbc.batchUpdate("""
                INSERT INTO ops_system_alert_event(business_line_code, environment_code, service_name, log_level, event_category, title, message,
                                                   error_type, stack_trace, occurred_at, source_type, source_event_id, created_at)
                VALUES (?, ?, ?, 'ERROR', 'SYSTEM_ERROR', 'cn.demo.PayService', '订单 123 扣款失败', NULL, ?, ?, 'ELK', ?, ?)
                """, args);

        SignalMergeService.Scan scan = merge.ingest();

        assertEquals(5000, scan.rows());
        assertEquals(1, scan.created());
        assertEquals(1, count("ops_signal_incident"), "同指纹的 5000 行只生成 1 个事件");
        SignalIncidentEntity incident = incidentMapper.listPending(LocalDateTime.of(2026, 12, 19, 2, 0), 10).getFirst();
        assertEquals(5000L, incident.getSignalCount());
        assertEquals(5000, incident.getPeakPerMinute(), "同一分钟内入库 5000 行");
        assertEquals(SignalSupport.REASON_SPIKE, incident.getReason(), "一分钟内远超激增阈值");
        assertEquals(5000L, dictionaryMapper.find(LINE, ENV, SERVICE, incident.getFingerprint()).getTotalCount());
        wireTurnStarter();
        clock.advance(61);
        assertEquals(1, dispatch.dispatch().batches());
        assertEquals(1, count("ops_signal_batch"), "只进入 1 个批次");
        assertEquals(1, batchMapper.listItems(batchMapper.list(null, null, null, 1, 0).getFirst().getId()).size());
    }

    @Test
    void loggerParticipatesWhenThereIsNoStack() {
        signal(LINE, SERVICE, "cn.demo.A", "耗时 3205ms", null, null);
        signal(LINE, SERVICE, "cn.demo.A", "耗时 4180ms", null, null);
        signal(LINE, SERVICE, "cn.demo.B", "耗时 4180ms", null, null);

        merge.ingest();

        assertEquals(2, count("ops_signal_incident"), "同一 logger 的不同数字归为一个，不同 logger 分开");
        assertEquals(2, dictionaryMapper.count(LINE, ENV, null, null));
    }

    @Test
    void lineWithoutEnabledConfigStillFingerprintsButIsNotMarkedForDispatch() {
        long id = signal(LINE, SERVICE, "cn.demo.PayService", "订单 123 扣款失败", STACK, null);

        merge.ingest();

        SignalIncidentEntity incident = incidentMapper.findById(rowMapper.findById(id).getIncidentId());
        assertNotNull(incident);
        assertEquals(SignalSupport.REASON_NEW, incident.getReason());
        assertFalse(incident.getPendingDispatch(), "业务线没启用信号分发时不派人");
    }

    @Test
    void noiseFingerprintIsDroppedAfterMarking() {
        enableLine(LINE, ENV, "agent-1", false);
        signal(LINE, SERVICE, "cn.demo.PayService", "订单 123 扣款失败", STACK, null);
        merge.ingest();
        SignalIncidentEntity first = incidentMapper.list(LINE, ENV, null, null, null, null, 10, 0).getFirst();
        queries.dismiss(first.getId(), "业务校验报错，不是故障", "ops");
        assertEquals(SignalSupport.CATEGORY_NOISE, dictionaryMapper.find(LINE, ENV, SERVICE, first.getFingerprint()).getCategory());
        assertEquals(SignalSupport.STOPPED, incidentMapper.findById(first.getId()).getStatus());

        signal(LINE, SERVICE, "cn.demo.PayService", "订单 999 扣款失败", STACK, null);
        signal(LINE, SERVICE, "cn.demo.PayService", "订单 777 扣款失败", STACK, null);
        merge.ingest();

        assertEquals(1, count("ops_signal_incident"), "标噪声后同一指纹的新信号不再生成事件");
        assertEquals(3L, dictionaryMapper.find(LINE, ENV, SERVICE, first.getFingerprint()).getTotalCount(), "字典照常累计");
        verify(audit).operation(eq("ops"), anyString(), eq("DISMISS"), eq("SIGNAL_INCIDENT"), anyString(), any(), any(), eq("SUCCESS"), any(), any());
    }

    @Test
    void knownIssueWithAnOpenTicketOnlyBumpsTheTicket() {
        enableLine(LINE, ENV, "agent-1", false);
        String fp = fingerprint("cn.demo.PayService", "订单 123 扣款失败", STACK);
        ticket(LINE, fp, "DEVELOPING");
        signal(LINE, SERVICE, "cn.demo.PayService", "订单 456 扣款失败", STACK, null);

        merge.ingest();

        SignalIncidentEntity incident = incidentMapper.findOpen(LINE, ENV, fp);
        assertNotNull(incident);
        assertEquals(SignalSupport.REASON_KNOWN, incident.getReason());
        assertFalse(incident.getPendingDispatch(), "已有未关闭工单且未复发：只累加工单的发生次数，不派人");
        assertNotNull(incident.getRelatedTicketId());
        assertEquals(SignalSupport.CATEGORY_KNOWN_ISSUE, dictionaryMapper.find(LINE, ENV, SERVICE, fp).getCategory());
        assertEquals(2L, jdbc.queryForObject("SELECT occurrence_count FROM pm_iteration_ticket WHERE signature = ?", Long.class, fp), "建单时的 1 次加上本次");
    }

    @Test
    void chronicFingerprintSeenEveryDayIsNotDispatched() {
        enableLine(LINE, ENV, "agent-1", false);
        String fp = fingerprint("cn.demo.PayService", "订单 123 扣款失败", STACK);
        signal(LINE, SERVICE, "cn.demo.PayService", "订单 123 扣款失败", STACK, null);
        merge.ingest();
        // 字典里已经有连续 7 天、数量稳定的记录，且这个指纹核实过
        LocalDateTime now = LocalDateTime.of(2026, 12, 19, 2, 0);
        StringBuilder days = new StringBuilder("{");
        for (int offset = 7; offset >= 1; offset--) {
            days.append(days.length() > 1 ? "," : "").append('"').append(now.minusDays(offset).toLocalDate()).append("\":100");
        }
        jdbc.update("UPDATE ops_signal_fingerprint SET first_seen_at = ?, recent_day_counts = ?, verified_count = 1 WHERE fingerprint = ?",
                now.minusDays(8), days + "}", fp);
        signal(LINE, SERVICE, "cn.demo.PayService", "订单 123 扣款失败", STACK, null);

        merge.ingest();

        SignalIncidentEntity incident = incidentMapper.findOpen(LINE, ENV, fp);
        assertEquals(SignalSupport.REASON_STEADY, incident.getReason(), "连续 7 天每天出现且数量不变：不派人");
        assertFalse(incident.getPendingDispatch());
    }

    @Test
    void verifiedFingerprintIsNoLongerNewEvenInsideTheWindow() {
        enableLine(LINE, ENV, "agent-1", false);
        String fp = fingerprint("cn.demo.PayService", "订单 123 扣款失败", STACK);
        signal(LINE, SERVICE, "cn.demo.PayService", "订单 123 扣款失败", STACK, null);
        merge.ingest();
        jdbc.update("UPDATE ops_signal_fingerprint SET verified_count = 1 WHERE fingerprint = ?", fp);
        jdbc.update("UPDATE ops_signal_incident SET status = 'STOPPED', active_key = id");
        signal(LINE, SERVICE, "cn.demo.PayService", "订单 123 扣款失败", STACK, null);

        merge.ingest();

        SignalIncidentEntity incident = incidentMapper.findOpen(LINE, ENV, fp);
        assertEquals(SignalSupport.REASON_RECURRENT, incident.getReason(), "停止之后再次出现应派人核实复现");
        assertTrue(incident.getPendingDispatch());
        assertNotNull(incident.getPreviousIncidentId(), "新事件关联前序事件");
    }

    @Test
    void recurrenceAfterQuietDaysIsDispatchedAgain() {
        enableLine(LINE, ENV, "agent-1", false);
        String fp = fingerprint("cn.demo.PayService", "订单 123 扣款失败", STACK);
        signal(LINE, SERVICE, "cn.demo.PayService", "订单 123 扣款失败", STACK, null);
        merge.ingest();
        LocalDateTime now = LocalDateTime.of(2026, 12, 19, 2, 0);
        jdbc.update("UPDATE ops_signal_fingerprint SET first_seen_at = ?, last_seen_at = ?, verified_count = 1 WHERE fingerprint = ?",
                now.minusDays(30), now.minusDays(8), fp);
        jdbc.update("UPDATE ops_signal_incident SET status = 'STOPPED', active_key = id");
        signal(LINE, SERVICE, "cn.demo.PayService", "订单 123 扣款失败", STACK, null);

        merge.ingest();

        SignalIncidentEntity incident = incidentMapper.findOpen(LINE, ENV, fp);
        assertEquals(SignalSupport.REASON_RECURRENT, incident.getReason(), "已知指纹安静超过 7 天后再次出现算复发");
        assertTrue(incident.getPendingDispatch());
    }

    /** 启用了但没有能接收批次的巡检员工（比如全部业务线共用一份配置，这条线还没有自己的巡检员工）：照常记事件，不进入待派。 */
    @Test
    void anEnabledLineWithoutAnAvailableEmployeeRecordsIncidentsWithoutQueuingThem() {
        enableLine(LINE, ENV, "agent-gone", false); // 配置指定的员工不存在，组织关系里也没有负责这条线的下属
        distinctSignal(0, "订单 1 扣款失败");
        distinctSignal(1, "订单 2 扣款失败");

        merge.ingest();

        List<SignalIncidentEntity> incidents = incidentMapper.list(LINE, ENV, null, null, null, null, 10, 0);
        assertEquals(2, incidents.size());
        for (SignalIncidentEntity incident : incidents) {
            assertEquals(SignalSupport.ACTIVE, incident.getStatus());
            assertEquals(SignalSupport.REASON_NEW, incident.getReason(), "判定不受影响");
            assertFalse(incident.getPendingDispatch(), "没有可用的巡检员工：不进入待派");
            assertNull(incident.getPendingSince());
        }
    }

    @Test
    void stopMinutesOfAConfigForAllLinesApplyToEveryLineItCovers() {
        // 没有专属恢复依据的第三方日志仍遵守静默配置。
        jdbc.update("UPDATE ops_signal_source SET enabled = 1 WHERE source_code = 'SENTRY'");
        SignalConfigEntity own = configRow(LINE, ENV);
        own.setEnabled(false);
        configMapper.insert(own);
        SignalConfigEntity shared = configRow("*", "");
        shared.setEnabled(false);
        shared.setStopMinutes(10);
        configMapper.insert(shared);
        long id = signal(LINE, ENV, SERVICE, "cn.demo.PayService", "订单 123 扣款失败", STACK, null, "SENTRY", LocalDateTime.ofInstant(clock.instant(), java.time.ZoneId.systemDefault()));
        long other = signal(OTHER_LINE, ENV, SERVICE, "cn.demo.PayService", "订单 123 扣款失败", STACK, null, "SENTRY", LocalDateTime.ofInstant(clock.instant(), java.time.ZoneId.systemDefault()));
        merge.ingest();
        long firstId = rowMapper.findById(id).getIncidentId();
        long otherId = rowMapper.findById(other).getIncidentId();

        clock.advance(9 * 60);
        merge.ingest();
        assertEquals(SignalSupport.ACTIVE, incidentMapper.findById(firstId).getStatus());
        clock.advance(2 * 60);
        merge.ingest();
        assertEquals(SignalSupport.STOPPED, incidentMapper.findById(firstId).getStatus(),
                "业务线自己的行没填停止时间，沿用全部业务线那行的 10 分钟，不等全局默认的 30 分钟");
        assertEquals(SignalSupport.STOPPED, incidentMapper.findById(otherId).getStatus(), "别的业务线也被同一行配置覆盖到");
    }

    @Test
    void anIncidentWithSignalsInMoreThanFiftyFiveDifferentMinutesKeepsAccumulating() {
        // 开发库上出过的故障：window_counts 原为 VARCHAR(1000)，一个事件持续出现超过约 55 个不同的分钟后累加写入超长，整轮归并回滚
        enableLine(LINE, ENV, "agent-1", false);
        LocalDateTime start = LocalDateTime.of(2026, 12, 19, 9, 0);
        String fp = fingerprint("cn.demo.PayService", "订单 123 扣款失败", STACK);
        for (int minute = 0; minute <= 120; minute++) {
            signal(LINE, ENV, SERVICE, "cn.demo.PayService", "订单 123 扣款失败", STACK, null, "ELK", start.plusMinutes(minute));
        }

        SignalMergeService.Scan scan = merge.ingest();

        assertEquals(121, scan.rows());
        assertEquals(1, scan.created());
        assertEquals(1, count("ops_signal_incident"), "同一个指纹的两小时仍然是一个事件");
        SignalIncidentEntity incident = incidentMapper.findOpen(LINE, ENV, fp);
        assertEquals(121L, incident.getSignalCount());
        assertEquals(121, SignalSupport.parseCounts(incident.getWindowCounts()).size(), "每一分钟一个桶");
        assertTrue(incident.getWindowCounts().length() > 1000, "早就超过 1000 个字符：列必须是 TEXT");
    }

    @Test
    void overlongExceptionClassAndFrameParsedFromTheStackAreCutToTheColumnWidths() {
        // 与 window_counts 超长是同一类故障：从堆栈里解析出来的超长类名写不进列，整轮归并回滚，所有业务线的信号一起停住
        String exception = "com.demo." + "x".repeat(300) + "Exception";
        String frameOwner = "com.demo." + "y".repeat(600) + "Service";
        String stack = exception + ": 订单 123 扣款失败\n\tat " + frameOwner + ".deduct(PayService.java:88)";
        signal(LINE, SERVICE, "cn.demo.PayService", "订单 123 扣款失败", stack, null);

        SignalMergeService.Scan scan = merge.ingest();

        assertEquals(1, scan.rows());
        SignalFingerprintEntity template = dictionaryMapper.findById(jdbc.queryForObject("SELECT id FROM ops_signal_fingerprint", Long.class));
        assertEquals(exception.substring(0, 255), template.getExceptionClass(), "异常类 VARCHAR(255)");
        assertEquals((frameOwner + ".deduct").substring(0, 500), template.getAppFrame(), "应用帧 VARCHAR(500)");
    }

    @Test
    void elkRequiresExplicitResolutionAndImmediateRecurrenceLinksThePreviousRound() {
        long row = signal(LINE, SERVICE, "log", "同一错误", STACK, null);
        merge.ingest();
        long firstId = rowMapper.findById(row).getIncidentId();
        assertEquals("DISCOVERED", queries.incident(firstId).incident().phase());
        clock.advance(8 * 24 * 3600);
        merge.ingest();
        assertEquals(SignalSupport.ACTIVE, incidentMapper.findById(firstId).getStatus());
        var stopped = queries.resolve(firstId, "修复上线并验证", "dev");
        assertEquals("STOPPED", stopped.phase());
        assertEquals("dev", stopped.stoppedBy());
        assertEquals("MANUAL", stopped.disposition());
        assertEquals(nowUtc(), stopped.stoppedAt());
        assertEquals("修复上线并验证", queries.resolve(firstId, "重试", "other").stopReason());
        clock.advance(1);
        long second = signal(LINE, SERVICE, "log", "同一错误", STACK, null);
        merge.ingest();
        var next = incidentMapper.findById(rowMapper.findById(second).getIncidentId());
        assertEquals("RECURRENT", next.getPhase());
        assertEquals(1, queries.incidents(LINE, ENV, "RECURRENT", null, null, null, 1, 20).total());
        assertEquals(firstId, next.getPreviousIncidentId());
        assertEquals(firstId, incidentMapper.findById(firstId).getActiveKey());
        assertEquals(1, next.getRecurrenceCount());
        clock.advance(25 * 3600);
        signal(LINE, SERVICE, "log", "同一错误", STACK, null);
        merge.ingest();
        assertEquals("ACTIVE", queries.incident(next.getId()).incident().phase());
        assertEquals(0, queries.incidents(LINE, ENV, "RECURRENT", null, null, null, 1, 20).total());
        assertEquals(1, queries.incidents(LINE, ENV, "LIVE", null, null, null, 1, 20).total());
        queries.resolve(next.getId(), "已修复", "dev");
        clock.advance(3);
        long third = signal(LINE, SERVICE, "log", "同一错误", STACK, null);
        merge.ingest();
        assertEquals(2, incidentMapper.findById(rowMapper.findById(third).getIncidentId()).getRecurrenceCount());
    }

    @Test
    void backfilledObservationsDoNotReopenOrPolluteTheNextRound() {
        var local = LocalDateTime.ofInstant(clock.instant(), java.time.ZoneId.systemDefault());
        long first = signal(LINE, SERVICE, "log", "同一错误", STACK, null);
        merge.ingest();
        long id = rowMapper.findById(first).getIncidentId();
        queries.resolve(id, "确认已解决", "ops");
        clock.advance(60);
        long late = signal(LINE, ENV, SERVICE, "log", "同一错误", STACK, null, "ELK", local.minusMinutes(1));
        long second = signal(LINE, SERVICE, "log", "同一错误", STACK, null);
        merge.ingest();
        assertEquals(id, rowMapper.findById(late).getIncidentId());
        long next = rowMapper.findById(second).getIncidentId();
        assertTrue(next != id);
        signal(LINE, ENV, SERVICE, "log", "同一错误", STACK, null, "ELK", local);
        merge.ingest();
        assertEquals(1, incidentMapper.findById(next).getSignalCount());
        assertEquals(1, queries.incident(next).signals().size());
        assertEquals(0, queries.incident(id).history().size());
    }

    @Test
    void aSkippedMergeRoundStillRecognizesFiveLowMinutesAfterAnIdleSpike() {
        for (int i = 0; i < 51; i++) signal(LINE, SERVICE, "log", "连续五分钟未再新增", STACK, null);
        merge.ingest();
        var event = incidentMapper.list(LINE, ENV, "SPIKE", null, null, null, 1, 0).getFirst();
        clock.advance(15 * 60);
        merge.ingest();
        assertEquals("FALLING", incidentMapper.findById(event.getId()).getPhase());
        assertEquals("ACTIVE", incidentMapper.findById(event.getId()).getStatus());
    }

    @Test
    void spikeCountsMergedMinuteBucketsAndFallsOnlyAfterFiveContinuousLowMinutes() {
        for (int i = 0; i < 50; i++) signal(LINE, SERVICE, "log", "同一错误", STACK, null);
        merge.ingest();
        var id = incidentMapper.list(LINE, ENV, "LIVE", null, null, null, 1, 0).getFirst().getId();
        assertEquals("ACTIVE", queries.incident(id).incident().phase());
        signal(LINE, SERVICE, "log", "同一错误", STACK, null);
        merge.ingest();
        assertEquals(51, incidentMapper.findById(id).getPeakPerMinute());
        assertEquals(0, queries.incidents(LINE, ENV, "LIVE", null, null, null, 1, 20).total());
        assertEquals(1, queries.incidents(LINE, ENV, "ACTIVE", null, null, null, 1, 20).total());
        assertEquals("SPIKE", queries.incident(id).incident().phase());
        clock.advance(10 * 60);
        merge.ingest();
        clock.advance(299);
        merge.ingest();
        assertEquals("SPIKE", queries.incident(id).incident().phase());
        for (int i = 0; i < 26; i++) signal(LINE, SERVICE, "log", "同一错误", STACK, null);
        merge.ingest();
        assertNull(incidentMapper.findById(id).getBelowSince());
        clock.advance(10 * 60);
        merge.ingest();
        clock.advance(300);
        merge.ingest();
        var falling = queries.incident(id).incident();
        assertEquals("FALLING", falling.phase());
        assertEquals(0, queries.incidents(LINE, ENV, "LIVE", null, null, null, 1, 20).total());
        assertEquals("ACTIVE", falling.status());
        assertEquals(nowUtc(), falling.fellAt());
        assertEquals(1, queries.incidents(LINE, ENV, "FALLING", null, null, null, 1, 20).total());
        clock.advance(3600);
        signal(LINE, SERVICE, "log", "同一错误", STACK, null);
        merge.ingest();
        assertEquals("FALLING", queries.incident(id).incident().phase());
        for (int i = 0; i < 50; i++) signal(LINE, SERVICE, "log", "同一错误", STACK, null);
        merge.ingest();
        assertEquals(2, queries.incident(id).incident().spikeCount());
        assertEquals("SPIKE", queries.incident(id).incident().phase());
    }

    @Test
    void cameBackOnlyAppliesToLogIncidentsWhosePreviousEpisodeJustEnded() {
        LocalDateTime start = LocalDateTime.of(2026, 12, 20, 9, 0);
        SignalIncidentEntity incident = new SignalIncidentEntity();
        incident.setSignalType(SignalSupport.LOG);
        incident.setFirstSeenAt(start);
        SignalIncidentEntity previous = new SignalIncidentEntity();
        previous.setLastSeenAt(start.minusHours(23).minusMinutes(59));
        assertTrue(SignalSupport.cameBack(incident, previous, 1440), "上一段在 24 小时内结束");
        previous.setLastSeenAt(start.minusHours(25));
        assertFalse(SignalSupport.cameBack(incident, previous, 1440), "上一段结束已超过 24 小时");
        assertFalse(SignalSupport.cameBack(incident, null, 1440), "第一段没有上一段");
        assertFalse(SignalSupport.cameBack(incident, previous, 0), "0 表示关闭");
        previous.setLastSeenAt(start.minusHours(1));
        incident.setSignalType(SignalSupport.STATE);
        assertFalse(SignalSupport.cameBack(incident, previous, 1440), "状态类按翻转恢复收尾，不走这条规则");
        incident.setSignalType(SignalSupport.LOG);
        incident.setFirstSeenAt(null);
        assertFalse(SignalSupport.cameBack(incident, previous, 1440), "缺时间不判");
    }

    @Test
    void seededSlowSqlRuleStripsTrailingParameters() {
        assertTrue(ruleMapper.listEnabled().stream().anyMatch(rule -> "com.alibaba.druid.filter.stat.StatFilter".equals(rule.getMatchValue())));
        sources.update("ELK_SLOW_SQL", new SignalModels.SignalSourceRequest("慢 SQL", "LOG", "SCHEDULED", 60, true, null), "ops");
        slowSql(LINE, SERVICE, "slow sql 1200 millis. select * from t where a = ?[\"CTCLYQJN\",1,2]");
        slowSql(LINE, SERVICE, "slow sql 3400 millis. select * from t where a = ?[\"CTCLYAWWPQM\",9]");

        merge.ingest();

        assertEquals(1, count("ops_signal_incident"), "慢 SQL 末尾的参数表不参与指纹");
        assertEquals("slow sql <N> millis. select * from t where a = ?", incidentMapper.list(LINE, ENV, null, null, null, null, 1, 0).getFirst().getMessageTemplate());
    }

    @Test
    void slowSqlStaysOutOfPatrolWhileItsSourceIsOff() {
        enableLine(LINE, ENV, "agent-1", true);
        long slow = slowSql(LINE, SERVICE, "slow sql 1200 millis. select * from t where a = ?");
        long error = signal(LINE, SERVICE, "cn.demo.PayService", "订单 123 扣款失败", STACK, null);

        SignalMergeService.Scan scan = merge.ingest();

        assertEquals(2, scan.rows(), "慢 SQL 的行照常读过来，水位越过它");
        assertEquals(1, scan.created());
        assertNull(rowMapper.findById(slow).getFingerprint(), "慢 SQL 不算指纹");
        assertNull(rowMapper.findById(slow).getIncidentId(), "慢 SQL 不建事件");
        assertNotNull(rowMapper.findById(error).getIncidentId(), "错误日志仍按 ELK 的开关归并");
        assertEquals(1, count("ops_signal_incident"));
        assertEquals(1, count("ops_signal_fingerprint"), "字典里只有错误日志那一条");
        assertEquals(error, cursorMapper.find(SignalSupport.CURSOR_ROWS), "水位越过慢 SQL 的行，停在本轮最后一行，以后不再读它");
    }

    @Test
    void slowSqlIsMergedOnceItsSourceIsSwitchedOn() {
        enableLine(LINE, ENV, "agent-1", false);
        long skipped = slowSql(LINE, SERVICE, "slow sql 1200 millis. select * from t where a = ?");
        merge.ingest();
        sources.update("ELK_SLOW_SQL", new SignalModels.SignalSourceRequest("慢 SQL", "LOG", "SCHEDULED", 60, true, null), "ops");
        long merged = slowSql(LINE, SERVICE, "slow sql 900 millis. select * from t where a = ?");

        SignalMergeService.Scan scan = merge.ingest();

        assertEquals(1, scan.rows());
        assertEquals(1, scan.created());
        assertNull(rowMapper.findById(skipped).getIncidentId(), "停用期间越过的慢 SQL 不补算");
        SignalIncidentEntity incident = incidentMapper.findById(rowMapper.findById(merged).getIncidentId());
        assertEquals("ELK", incident.getSourceCode(), "事件记的仍是行上的物理来源");
        assertEquals("slow sql <N> millis. select * from t where a = ?", incident.getMessageTemplate());
    }

    @Test
    void slowSqlFollowsItsOwnSourceNotTheErrorLogSource() {
        enableLine(LINE, ENV, "agent-1", false);
        jdbc.update("UPDATE ops_signal_source SET enabled = 0 WHERE source_code = 'ELK'");
        sources.update("ELK_SLOW_SQL", new SignalModels.SignalSourceRequest("慢 SQL", "LOG", "SCHEDULED", 60, true, null), "ops");
        long slow = slowSql(LINE, SERVICE, "slow sql 1200 millis. select * from t where a = ?");
        long error = signal(LINE, SERVICE, "cn.demo.PayService", "订单 123 扣款失败", STACK, null);

        merge.ingest();

        assertNotNull(rowMapper.findById(slow).getIncidentId(), "错误日志的来源停了，不影响慢 SQL");
        assertNull(rowMapper.findById(error).getIncidentId(), "错误日志仍按 ELK 的开关跳过");
    }

    @Test
    void serviceWithManyNewFingerprintsDegradesAndNotifiesThePlatformOwner() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 19, 2, 0);
        for (int index = 0; index < 201; index++) {
            jdbc.update("""
                    INSERT INTO ops_signal_fingerprint(business_line_code, environment_code, service_name, fingerprint, signal_type, category, degraded,
                                                       first_seen_at, last_seen_at, total_count, seen_days, created_at, updated_at)
                    VALUES (?, ?, ?, ?, 'LOG', 'UNKNOWN', 0, ?, ?, 1, 1, ?, ?)
                    """, LINE, ENV, SERVICE, "seed-" + index, now.minusMinutes(5), now.minusMinutes(5), now, now);
        }
        long first = signal(LINE, SERVICE, "cn.demo.BrandNew", "一个全新的错误 42", STACK, null);
        signal(LINE, SERVICE, "cn.demo.BrandNew", "完全不同的另一句话 998", STACK, null);

        merge.ingest();

        var row = rowMapper.findById(first);
        SignalFingerprintEntity dict = dictionaryMapper.find(LINE, ENV, SERVICE, row.getFingerprint());
        assertTrue(dict.getDegraded(), "基数超限的服务，新指纹降级为只按异常与应用帧归并");
        assertNull(dict.getMessageTemplate());
        assertEquals(64, row.getFingerprint().length());
        assertEquals(1, count("ops_signal_incident"), "降级后两条不同的消息并成一个事件");
        assertEquals(2L, incidentMapper.findById(row.getIncidentId()).getSignalCount());
        verify(notifications).createSystemNotification(eq("platform-owner"), anyString(), contains("指纹基数超限"), anyString(), any(), any(), contains("SIGNAL_CARDINALITY:" + SERVICE));
    }

    @Test
    void failureLeavesTheCursorUntouchedAndTheNextScanProcessesEverything() {
        signal(LINE, SERVICE, "cn.demo.PayService", "订单 123 扣款失败", STACK, null);
        Long before = cursorMapper.find(SignalSupport.CURSOR_ROWS);
        jdbc.execute("ALTER TABLE ops_signal_incident ADD CONSTRAINT reject_all CHECK (signal_count < 1)");

        org.junit.jupiter.api.Assertions.assertThrows(RuntimeException.class, merge::ingest);

        assertEquals(before, cursorMapper.find(SignalSupport.CURSOR_ROWS), "归并失败时水位不前进");
        assertEquals(0, count("ops_signal_incident"));
        assertEquals(0, count("ops_signal_fingerprint"), "字典与事件一起回滚");
        jdbc.execute("ALTER TABLE ops_signal_incident DROP CONSTRAINT reject_all");

        assertEquals(1, merge.ingest().rows());
        assertEquals(1, count("ops_signal_incident"));
        assertEquals(0, merge.ingest().rows(), "重跑没有新行时不改变结果");
        assertEquals(1, count("ops_signal_incident"));
        assertEquals(1, count("ops_signal_fingerprint"));
    }

    @Test
    void sourceThatIsDisabledIsSkipped() {
        enableLine(LINE, ENV, "agent-1", false);
        jdbc.update("UPDATE ops_signal_source SET enabled = 0 WHERE source_code = 'ELK'");
        long id = signal(LINE, SERVICE, "cn.demo.PayService", "订单 123 扣款失败", STACK, null);

        assertEquals(1, merge.ingest().rows());

        assertNull(rowMapper.findById(id).getFingerprint(), "来源停用后不算指纹，只让水位越过它");
        assertEquals(0, count("ops_signal_incident"));
    }
}
