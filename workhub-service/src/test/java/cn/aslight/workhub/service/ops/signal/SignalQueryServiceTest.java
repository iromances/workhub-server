package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.model.ops.signal.SignalBatchEntity;
import cn.aslight.workhub.model.ops.signal.SignalFingerprintEntity;
import cn.aslight.workhub.model.ops.signal.SignalIncidentEntity;
import cn.aslight.workhub.model.ops.signal.SignalMergeRuleEntity;
import cn.aslight.workhub.model.ops.signal.SignalModels;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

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
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.verify;

/**
 * 事件与指纹字典的查询、标噪声与人工反馈（REQ-8537152e，T-09）。该线已启用。
 */
class SignalQueryServiceTest extends PatrolSignalTestBase {

    @BeforeEach
    void lineIsReady() {
        enableLine(LINE, ENV, "agent-1", false);
        wireTurnStarter();
        merge.ingest(); // 第一次运行只建立水位
    }

    private SignalIncidentEntity incidentOf(long signalId) {
        return incidentMapper.findById(rowMapper.findById(signalId).getIncidentId());
    }

    private SignalModels.Page<SignalModels.SignalIncidentResponse> page(String line, String status, String reason, String service, String keyword, int pageNumber, int size) {
        return queries.incidents(line, null, status, reason, service, keyword, pageNumber, size);
    }

    @Test
    void migrateNoiseToFinalDisposition() throws Exception {
        long signal = distinctSignal(0, "历史噪声");
        merge.ingest();
        long id = incidentOf(signal).getId();
        jdbc.update("UPDATE ops_signal_incident SET status='DISMISSED', dismissed_by='ops', dismissed_at=CURRENT_TIMESTAMP, dismiss_reason='误报' WHERE id=?", id);
        jdbc.execute("ALTER TABLE ops_signal_incident DROP COLUMN disposition");
        for (String sql : migrationStatements("V20261227_210000__signal_incident_disposition.sql")) jdbc.execute(sql);
        var result = incidentMapper.findById(id);
        assertEquals("STOPPED", result.getStatus());
        assertEquals("NOISE", result.getDisposition());
        assertEquals("ops", result.getStoppedBy());
        assertEquals("误报", result.getStopReason());
        assertEquals(result.getDismissedAt(), result.getStoppedAt());
        assertFalse(result.getPendingDispatch());
    }

    @Test
    void activityTrendCountsBeyondDetailLimitAndEndsAtResolution() {
        long first = distinctSignal(0, "重复失败");
        for (int i = 1; i < 55; i++) distinctSignal(0, "重复失败");
        signal(OTHER_LINE, SERVICE, "cn.demo.Logger0", "重复失败", stackOf(0), null);
        merge.ingest();
        long id = incidentOf(first).getId();
        var resolved = queries.resolve(id, "人工核对", "ops");
        var trend = queries.trend(id);
        assertEquals(resolved.stoppedAt(), trend.end());
        assertEquals(55L, trend.expectedCount());
        assertEquals(55L, trend.counts().stream().mapToLong(Long::longValue).sum());
        assertThrows(IllegalArgumentException.class, () -> queries.trend(-1L));
    }

    @Test
    void trendIncludesLogRowsReceivedBeforeRegistrationAndKeepsResolutionBoundary() {
        var received = nowUtc();
        long first = distinctSignal(0, "订单 1 失败");
        merge.ingest();
        long old = incidentOf(first).getId();
        clock.advance(125);
        distinctSignal(0, "订单 2 失败");
        merge.ingest();
        // 早期任务用归并时间登记首见，首批日志在此之前已经入库。
        jdbc.update("UPDATE ops_signal_incident SET first_seen_at = ? WHERE id = ?", nowUtc(), old);
        var closed = queries.resolve(old, "人工确认", "ops");
        clock.advance(120);
        long next = distinctSignal(0, "订单 3 失败");
        merge.ingest();

        var prior = queries.trend(old);
        assertEquals(received, prior.start());
        assertEquals(closed.stoppedAt(), prior.end());
        assertEquals(List.of(1L, 0L, 1L), prior.counts());
        assertEquals(2L, prior.expectedCount());
        var current = queries.trend(incidentOf(next).getId());
        assertEquals(received, current.start());
        assertEquals(nowUtc(), current.end());
        assertEquals(List.of(1L, 0L, 1L, 0L, 1L), current.counts());
        assertEquals(3L, current.expectedCount());
    }

