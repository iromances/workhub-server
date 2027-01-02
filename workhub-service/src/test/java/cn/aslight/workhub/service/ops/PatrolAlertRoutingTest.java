package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.service.project.BusinessLineNames;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.ops.NotifyPolicyEntity;
import cn.aslight.workhub.model.ops.OncallRole;
import cn.aslight.workhub.model.system.UserOptionResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 巡检通报路由（REQ-8537152e）：策略与值班表用桩，通报状态表走真实 Mapper。
 * 业务线 BL000012 生产环境：P0 策略为站内信 + 企微、静默 24 小时，主值班是 alice。
 */
class PatrolAlertRoutingTest extends PatrolClosedLoopTestBase {
    private static final String LINE = "BL000012";
    private static final String ENV = "PROD";
    private final NotifyPolicyService policies = mock(NotifyPolicyService.class);
    private final OncallRosterService roster = mock(OncallRosterService.class);
    private final PatrolNoticeSender sender = mock(PatrolNoticeSender.class);
    private final UserMapper users = mock(UserMapper.class);
    private final JsonNode finding = new ObjectMapper().readTree("""
            {"key":"F1","signature":"sig-elk","severity":"P0","title":"ELK 错误日志激增",
             "disposition":"OPEN","verificationStatus":"VERIFIED","analysis":"连接池耗尽","recommendation":"扩容连接池"}
            """);
    private PatrolAlertRouting routing;

    @BeforeEach
    void setUpRouting() {
        when(policies.resolve(eq(LINE), anyString(), eq("P0"))).thenReturn(policy(List.of("INBOX", "WECOM"), 24));
        when(roster.resolve(LINE, ENV, OncallRole.PRIMARY)).thenReturn(List.of("alice"));
        when(users.findActiveUsers()).thenReturn(List.of(
                new UserOptionResponse("alice", "Alice", LINE), new UserOptionResponse("bob", "Bob", LINE),
                new UserOptionResponse("carol", "Carol", LINE)));
        when(sender.send(anyString(), anyString(), anyList(), anyList(), anyString(), anyString(), anyString()))
                .thenReturn(new PatrolNoticeSender.Outcome(1, "SENT"));
        routing = new PatrolAlertRouting(switches(true, true), policies, roster, stateMapper, sender, users,
                ticketMapper, new cn.aslight.workhub.service.ops.grading.PatrolGradingSettings(
                        cn.aslight.workhub.service.ops.grading.PatrolGradingSettings.Mode.OFF, ""), manager, clock);
    }

    @Test
    void coversFollowsTheSwitchAndThePolicy() {
        assertTrue(routing.covers(LINE, ENV, "P0"));
        assertTrue(routing.covers(LINE, "prod", "p0"), "环境与级别大小写不敏感");
        assertFalse(routing.covers(LINE, ENV, "P2"), "没有策略的级别不走路由");
        assertFalse(routing.covers(null, ENV, "P0"));

        var disabled = new PatrolAlertRouting(switches(false, true), policies, roster, stateMapper, sender, users,
                ticketMapper, new cn.aslight.workhub.service.ops.grading.PatrolGradingSettings(
                        cn.aslight.workhub.service.ops.grading.PatrolGradingSettings.Mode.OFF, ""), manager, clock);
        assertFalse(disabled.enabled());
        assertFalse(disabled.covers(LINE, ENV, "P0"), "开关关闭时不发送巡检通报");
    }

    @Test
    void firstAlertGoesToThePrimaryOncallThroughThePolicyChannelsAndRecordsState() {
        var result = routing.alert("run-1", "巡检助手", LINE, ENV, null, finding);

        assertTrue(result.sent());
        assertEquals(1, result.inboxRecipients());
        assertEquals("SENT", result.wecom());
        verify(sender).send(eq("[巡检通报]【P0】ELK 错误日志激增"), eq("""
                数字员工「巡检助手」巡检发现：
                【P0】ELK 错误日志激增
                分析：连接池耗尽
                建议：扩容连接池
                业务线：BL000012  环境：PROD"""),
                eq(List.of("alice")), eq(List.of("INBOX", "WECOM")), eq(LINE), eq(ENV), eq("PATROL_ALERT:BL000012:PROD:sig-elk:run-1"));

        var state = stateMapper.find(LINE, ENV, "sig-elk");
        assertEquals("P0", state.getSeverity());
        assertEquals(1, state.getAlertCount());
        assertEquals(clock.instant().atOffset(java.time.ZoneOffset.UTC).toLocalDateTime(), state.getFirstAlertedAt());
        assertEquals(state.getFirstAlertedAt(), state.getLastAlertedAt());
        assertNull(state.getResolvedAt());
    }

