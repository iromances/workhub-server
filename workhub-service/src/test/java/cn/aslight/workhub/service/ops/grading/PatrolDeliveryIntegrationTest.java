package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.integration.wecom.WecomRobotMessageSender;
import cn.aslight.workhub.integration.wecom.WecomRobotSendResult;
import cn.aslight.workhub.model.ops.grading.PatrolDelivery;
import cn.aslight.workhub.service.notification.NotificationService;
import cn.aslight.workhub.service.ticket.IterationTicketService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.event.TransactionalEventListenerFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.LocalDateTime;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PatrolDeliveryIntegrationTest extends PatrolWorkflowFixture {
    private final NotificationService notices = mock(NotificationService.class);
    private final WecomRobotMessageSender wecom = mock(WecomRobotMessageSender.class);
    private PatrolDeliveryService sender;
    private PatrolWatchdog watchdog;

    @BeforeEach void initSender() {
        sender = new PatrolDeliveryService(deliveries, store, notices, wecom, settings, gates, evaluation, manager, json);
        ReflectionTestUtils.setField(sender, "clock", clock);
        watchdog = new PatrolWatchdog(settings, gates, store, journal, evaluation, decisions, projection,
                sender, rechecks, mock(IterationTicketService.class), manager);
        ReflectionTestUtils.setField(watchdog, "clock", clock);
    }

    private PatrolDelivery robot() {
        return deliveries.list(active().id).stream().filter(r -> "WECOM".equals(r.channel())).findFirst().orElseThrow();
    }

    @Test void springEventsSendOnlyAfterCommitAndCompensationDoesNotRepeatThem() {
        when(wecom.send(any())).thenReturn(new WecomRobotSendResult(true, 0, "成功"));
        try (var context = new AnnotationConfigApplicationContext()) {
            context.registerBean(TransactionalEventListenerFactory.class);
            context.registerBean(PatrolDeliveryService.class, () -> sender);
            context.registerBean(PatrolJournal.class, () -> journal);
            context.refresh();
            tx.executeWithoutResult(outer -> {
                accept(report("rollback", "P0"), PROD);
                assertEquals(3, count("ops_patrol_delivery"));
                verifyNoInteractions(notices, wecom);
                outer.setRollbackOnly();
            });
            assertEquals(0, count("ops_patrol_delivery"));
            verifyNoInteractions(notices, wecom);
            tx.executeWithoutResult(outer -> {
                accept(report("commit", "P0"), PROD);
                verifyNoInteractions(notices, wecom);
            });
            assertEquals(3, deliveries.list(active().id).stream().filter(d -> "SENT".equals(d.status())).count());
            sender.scan();
            accept(report("commit", "P0"), PROD);
            verify(wecom, times(1)).send(any());
            verify(notices, times(1)).createSystemNotification(eq("primary"), any(), any(), any(), eq(LINE), eq("PROD"), any());
            verify(notices).createSystemNotification(eq("lead"), any(), any(), any(), eq(LINE), eq("PROD"), any());
            verifyNoMoreInteractions(notices, wecom);
        }
    }

    @Test void noDuplicateInboxOrExtraBackupWhenRobotFails() {
        when(wecom.send(any())).thenReturn(new WecomRobotSendResult(false, 40001, "演练失败"));
        accept(report("first", "P0"), PROD);
        sender.scan();
        assertEquals("RETRY", robot().status());
        assertEquals(LocalDateTime.now(clock).plusMinutes(1), robot().nextAttemptAt());
        verify(notices, never()).createSystemNotification(eq("backup"), any(), any(), any(), any(), any(), any());
        for (int delay : new int[]{60, 300, 900}) {
            clock.advance(delay - 1);
            sender.scan();
            assertEquals("RETRY", robot().status());
            clock.advance(1);
            sender.scan();
        }
        assertEquals("FAILED", robot().status());
        assertEquals(4, robot().attemptCount());
        sender.scan();
        verify(wecom, times(4)).send(any());
        verify(notices, times(1)).createSystemNotification(eq("primary"), any(), any(), any(), any(), any(), any());
        assertNull(active().acknowledgedAt);
    }

    @Test void ambiguousReceiptAndExpiredLeaseNeverBlindlyRetry() {
        when(wecom.send(any())).thenReturn(new WecomRobotSendResult(false, -1, "超时"));
        accept(report("timeout", "P0"), PROD);
        sender.scan();
        assertEquals("UNKNOWN", robot().status());
        clock.advance(86400);
        sender.scan();
        verify(wecom, times(1)).send(any());
        var a = active();
        act(a, "lead", command(a, "CONFIRM_DELIVERY").put("deliveryId", robot().id())
                .put("received", true).put("reason", "已核对机器人回执"));
        assertEquals("SENT", robot().status());
        recover();
        clock.advance(1);
        accept(report("new-risk", "P0"), PROD);
        var now = LocalDateTime.now(clock);
        assertEquals(1, deliveries.claim(robot().id(), now, "old", now.plusSeconds(120)));
        clock.advance(121);
        sender.scan();
        assertEquals("UNKNOWN", robot().status());
        verify(wecom, times(1)).send(any());
    }

    @Test void concurrentWorkersClaimOnceAndRecoveryCancelsRetriesSilently() throws Exception {
        when(wecom.send(any())).thenReturn(new WecomRobotSendResult(false, 40001, "失败"));
        accept(report("repeat", "P0"), PROD);
        long id = robot().id();
        try (var workers = Executors.newFixedThreadPool(2)) {
            var one = workers.submit(() -> sender.dispatch(id));
            var two = workers.submit(() -> sender.dispatch(id));
            one.get(10, TimeUnit.SECONDS);
            two.get(10, TimeUnit.SECONDS);
        }
        verify(wecom, times(1)).send(any());
        sender.scan();
        var recovery = report("recovered", "P0");
        ((ObjectNode) recovery.at("/findings/0")).put("disposition", "RESOLVED");
        accept(recovery, PROD);
        sender.scan();
        var recovered = deliveries.list(active().id).stream().filter(d -> "RECOVERY".equals(d.kind())).toList();
        assertTrue(recovered.isEmpty());
        assertEquals("CANCELLED", robot().status());
        clock.advance(60);
        sender.scan();
        verify(wecom, times(1)).send(any());
    }

    @Test void ambiguousScopeCreatesNoNotifications() {
        var r = report("ambiguous", "P0");
        ((ObjectNode) r.at("/findings/0")).put("verificationStatus", "INFERRED");
        accept(r, PROD, TEST);
        var state = journal.read(store.forReport("ambiguous").getFirst().stateJson());
        assertTrue(state.restricted());
        assertEquals("INFERRED", state.verificationStatus);
        assertNull(state.currentSeverity);
        assertTrue(deliveries.list(state.id).isEmpty());
        sender.scan();
        accept(report("disabled", "P1"), PROD, TEST);
        when(permissions.permissionCodes((long) "platform-owner".hashCode())).thenReturn(java.util.List.of("agent:task:view"));
        sender.scan();
        verifyNoMoreInteractions(notices);
        verifyNoInteractions(wecom);
        assertEquals(0, count("pm_iteration_ticket"));
    }

    @Test void anExistingIncidentThatBecomesHardAwaitsVerificationSilently() {
        var signal = new cn.aslight.workhub.model.ops.signal.SignalIncidentEntity();
        signal.setId(17L);
        signal.setBusinessLineCode(LINE);
        signal.setEnvironmentCode("PROD");
        signal.setActiveKey(0L);
        signal.setFirstSeenAt(LocalDateTime.now(clock).minusMinutes(10));
        signal.setFingerprint("disk");
        tx.executeWithoutResult(t -> decisions.signal(signal, "transition:17a", false, clock.instant()));
        assertTrue(deliveries.list(active().id).isEmpty());
        clock.advance(1);
        tx.executeWithoutResult(t -> decisions.signal(signal, "transition:17b", true, clock.instant()));
        tx.executeWithoutResult(t -> decisions.signal(signal, "transition:17c", true, clock.instant()));
        var a = active();
        assertEquals("P1", a.alertSeverity);
        assertNull(a.currentSeverity);
        assertEquals(clock.instant().plusSeconds(300), a.verifyDueAt);
        assertTrue(deliveries.list(a.id).isEmpty());
        sender.scan();
        verifyNoInteractions(notices, wecom);
        assertEquals(0, count("pm_iteration_ticket"));
    }

    @Test void verifiedRecoveryOfUnrankedSignalIsSilentAndHasNoTicket() {
        when(wecom.send(any())).thenReturn(new WecomRobotSendResult(true, 0, "成功"));
        var incident = new cn.aslight.workhub.model.ops.signal.SignalIncidentEntity();
        incident.setId(18L);
        incident.setBusinessLineCode(LINE);
        incident.setEnvironmentCode("PROD");
        incident.setActiveKey(0L);
        incident.setStatus("ACTIVE");
        incident.setFirstSeenAt(java.time.LocalDateTime.now(clock));
        incident.setFingerprint("disk");
        when(incidents.lockById(18L)).thenReturn(incident);
        tx.executeWithoutResult(status -> decisions.signal(incident, "transition:18", true, clock.instant()));
        sender.scan();
        assertNull(active().currentSeverity);
        verifyNoInteractions(notices, wecom);
        clock.advance(1);
        var bindingTarget = new cn.aslight.workhub.service.ops.signal.SignalBinding.Target(PROD, 18, "f1", "disk",
                incident.getFirstSeenAt(), incident.getFirstSeenAt(), null);
        when(binding.targets(any())).thenReturn(java.util.Map.of("f1", bindingTarget));
        var recovery = report("recover-alert", "P1");
        ((ObjectNode) recovery.at("/findings/0")).put("disposition", "RESOLVED");
        acceptFrom(recovery, cn.aslight.workhub.model.agent.AgentConversationEntity.SIGNAL, PROD);
        sender.scan();
        verifyNoInteractions(notices, wecom);
        assertEquals(0, count("pm_iteration_ticket"));
        assertNull(store.active(LINE, "PROD", "disk"));
    }

    @Test void repeatedRecoveryIsSilentAndRenewedRiskStartsOneNewRound() {
        when(wecom.send(any())).thenReturn(new WecomRobotSendResult(true, 0, "成功"));
        accept(report("alarm", "P0"), PROD);
        sender.scan();
        for (String id : java.util.List.of("clear-1", "clear-2")) {
            clock.advance(1);
            var recovery = report(id, "P0");
            ((ObjectNode) recovery.at("/findings/0")).put("disposition", "RESOLVED");
            accept(recovery, PROD);
        }
        assertTrue(deliveries.list(active().id).stream().noneMatch(d -> "RECOVERY".equals(d.kind())));
        var old = robot();
        clock.advance(1);
        accept(report("recurring", "P0"), PROD);
        sender.scan();
        assertEquals("SENT", deliveries.lock(old.id()).status());
        assertNotEquals(old.id(), robot().id());
        assertEquals("ALERT", robot().kind());
        verify(wecom, times(2)).send(any());
    }

    private void recover() {
        var recovery = report("recovery", "P0");
        ((ObjectNode) recovery.at("/findings/0")).put("disposition", "RESOLVED");
        accept(recovery, PROD);
    }

    @Test void unknownRobotReceiptDoesNotRetriggerOnNewEvidence() {
        when(wecom.send(any())).thenReturn(new WecomRobotSendResult(false, -1, "未知"));
        accept(report("unknown", "P0"), PROD);
        sender.scan();
        assertEquals("UNKNOWN", robot().status());
        clock.advance(60);
        accept(report("later", "P0"), PROD);
        sender.scan();
        verify(wecom).send(any());
        assertEquals("UNKNOWN", robot().status());
        clock.advance(60);
        accept(report("again", "P0"), PROD);
        sender.scan();
        verify(wecom, times(1)).send(any());
    }

    @Test void unknownReceiptOnlyBlocksItsTargetInTheSameRound() {
        when(wecom.send(any())).thenReturn(new WecomRobotSendResult(false, -1, "未知"),
                new WecomRobotSendResult(true, 0, "成功"));
        accept(report("first-unknown", "P0"), PROD);
        sender.scan();
        var unknown = robot();
        tick(3600);
        assertEquals("CANCELLED", robot().status());
        verify(wecom, times(1)).send(any());
        verify(notices, times(2)).createSystemNotification(eq("primary"), any(), any(), any(), any(), any(), any());
        var a = active();
        assertThrows(PatrolException.class, () -> act(a, "lead", command(a, "CONFIRM_DELIVERY")
                .put("deliveryId", unknown.id()).put("received", false).put("reason", "核对上一个时段")));
        recover();
        clock.advance(1);
        accept(report("new-round", "P0"), PROD);
        sender.scan();
        assertEquals("SENT", robot().status());
        tick(3600);
        assertEquals("REMINDER", robot().kind());
        assertEquals("SENT", robot().status());
        verify(wecom, times(3)).send(any());
        assertEquals("UNKNOWN", deliveries.lock(unknown.id()).status());
    }

    @Test void newAnomalyAfterRecoveryStartsAFreshSilencePeriod() {
        when(wecom.send(any())).thenReturn(new WecomRobotSendResult(true, 0, "成功"));
        accept(report("start", "P0"), PROD);
        sender.scan();
        clock.advance(1);
        accept(report("same", "P0"), PROD);
        sender.scan();
        verify(wecom, times(1)).send(any());
        var recovery = report("recover", "P0");
        ((ObjectNode) recovery.at("/findings/0")).put("disposition", "RESOLVED");
        accept(recovery, PROD);
        sender.scan();
        verify(wecom, times(1)).send(any());
        clock.advance(1);
        accept(report("repeat", "P0"), PROD);
        sender.scan();
        verify(wecom, times(2)).send(any());
        assertEquals(1, count("pm_iteration_ticket"));
    }

    private void tick(long seconds) {
        clock.advance(seconds);
        watchdog.clocks();
        sender.scan();
    }

    private void assertSent(int times) {
        verify(wecom, times(times)).send(any());
        verify(notices, times(times)).createSystemNotification(eq("primary"), eq("PATROL_NOTICE"), contains("P0"),
                any(), eq(LINE), eq("PROD"), any());
        verify(notices, times(times)).createSystemNotification(eq("lead"), any(), any(), any(), any(), any(), any());
        verifyNoMoreInteractions(notices, wecom);
    }

    @Test void onlyConfirmedP0NotifiesAndOverdueTargetsShareOneSlidingHour() {
        when(wecom.send(any())).thenReturn(new WecomRobotSendResult(true, 0, "成功"));
        for (String severity : java.util.List.of("P3", "P2", "P1")) {
            accept(report("low-" + severity, severity), PROD);
            tick(60);
        }
        var candidate = report("candidate", "P0");
        ((ObjectNode) candidate.at("/findings/0")).put("verificationStatus", "UNVERIFIED");
        accept(candidate, PROD);
        tick(60);
        assertSent(0);
        accept(report("up", "P0"), PROD);
        sender.scan();
        assertEquals("UPGRADE", robot().kind());
        assertSent(1);
        tick(300);
        assertTrue(active().responseOverdue);
        tick(600);
        accept(report("same-level", "P0"), PROD);
        tick(2699);
        assertSent(1);
        tick(1);
        tick(0);
        assertEquals("REMINDER", robot().kind());
        assertSent(2);
        tick(3 * 3600 + 42);
        tick(3599);
        assertSent(3);
        tick(1);
        assertSent(4);
        recover();
        tick(7200);
        assertSent(4);
    }

    @Test void policyOverridesDefaultAndAcknowledgementStopsResponseOnlyReminders() {
        jdbc.update("UPDATE ops_patrol_notify_policy SET overdue_reminder_minutes=6 WHERE severity='P0'");
        when(wecom.send(any())).thenReturn(new WecomRobotSendResult(true, 0, "成功"));
        accept(report("start", "P0"), PROD);
        sender.scan();
        assertEquals(6, active().route.overdueReminderMinutes());
        tick(359);
        assertSent(1);
        tick(1);
        assertSent(2);
        acknowledge(active(), "primary");
        tick(360);
        assertSent(2);
        tick(180);
        assertSent(3);
    }

    @Test void delayedDispatchAndConcurrentWatchdogsDoNotDuplicateReminders() throws Exception {
        when(wecom.send(any())).thenReturn(new WecomRobotSendResult(true, 0, "成功"));
        accept(report("delay", "P0"), PROD);
        tick(4000);
        assertSent(1);
        tick(3599);
        assertSent(1);
        clock.advance(1);
        try (var workers = Executors.newFixedThreadPool(2)) {
            var first = workers.submit(watchdog::clocks);
            var second = workers.submit(watchdog::clocks);
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
        }
        sender.scan();
        assertSent(2);
        assertEquals(6, count("ops_patrol_delivery"));
    }

    @Test void staleQueuedRemindersAndRetiredKindsCannotLeakThroughEitherChannel() {
        accept(report("stale", "P0"), PROD);
        jdbc.update("UPDATE ops_patrol_delivery SET kind='ASSIGNED'");
        sender.scan();
        assertTrue(deliveries.list(active().id).stream().allMatch(row -> "CANCELLED".equals(row.status())));
        clock.advance(3600);
        watchdog.clocks();
        assertEquals("PENDING", robot().status());
        recover();
        sender.scan();
        assertEquals("CANCELLED", robot().status());
        verifyNoInteractions(notices, wecom);
    }

    @Test void changingAuthorizedChannelsAndRosterBeforeDispatchCannotAddRecipients() {
        accept(report("restricted", "P0"), PROD);
        jdbc.update("UPDATE ops_patrol_notify_policy SET channels='INBOX' WHERE severity='P0'");
        jdbc.update("DELETE FROM ops_oncall_roster WHERE role='PRIMARY'");
        sender.scan();
        verifyNoInteractions(wecom);
        verify(notices).createSystemNotification(eq("lead"), any(), any(), any(), any(), any(), any());
        verifyNoMoreInteractions(notices);
        assertEquals("CANCELLED", robot().status());
    }

    @Test void pausedOrOutOfScopeLeavesPendingDataUntouched() {
        accept(report("pause", "P0"), PROD);
        mode(PatrolGradingSettings.Mode.PAUSED);
        initSender();
        sender.scan();
        verifyNoInteractions(wecom, notices);
        assertEquals("PENDING", robot().status());
        assertNull(active().acknowledgedAt);
        assertThrows(IllegalArgumentException.class, () -> new PatrolGradingSettings(PatrolGradingSettings.Mode.LIVE, "*/PROD"));
    }
}