    @Test
    void laterRoundWithAnOlderTimestampCannotExtendTheSelectedRound() {
        var firstTime = nowUtc();
        long first = distinctSignal(0, "订单 1 失败");
        merge.ingest();
        long old = incidentOf(first).getId();
        queries.resolve(old, "处理完成", "ops");
        clock.advance(60);
        long latest = distinctSignal(0, "订单 2 失败");
        merge.ingest();
        long next = incidentOf(latest).getId();
        assertTrue(next > old);
        // 之后归并的轮次首见时间更早时，原轮次不能读到后继轮次的时间和次数。
        jdbc.update("UPDATE ops_signal_incident SET first_seen_at = ? WHERE id = ?", firstTime.minusHours(1), next);
        var older = queries.trend(old);
        assertEquals(firstTime, older.start());
        assertEquals(1L, older.expectedCount());
        assertEquals(List.of(1L), older.counts());
        assertEquals(firstTime.minusHours(1), queries.trend(next).start());
    }

    @Test
    void trendKeepsRecordedBoundsWhenNoMatchingDetailRemains() {
        long first = distinctSignal(0, "单次异常");
        merge.ingest();
        long id = incidentOf(first).getId();
        var recorded = nowUtc();
        jdbc.update("UPDATE ops_system_alert_event SET incident_id = NULL WHERE id = ?", first);
        jdbc.update("UPDATE ops_signal_incident SET status = 'STOPPED', stopped_at = NULL WHERE id = ?", id);
        clock.advance(600);
        var trend = queries.trend(id);
        assertEquals(recorded, trend.start());
        assertEquals(recorded, trend.end());
        assertEquals(List.of(0L), trend.counts());
        assertEquals(1L, trend.expectedCount());
    }

    @Test
    void trendIncludesEarlierRoundsAndZeroIntervalsButStopsAtSelectedRound() {
        long first = distinctSignal(0, "订单 1 失败");
        merge.ingest();
        long old = incidentOf(first).getId();
        queries.resolve(old, "确认修复", "ops");
        clock.advance(125);
        long latest = distinctSignal(0, "订单 2 失败");
        merge.ingest();
        assertEquals(List.of(1L), queries.trend(old).counts());
        assertEquals(List.of(1L, 0L, 1L), queries.trend(incidentOf(latest).getId()).counts());
        clock.advance(86400 * 30);
        var month = queries.trend(incidentOf(latest).getId());
        assertTrue(month.counts().size() <= 240);
        assertEquals(2L, month.counts().getFirst());
    }

    @Test
    void multiplePhasesAreFilteredBeforeCountingAndPaging() {
        long stopped = distinctSignal(0, "已解决");
        long noise = distinctSignal(1, "已标噪声");
        distinctSignal(2, "新增");
        distinctSignal(3, "活跃");
        distinctSignal(3, "活跃");
        signal(OTHER_LINE, "other", "org.demo.Other", "其他业务线", null, null);
        merge.ingest();
        queries.resolve(incidentOf(stopped).getId(), "已解决", "ops");
        queries.dismiss(incidentOf(noise).getId(), "噪声", "ops");
        var defaults = page(LINE, "DISCOVERED,RECURRENT,LIVE,SPIKE,FALLING", null, null, null, 1, 2);
        assertEquals(2, defaults.total());
        assertEquals(2, defaults.items().size());
        assertEquals(2, page(LINE, "STOPPED", null, null, null, 1, 20).total());
        assertEquals(1, page(LINE, "LIVE,DISCOVERED", null, null, "新增", 1, 20).total());
        assertEquals(4, page(LINE, null, null, null, null, 1, 20).total());
        assertThrows(IllegalArgumentException.class, () -> page(LINE, ",", null, null, null, 1, 20));
    }