    @Test
    void missingOncallFallsBackToLineMembersThenAdminForConfirmedP0() {
        when(policies.resolve(LINE, ENV, "P0")).thenReturn(policy(List.of("INBOX"), 24));
        when(roster.resolve(LINE, ENV, OncallRole.PRIMARY)).thenReturn(List.of());
        when(users.findBusinessLineMembers(LINE)).thenReturn(List.of(new UserOptionResponse("bob", "Bob", "x"),
                new UserOptionResponse("carol", "Carol", "x")));
        routing.alert("run-1", "巡检助手", LINE, ENV, null, finding);
        verify(sender).send(anyString(), anyString(), eq(List.of("bob", "carol")), eq(List.of("INBOX")), anyString(), anyString(), anyString());
        routing.recover(LINE, ENV, resolved(), now());
        when(users.findBusinessLineMembers(LINE)).thenReturn(List.of());
        routing.alert("run-2", "巡检助手", LINE, ENV, null, finding);
        verify(sender).send(anyString(), anyString(), eq(List.of("admin")), anyList(), anyString(), anyString(), anyString());
    }

    @Test
    void ongoingP0CannotRepeatTheFirstAlertEvenAfterTheLegacySuppressionWindow() {
        assertTrue(routing.alert("run-1", "巡检助手", LINE, ENV, null, finding).sent());
        clock.advance(120);
        assertFalse(routing.alert("run-2", "巡检助手", LINE, ENV, null, finding).sent());
        clock.advance(72 * 3600);
        assertFalse(routing.alert("run-3", "巡检助手", LINE, ENV, null, finding).sent());
        verify(sender, times(1)).send(anyString(), anyString(), anyList(), anyList(), anyString(), anyString(), anyString());
        var state = stateMapper.find(LINE, ENV, "sig-elk");
        assertEquals(1, state.getAlertCount());
        assertEquals(state.getFirstAlertedAt(), state.getLastAlertedAt());
    }

    @Test
    void onlyTheFirstVerifiedP0AfterLowerFindingsCreatesAnAlert() {
        for (String level : List.of("P1", "P2", "P3")) {
            when(policies.resolve(LINE, ENV, level)).thenReturn(policy(List.of("INBOX", "WECOM"), 24));
            assertFalse(routing.covers(LINE, ENV, level));
            assertFalse(routing.alert("low-" + level, "巡检助手", LINE, ENV, null, severe(level)).sent());
        }
        var pending = ((tools.jackson.databind.node.ObjectNode) finding.deepCopy()).put("verificationStatus", "UNVERIFIED");
        assertFalse(routing.alert("pending", "巡检助手", LINE, ENV, null, pending).sent());
        verifyNoSend();
        assertNull(stateMapper.find(LINE, ENV, "sig-elk"));
        assertTrue(routing.alert("confirmed", "巡检助手", LINE, ENV, null, finding).sent());
        assertEquals(1, stateMapper.find(LINE, ENV, "sig-elk").getAlertCount());
    }

    @Test
    void inactiveOncallUsersAreSkippedAndTheFallbackIsReportedForAudit() {
        // 值班表里有 alice 和已停用的 ghost：只发给 alice，原因带回给调用方写审计
        when(roster.resolve(LINE, ENV, OncallRole.PRIMARY)).thenReturn(List.of("alice", "ghost", "gone"));
        var partial = routing.alert("run-1", "巡检助手", LINE, ENV, null, finding);
        assertTrue(partial.sent());
        verify(sender).send(anyString(), anyString(), eq(List.of("alice")), anyList(), anyString(), anyString(), anyString());
        assertEquals("部分值班人不是平台启用的用户，已跳过：ghost、gone", partial.note());

        // 值班人全都不在了：退回业务线成员
        routing.recover(LINE, ENV, resolved(), now());
        when(roster.resolve(LINE, ENV, OncallRole.PRIMARY)).thenReturn(List.of("ghost"));
        when(users.findBusinessLineMembers(LINE)).thenReturn(List.of(new UserOptionResponse("bob", "Bob", LINE)));
        var fallback = routing.alert("run-2", "巡检助手", LINE, ENV, null, finding);
        verify(sender).send(anyString(), anyString(), eq(List.of("bob")), anyList(), anyString(), anyString(), anyString());
        assertEquals("值班人不是平台启用的用户，已退回业务线成员：ghost", fallback.note());

        when(roster.resolve(LINE, ENV, OncallRole.PRIMARY)).thenReturn(List.of("alice"));
        assertNull(routing.resolveRecipients(LINE, ENV).note());
    }

    @Test
    void concurrentFirstReportsShareTheSignatureReservation() throws Exception {
        var start = new java.util.concurrent.CyclicBarrier(2);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var results = pool.invokeAll(List.<java.util.concurrent.Callable<Boolean>>of(
                    () -> { start.await(); return routing.alert("first", "巡检助手", LINE, ENV, null, finding).sent(); },
                    () -> { start.await(); return routing.alert("second", "巡检助手", LINE, ENV, null, finding).sent(); }
            ), 10, java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(results.getFirst().get() ^ results.getLast().get());
        }
        verify(sender, times(1)).send(anyString(), anyString(), anyList(), anyList(), anyString(), anyString(), anyString());
    }

    @Test
    void levelWithoutPolicyIsNeitherSentNorRecorded() {
        when(policies.resolve(LINE, ENV, "P0")).thenReturn(null);
        var result = routing.alert("run-1", "巡检助手", LINE, ENV, null, finding);

        assertFalse(result.sent());
        assertEquals(0, result.inboxRecipients());
        assertEquals("SKIPPED", result.wecom());
        verify(sender, never()).send(anyString(), anyString(), anyList(), anyList(), anyString(), anyString(), anyString());
        assertNull(stateMapper.find(LINE, ENV, "sig-elk"));
    }

    @Test
    void silentRecoveryAllowsAFreshConfirmedAlert() {
        routing.alert("run-1", "巡检助手", LINE, ENV, null, finding);
        clock.advance(10);
        routing.recover(LINE, ENV, resolved(), now());
        assertEquals(now(), stateMapper.find(LINE, ENV, "sig-elk").getResolvedAt());
        routing.recover(LINE, ENV, resolved(), now());
        verify(sender, times(1)).send(anyString(), anyString(), anyList(), anyList(), anyString(), anyString(), anyString());
        assertTrue(routing.alert("run-4", "巡检助手", LINE, ENV, null, finding).sent());
        var state = stateMapper.find(LINE, ENV, "sig-elk");
        assertEquals(2, state.getAlertCount());
        assertNull(state.getResolvedAt());
    }

    @Test
    void recoverIgnoresUnknownOrDisabledProblemsQuietly() {
        routing.recover(LINE, ENV, resolved(), now());
        routing.recover("BL000013", ENV, resolved(), now());
        verifyNoSend();

        routing.alert("run-1", "巡检助手", LINE, ENV, null, finding);
        when(policies.resolve(LINE, ENV, "P0")).thenReturn(null);
        clock.advance(60);
        routing.recover(LINE, ENV, resolved(), now());
        verify(sender, times(1)).send(anyString(), anyString(), anyList(), anyList(), anyString(), anyString(), anyString());
        assertEquals(clock.instant().atOffset(java.time.ZoneOffset.UTC).toLocalDateTime(), stateMapper.find(LINE, ENV, "sig-elk").getResolvedAt());
    }