    @Test
    void incidentsCanBeFilteredAndPaged() {
        distinctSignal(0, "订单 1 扣款失败");
        distinctSignal(1, "订单 2 扣款失败");
        signal(OTHER_LINE, "other-pay", "cn.other.Service", "另一条线的错误", null, null);
        merge.ingest();

        assertEquals(3, page(null, null, null, null, null, 1, 20).total());
        assertEquals(2, page(LINE, null, null, null, null, 1, 20).total());
        assertEquals(2, page(LINE, SignalSupport.ACTIVE, SignalSupport.REASON_NEW, null, null, 1, 20).total());
        assertEquals(0, page(LINE, SignalSupport.STOPPED, null, null, null, 1, 20).total());
        assertEquals(2, page(null, null, null, SERVICE, null, 1, 20).total());
        assertEquals(1, page(null, null, null, null, "订单 2", 1, 20).total(), "关键字匹配代表性日志");
        assertEquals(2, page(null, null, null, null, "IllegalState", 1, 20).total(), "关键字匹配异常类");
        assertEquals(1, page(null, null, null, "other-pay", null, 1, 20).total());
        SignalModels.Page<SignalModels.SignalIncidentResponse> third = page(null, null, null, null, null, 3, 1);
        assertEquals(3, third.total());
        assertEquals(1, third.items().size(), "每页 1 条时第 3 页只有 1 条");
        assertEquals(3, page(null, null, null, null, null, 1, 0).items().size(), "每页条数缺省为 20");
        assertTrue(page(null, null, null, null, null, 2, 20).items().isEmpty());
    }

    @Test
    void theDetailShowsTheRawSignalsTheHistoryAndTheSameFingerprintOnOtherLines() {
        distinctSignal(0, "订单 1 扣款失败");
        signal(OTHER_LINE, SERVICE, "cn.demo.Logger0", "订单 1 扣款失败", stackOf(0), null);
        merge.ingest();
        jdbc.update("UPDATE ops_signal_incident SET status = 'STOPPED', active_key = id");
        distinctSignal(0, "订单 2 扣款失败");
        distinctSignal(0, "订单 3 扣款失败");
        merge.ingest();

        SignalIncidentEntity current = incidentMapper.list(LINE, ENV, SignalSupport.ACTIVE, null, SERVICE, null, 10, 0).getFirst();
        SignalModels.SignalIncidentDetail detail = queries.incident(current.getId());

        assertNotNull(detail.incident().representativeMessage());
        assertEquals(2, detail.signals().size(), "只展示本轮的原始信号行");
        assertEquals("ELK", detail.signals().getFirst().sourceType());
        assertEquals(1, detail.history().size(), "前序事件");
        assertEquals(SignalSupport.STOPPED, detail.history().getFirst().status());
        assertEquals(1, detail.otherLines().size(), "同指纹在其他业务线的出现");
        assertEquals(OTHER_LINE, detail.otherLines().getFirst().businessLineCode());
        assertNull(detail.currentBatch());
        assertThrows(IllegalArgumentException.class, () -> queries.incident(99999L));
    }

    @Test
    void resolvingRequiresElkEvidenceAndDoesNotMuteTheFingerprint() throws Exception {
        long id = distinctSignal(0, "订单 1 扣款失败");
        merge.ingest();
        var elk = incidentOf(id);
        assertThrows(IllegalArgumentException.class, () -> queries.resolve(elk.getId(), "  ", "ops"));
        assertThrows(IllegalArgumentException.class, () -> queries.resolve(elk.getId(), "a".repeat(1001), "ops"));
        assertEquals("STOPPED", queries.resolve(elk.getId(), "修复后验证", "ops").status());
        var stored = incidentMapper.findById(elk.getId());
        assertNull(stored.getNextDispatchAt());
        assertNull(stored.getPendingSince());
        assertFalse(stored.getPendingDispatch());
        assertEquals("UNKNOWN", dictionaryMapper.find(LINE, ENV, SERVICE, elk.getFingerprint()).getCategory());
        clock.advance(60);
        var recurring = distinctSignal(0, "订单 1 扣款失败");
        merge.ingest();
        assertThrows(IllegalArgumentException.class, () -> queries.dismiss(elk.getId(), "过期操作", "ops"));
        assertEquals("RECURRENT", incidentOf(recurring).getPhase());
        applyXxlJobTaskSourceMigration();
        var task = taskSignal("demo", "job#1 核对", "执行异常", null);
        merge.ingest();
        var job = incidentOf(task);
        assertThrows(IllegalArgumentException.class, () -> queries.resolve(job.getId(), "手工停止", "ops"));
        assertEquals("ACTIVE", incidentMapper.findById(job.getId()).getStatus());
    }

    @Test
    void ticketResolutionCannotCloseANewerOrDifferentIncident() {
        long id = distinctSignal(0, "订单 1 扣款失败");
        merge.ingest();
        var first = incidentOf(id);
        var ticket = ticket(LINE, first.getFingerprint(), "PENDING_DEV");
        incidentMapper.updateTicket(first.getId(), ticket.getId(), nowUtc());
        lifecycle.ticketResolved(ticket, "ops", "旧证明", nowUtc().minusSeconds(1), nowUtc());
        assertEquals("ACTIVE", incidentOf(id).getStatus());
        ticket.setEnvironmentCode("TEST");
        lifecycle.ticketResolved(ticket, "ops", "不同环境", nowUtc(), nowUtc());
        assertEquals("ACTIVE", incidentOf(id).getStatus());
        ticket.setEnvironmentCode(ENV);
        lifecycle.ticketResolved(ticket, "ops", "已处理", nowUtc(), nowUtc());
        assertEquals("STOPPED", incidentOf(id).getStatus());
        assertTrue(incidentOf(id).getStopReason().contains(ticket.getTicketNo()));
    }

    @Test
    void dismissingOnlyMarksTheBoundScopeAsNoiseAndAudits() {
        distinctSignal(0, "订单 1 扣款失败");
        signal(OTHER_LINE, SERVICE, "cn.demo.Logger0", "订单 1 扣款失败", stackOf(0), null);
        merge.ingest();
        SignalIncidentEntity mine = incidentMapper.list(LINE, ENV, null, null, SERVICE, null, 10, 0).getFirst();

        SignalModels.SignalIncidentResponse dismissed = queries.dismiss(mine.getId(), "业务校验报错，不是故障", "ops");

        assertEquals(SignalSupport.STOPPED, dismissed.status());
        assertEquals("NOISE", dismissed.disposition());
        assertEquals("ops", dismissed.stoppedBy());
        assertEquals(dismissed.dismissReason(), dismissed.stopReason());
        assertEquals("ops", dismissed.dismissedBy());
        assertEquals("业务校验报错，不是故障", dismissed.dismissReason());
        assertEquals(1, dictionaryMapper.count(null, null, SignalSupport.CATEGORY_NOISE, null), "仅当前线标噪声");
        assertEquals(1, dictionaryMapper.count(OTHER_LINE, ENV, SignalSupport.CATEGORY_UNKNOWN, null));
        assertEquals(0, incidentMapper.listPending(nowUtc().plusYears(1), 10).size(), "待派的事件一并关闭");
        assertEquals(SignalSupport.ACTIVE, incidentMapper.list(OTHER_LINE, ENV, null, null, null, null, 10, 0).getFirst().getStatus());
        verify(audit).operation(eq("ops"), eq("ops:system-alert:manage"), eq("DISMISS"), eq("SIGNAL_INCIDENT"), eq(String.valueOf(mine.getId())),
                anyString(), contains("业务校验报错"), eq("SUCCESS"), isNull(), isNull());

        // 之后同一指纹的新信号不再生成事件
        distinctSignal(0, "订单 9 扣款失败");
        merge.ingest();
        assertEquals(2, count("ops_signal_incident"));
    }