    @Test
    void missingSignatureEnvironmentOrLevelNeverFallsBack() {
        when(policies.resolve(LINE, ENV, "P2")).thenReturn(policy(List.of("INBOX"), 24));
        var noSignature = ((tools.jackson.databind.node.ObjectNode) finding.deepCopy()).put("signature", " ");
        assertFalse(routing.alert("run-1", "巡检助手", LINE, ENV, null, noSignature).sent());
        assertFalse(routing.alert("run-2", "巡检助手", LINE, " ", null, finding).sent());
        assertFalse(routing.alert("run-3", "巡检助手", LINE, ENV, null, severe("UNASSESSED")).sent());
        assertFalse(routing.covers(LINE, ENV, "UNASSESSED"));
        verifyNoSend();
    }

    @Test
    void earlierRecoveryAndLaterLowerLevelDoNotOverwriteAnActiveAlert() {
        when(policies.resolve(LINE, ENV, "P2")).thenReturn(policy(List.of("INBOX"), 24));
        assertTrue(routing.alert("run-1", "巡检助手", LINE, ENV, null, finding).sent());
        routing.recover(LINE, ENV, resolved(), now().minusSeconds(1));
        clock.advance(25 * 3600L);
        assertFalse(routing.alert("run-3", "巡检助手", LINE, ENV, null, severe("P2")).sent());
        assertEquals("P0", stateMapper.find(LINE, ENV, "sig-elk").getSeverity());
        assertNull(stateMapper.find(LINE, ENV, "sig-elk").getResolvedAt());
    }

    @Test
    void totalChannelFailureDoesNotStartTheSilenceWindow() {
        when(sender.send(anyString(), anyString(), anyList(), anyList(), anyString(), anyString(), anyString()))
                .thenReturn(new PatrolNoticeSender.Outcome(0, "FAILED"), new PatrolNoticeSender.Outcome(1, "SENT"));
        assertFalse(routing.alert("run-1", "巡检助手", LINE, ENV, null, finding).sent());
        assertNull(stateMapper.find(LINE, ENV, "sig-elk"));
        assertTrue(routing.alert("run-2", "巡检助手", LINE, ENV, null, finding).sent());
    }