    @Test
    void mergeFeedbackCreatesAnEnabledSpecialCaseThatUnifiesTwoEvents() {
        long first = distinctSignal(0, "订单 1 扣款失败");
        // 同一个异常类与应用帧，但异常消息不同：模板不同，是两个指纹
        String timeout = "java.lang.IllegalStateException: 支付超时了\n\tat com.demo.pay.PayService.deduct0(PayService.java:88)";
        long other = signal(LINE, SERVICE, "cn.demo.Logger0", "支付超时了", timeout, null);
        merge.ingest();
        assertEquals(2, count("ops_signal_incident"), "模板不同是两个指纹");
        SignalIncidentEntity mine = incidentOf(first);
        SignalIncidentEntity target = incidentOf(other);

        SignalMergeRuleEntity rule = queries.feedback(mine.getId(), new SignalModels.SignalFeedback("MERGE", target.getId(), "同一个问题"), "ops");

        assertEquals("FEEDBACK", rule.getOrigin());
        assertTrue(rule.getEnabled());
        assertEquals("EXCEPTION", rule.getMatchType(), "有堆栈的事件按异常类匹配");
        assertEquals("java.lang.IllegalStateException", rule.getMatchValue());
        assertNull(rule.getFixedTemplate(), "不给整个异常类指定固定模板，否则同一异常类的其他消息也会被并掉");
        String[][] replacements = json.readValue(rule.getExtraReplacements(), String[][].class);
        java.util.regex.Pattern source = java.util.regex.Pattern.compile(replacements[0][0]);
        assertTrue(source.matcher("订单 456 扣款失败").matches(), "生成的规则只认这个事件的消息形态");
        assertFalse(source.matcher("支付超时了").matches());
        assertEquals("支付超时了", replacements[0][1], "改写成对照事件的模板");
        assertTrue(rule.getRemark().contains("这两个是同一个问题"));
        verify(audit).operation(eq("ops"), eq("ops:system-alert:manage"), eq("FEEDBACK_MERGE"), eq("SIGNAL_MERGE_RULE"),
                eq(String.valueOf(rule.getId())), anyString(), contains("\"action\":\"MERGE\""), eq("SUCCESS"), isNull(), isNull());

        // 之后的归并按特例把两者并成一个事件
        jdbc.update("UPDATE ops_signal_incident SET status = 'STOPPED', active_key = id");
        distinctSignal(0, "订单 7 扣款失败");
        signal(LINE, SERVICE, "cn.demo.Logger0", "支付超时了", timeout, null);
        merge.ingest();
        assertEquals(3, count("ops_signal_incident"), "两种消息只剩一个新事件");
        SignalIncidentEntity merged = incidentMapper.list(LINE, ENV, SignalSupport.ACTIVE, null, SERVICE, null, 10, 0).getFirst();
        assertEquals(2L, merged.getSignalCount());
        assertEquals("支付超时了", merged.getMessageTemplate());
    }

    @Test
    void mergingTwoMessagesOfOneLoggerRewritesOnlyTheChosenMessage() {
        long first = signal(LINE, SERVICE, "cn.demo.A", "读取 Redis 超时", null, null);
        long second = signal(LINE, SERVICE, "cn.demo.A", "连接被重置", null, null);
        signal(LINE, SERVICE, "cn.demo.A", "完全无关的另一件事", null, null);
        merge.ingest();
        assertEquals(3, count("ops_signal_incident"));

        SignalMergeRuleEntity rule = queries.feedback(incidentOf(first).getId(),
                new SignalModels.SignalFeedback("MERGE", incidentOf(second).getId(), null), "ops");

        assertEquals("LOGGER", rule.getMatchType(), "没有堆栈的事件按 logger 匹配");
        assertEquals("cn.demo.A", rule.getMatchValue());

        jdbc.update("UPDATE ops_signal_incident SET status = 'STOPPED', active_key = id");
        signal(LINE, SERVICE, "cn.demo.A", "读取 Redis 超时", null, null);
        signal(LINE, SERVICE, "cn.demo.A", "连接被重置", null, null);
        signal(LINE, SERVICE, "cn.demo.A", "完全无关的另一件事", null, null);
        merge.ingest();

        assertEquals(5, count("ops_signal_incident"), "前 3 个已停止的事件，加上重来的 2 个：两种消息并成一个事件，第三种消息不受影响");
        assertEquals(2L, incidentMapper.findOpen(LINE, ENV, incidentOf(second).getFingerprint()).getSignalCount());
        assertEquals(1L, incidentMapper.list(LINE, ENV, SignalSupport.ACTIVE, null, SERVICE, "完全无关", 10, 0).getFirst().getSignalCount());
    }