    @Test
    void ticketRemindersContinueAfterBothEscalationsAndAreThrottledAcrossWorkers() throws Exception {
        long id = insertTicket("t-1", "sig-elk");
        assertTrue(routing.alert("t-1", "巡检助手", LINE, ENV, id, finding).sent());
        jdbc.update("UPDATE pm_iteration_ticket SET escalation_level=2 WHERE id=?", id);
        clock.advance(3599);
        routing.remindOverdue();
        assertEquals(1, sendCount());
        clock.advance(1);
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var first = pool.submit(routing::remindOverdue);
            var second = pool.submit(routing::remindOverdue);
            first.get(10, java.util.concurrent.TimeUnit.SECONDS);
            second.get(10, java.util.concurrent.TimeUnit.SECONDS);
        }
        verify(sender).send(contains("P0"), contains("响应、解决超时"), eq(List.of("alice")),
                eq(List.of("INBOX", "WECOM")), eq(LINE), eq(ENV), contains("PATROL_REMINDER:" + id + ":"));
        assertEquals(2, sendCount());
        var reminder = stateMapper.find(LINE, ENV, "sig-elk");
        assertEquals(now(), reminder.getLastRemindedAt());
        assertEquals(1, reminder.getAlertCount());
        clock.advance(5 * 3600 + 50);
        routing.remindOverdue();
        routing.remindOverdue();
        assertEquals(3, sendCount());
        clock.advance(3599);
        routing.remindOverdue();
        assertEquals(3, sendCount());
        clock.advance(1);
        routing.remindOverdue();
        assertEquals(4, sendCount());
        routing.recover(LINE, ENV, resolved(), now());
        clock.advance(7200);
        routing.remindOverdue();
        assertEquals(4, sendCount());
    }

    @Test
    void ackStopsResponseRemindersAndReopeningAsANewTicketAllowsANewFirstAlert() {
        var custom = policy(List.of("INBOX"), 72);
        custom.setOverdueReminderMinutes(10);
        when(policies.resolve(LINE, ENV, "P0")).thenReturn(custom);
        long id = insertTicket("t-1", "sig-elk");
        assertTrue(routing.alert("t-1", "巡检助手", LINE, ENV, id, finding).sent());
        clock.advance(599);
        routing.remindOverdue();
        assertEquals(1, sendCount());
        clock.advance(1);
        routing.remindOverdue();
        assertEquals(2, sendCount());
        jdbc.update("UPDATE pm_iteration_ticket SET acknowledged_at=? WHERE id=?", now(), id);
        clock.advance(600);
        routing.remindOverdue();
        assertEquals(2, sendCount());
        clock.advance(600);
        routing.remindOverdue();
        assertEquals(3, sendCount());
        jdbc.update("UPDATE pm_iteration_ticket SET status='CLOSED' WHERE id=?", id);
        clock.advance(600);
        routing.remindOverdue();
        assertEquals(3, sendCount());
        long successor = insertTicket("t-2", "sig-elk");
        assertTrue(routing.alert("t-2", "巡检助手", LINE, ENV, successor, finding).sent());
        var state = stateMapper.find(LINE, ENV, "sig-elk");
        assertEquals(successor, state.getTicketId());
        assertNull(state.getLastRemindedAt());
        assertEquals(4, sendCount());
    }

    @Test
    void ticketWithoutAnAuthorizedFirstAlertAndAdoptedTicketsAreSilent() {
        long id = insertTicket("t-1", "sig-elk");
        clock.advance(3600);
        routing.remindOverdue();
        verifyNoSend();
        assertFalse(routing.alert("old-run", "巡检助手", LINE, ENV, id, finding).sent());
        assertTrue(routing.alert("t-1", "巡检助手", LINE, ENV, id, finding).sent());
        jdbc.update("UPDATE pm_iteration_ticket SET assessment_id=101 WHERE id=?", id);
        clock.advance(3600);
        routing.remindOverdue();
        assertEquals(1, sendCount());
    }

    private long insertTicket(String run, String signature) {
        var ticket = new cn.aslight.workhub.model.ticket.IterationTicketEntity();
        ticket.setTicketNo(run);
        ticket.setSourceRunId(run);
        ticket.setSignature(signature);
        ticket.setTitle("测试告警");
        ticket.setSeverity("P0");
        ticket.setStatus("PENDING_DEV");
        ticket.setBusinessLineCode(LINE);
        ticket.setEnvironmentCode(ENV);
        ticket.setSourceType("AGENT_PATROL");
        ticket.setRespondDueAt(now().plusMinutes(5));
        ticket.setResolveDueAt(now().plusMinutes(30));
        ticket.setCreatedBy("system");
        ticket.setCreatedAt(now());
        ticket.setUpdatedAt(now());
        ticketMapper.insert(ticket);
        return ticket.getId();
    }

    private long sendCount() {
        return org.mockito.Mockito.mockingDetails(sender).getInvocations().stream()
                .filter(call -> call.getMethod().getName().equals("send")).count();
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private void verifyNoSend() {
        verify(sender, never()).send(anyString(), anyString(), anyList(), anyList(), anyString(), anyString(), anyString());
    }

    private JsonNode severe(String severity) {
        return ((tools.jackson.databind.node.ObjectNode) finding.deepCopy()).put("severity", severity);
    }

    private JsonNode resolved() {
        return ((tools.jackson.databind.node.ObjectNode) finding.deepCopy()).put("disposition", "RESOLVED");
    }

    private static NotifyPolicyEntity policy(List<String> channels, Integer suppressHours) {
        var policy = new NotifyPolicyEntity();
        policy.setChannels(String.join(",", channels));
        policy.setSuppressHours(suppressHours);
        return policy;
    }

    @Test
    void theAlertWritesTheBusinessLineAsNameAndCodeWhileTheDedupeKeyKeepsTheCode() {
        routing.setBusinessLineNames(BusinessLineNames.fixed(Map.of(LINE, "测试业务线")));

        routing.alert("run-1", "巡检助手", LINE, ENV, null, finding);

        verify(sender).send(anyString(), contains("业务线：测试业务线（BL000012）  环境：PROD"), eq(List.of("alice")), anyList(), eq(LINE),
                eq(ENV), eq("PATROL_ALERT:BL000012:PROD:sig-elk:run-1"));
    }
}