    @Test
    void theTemplateRegexCoversEveryPlaceholder() {
        String regex = SignalQueryService.templateRegex("用户 <N> 在 <TIME> 访问 <URL> 失败，单号 <NO>，请求 <ID>，文件 <PATH>，参数 <STR> 结束");
        java.util.regex.Pattern pattern = java.util.regex.Pattern.compile(regex);
        assertTrue(pattern.matcher("用户 12 在 2026-12-19 10:00:00 访问 https://a.b/c?d=1 失败，单号 A1B2C3D4E5F6G7H8，请求 550e8400-e29b-41d4-a716-446655440000，"
                + "文件 com/amp/order/Order.xml，参数 \"abcdefghijklmnopqrstuvwxyz\" 结束").matches());
        assertFalse(pattern.matcher("用户 12 在 2026-12-19 10:00:00 访问成功").matches());
        assertTrue(java.util.regex.Pattern.matches(SignalQueryService.templateRegex("没有任何变量"), "没有任何变量"));
    }

    @Test
    void splitFeedbackLeavesADisabledRuleForSomeoneToAdjust() {
        long first = distinctSignal(0, "订单 1 扣款失败");
        long second = distinctSignal(1, "订单 2 扣款失败");
        merge.ingest();

        SignalMergeRuleEntity rule = queries.feedback(incidentOf(first).getId(),
                new SignalModels.SignalFeedback("SPLIT", incidentOf(second).getId(), "混了两个问题"), "ops");

        assertFalse(rule.getEnabled(), "平台不替人决定保留哪个变量：先生成停用的特例");
        assertEquals("[]", rule.getExtraReplacements());
        assertEquals("FEEDBACK", rule.getOrigin());
        verify(audit).operation(eq("ops"), eq("ops:system-alert:manage"), eq("FEEDBACK_SPLIT"), eq("SIGNAL_MERGE_RULE"),
                eq(String.valueOf(rule.getId())), anyString(), contains("\"action\":\"SPLIT\""), eq("SUCCESS"), isNull(), isNull());
    }

    @Test
    void feedbackThatCannotBeAutomatedIsRejectedWithoutWriting() {
        long first = distinctSignal(0, "订单 1 扣款失败");
        long second = distinctSignal(1, "订单 2 扣款失败");
        merge.ingest();
        long mine = incidentOf(first).getId();
        long target = incidentOf(second).getId();

        assertTrue(assertThrows(IllegalArgumentException.class, () -> queries.feedback(mine,
                new SignalModels.SignalFeedback("MERGE", target, null), "ops")).getMessage().contains("不能直接合并"), "应用帧不同");
        assertThrows(IllegalArgumentException.class, () -> queries.feedback(mine, new SignalModels.SignalFeedback("IGNORE", target, null), "ops"));
        assertThrows(IllegalArgumentException.class, () -> queries.feedback(mine, new SignalModels.SignalFeedback(null, target, null), "ops"));
        assertEquals(1, ruleMapper.list().size(), "只有迁移种子的那一条特例");
    }

    @Test
    void mergeRulesCanBeMaintainedWithValidation() {
        SignalMergeRuleEntity rule = queries.createRule(new SignalModels.SignalMergeRuleRequest("LOGGER", "com.demo.Noisy",
                "[[\"\\\\d+\", \"<N>\"]]", "固定的模板", true, "手工调整"), "ops");

        assertEquals("MANUAL", rule.getOrigin());
        assertEquals("[[\"\\\\d+\", \"<N>\"]]", rule.getExtraReplacements());
        SignalMergeRuleEntity updated = queries.updateRule(rule.getId(),
                new SignalModels.SignalMergeRuleRequest("EXCEPTION", "java.lang.RuntimeException", null, null, false, null), "admin");
        assertEquals("EXCEPTION", updated.getMatchType());
        assertFalse(updated.getEnabled());
        assertEquals(2, queries.rules().size());
        queries.deleteRule(rule.getId(), "admin");
        assertEquals(1, queries.rules().size());

        for (var invalid : List.of(
                new SignalModels.SignalMergeRuleRequest("MESSAGE", "x", null, null, true, null),
                new SignalModels.SignalMergeRuleRequest("LOGGER", " ", null, null, true, null),
                new SignalModels.SignalMergeRuleRequest("LOGGER", "x", "not json", null, true, null),
                new SignalModels.SignalMergeRuleRequest("LOGGER", "x", "[[\"only-one\"]]", null, true, null),
                new SignalModels.SignalMergeRuleRequest("LOGGER", "x", "[[\"[\", \"x\"]]", null, true, null))) {
            assertThrows(IllegalArgumentException.class, () -> queries.createRule(invalid, "ops"));
        }
        assertEquals(1, queries.rules().size());
        assertThrows(IllegalArgumentException.class, () -> queries.updateRule(99999L,
                new SignalModels.SignalMergeRuleRequest("LOGGER", "x", null, null, true, null), "ops"));
        verify(audit).operation(eq("admin"), eq("ops:system-alert:manage"), eq("UPDATE"), eq("SIGNAL_MERGE_RULE"),
                eq(String.valueOf(rule.getId())), contains("\"matchType\":\"LOGGER\""), contains("\"matchType\":\"EXCEPTION\""),
                eq("SUCCESS"), isNull(), isNull());
    }

    @Test
    void categorizingAFingerprintAsNoiseClosesItsOpenIncidents() {
        long first = distinctSignal(0, "订单 1 扣款失败");
        merge.ingest();
        SignalFingerprintEntity dict = dictionaryMapper.list(LINE, ENV, null, null, 10, 0).getFirst();

        SignalFingerprintEntity known = queries.categorize(dict.getId(), new SignalModels.SignalCategoryRequest("known_issue", "已知的导入报错，下个版本修"), "ops");

        assertEquals(SignalSupport.CATEGORY_KNOWN_ISSUE, known.getCategory());
        assertEquals("已知的导入报错，下个版本修", known.getHandlingNote());
        assertEquals(1, queries.dictionary(LINE, ENV, SignalSupport.CATEGORY_KNOWN_ISSUE, null, 1, 20).total());
        SignalIncidentEntity open = incidentOf(first);
        assertEquals(SignalSupport.ACTIVE, open.getStatus(), "已知问题不关闭事件");
        assertFalse(open.getPendingDispatch(), "已知问题不再派人");

        queries.categorize(dict.getId(), new SignalModels.SignalCategoryRequest("NOISE", null), "ops");
        assertEquals(SignalSupport.STOPPED, incidentMapper.findById(open.getId()).getStatus());
        assertThrows(IllegalArgumentException.class, () -> queries.categorize(dict.getId(),
                new SignalModels.SignalCategoryRequest("WHATEVER", null), "ops"));
        verify(audit).operation(eq("ops"), eq("ops:system-alert:manage"), eq("CATEGORIZE"), eq("SIGNAL_FINGERPRINT"),
                eq(String.valueOf(dict.getId())), anyString(), contains("\"category\":\"NOISE\""), eq("SUCCESS"), isNull(), isNull());
    }

    @Test
    void batchesAndTasksAreListedWithTheirMembers() {
        pendingIncidents(2);
        clock.advance(61);
        dispatch.dispatch();
        SignalBatchEntity batch = unfinishedBatch();

        SignalModels.Page<SignalModels.SignalBatchResponse> page = queries.batches(LINE, ENV, null, 1, 20);
        assertEquals(1, page.total());
        assertEquals(1, queries.batches(LINE, ENV, SignalSupport.BATCH_QUEUED, 1, 20).total());
        assertEquals(0, queries.batches(OTHER_LINE, null, null, 1, 20).total());
        SignalModels.SignalBatchResponse detail = queries.batch(batch.getId());
        assertEquals("巡检员工甲", detail.agentName());
        assertEquals(2, detail.items().size());
        assertEquals(1, detail.items().getFirst().position());
        assertEquals(incidentMapper.listByBatch(batch.getId()).getFirst().getFingerprint(), detail.items().getFirst().fingerprint());
        assertEquals(1, queries.tasks("SIGNAL", LINE, ENV, SignalSupport.BATCH_QUEUED, 1, 20).total());
        assertEquals(0, queries.tasks("SCHEDULE", null, null, null, 1, 20).total());
        assertThrows(IllegalArgumentException.class, () -> queries.batch(99999L));
    }
}
