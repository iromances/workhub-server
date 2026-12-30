package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.integration.wecom.WecomRobotMessageSender;
import cn.aslight.workhub.integration.wecom.WecomRobotSendResult;
import cn.aslight.workhub.model.ops.grading.PatrolDelivery;
import cn.aslight.workhub.service.notification.NotificationService;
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

    @BeforeEach void initSender() {
        sender = new PatrolDeliveryService(deliveries, store, notices, wecom, settings, gates, policies, access, manager, json);
        ReflectionTestUtils.setField(sender, "clock", clock);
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
                accept(report("rollback", "P1"), PROD);
                assertEquals(2, count("ops_patrol_delivery"));
                verifyNoInteractions(notices, wecom);
                outer.setRollbackOnly();
            });
            assertEquals(0, count("ops_patrol_delivery"));
            verifyNoInteractions(notices, wecom);
            tx.executeWithoutResult(outer -> {
                accept(report("commit", "P1"), PROD);
                verifyNoInteractions(notices, wecom);
            });
            assertEquals(2, deliveries.list(active().id).stream().filter(d -> "SENT".equals(d.status())).count());
            sender.scan();
            accept(report("commit", "P1"), PROD);
            verify(wecom, times(1)).send(any());
            verify(notices, times(1)).createSystemNotification(eq("primary"), any(), any(), any(), eq(LINE), eq("PROD"), any());
            verifyNoMoreInteractions(notices, wecom);
        }
    }

    @Test void noDuplicateInboxWhenRobotFailsAndBackupsAreEscalated() {
        when(wecom.send(any())).thenReturn(new WecomRobotSendResult(false, 40001, "演练失败"));
        accept(report("first", "P0"), PROD);
        sender.scan();
        assertEquals("RETRY", robot().status());
        assertEquals(LocalDateTime.now(clock).plusMinutes(1), robot().nextAttemptAt());
        verify(notices).createSystemNotification(eq("backup"), any(), contains("紧急投递异常"), any(), any(), any(), any());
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
        accept(report("timeout", "P1"), PROD);
        sender.scan();
        assertEquals("UNKNOWN", robot().status());
        clock.advance(86400);
        sender.scan();
        verify(wecom, times(1)).send(any());
        var a = active();
        act(a, "lead", command(a, "CONFIRM_DELIVERY").put("deliveryId", robot().id())
                .put("received", true).put("reason", "已核对机器人回执"));
        assertEquals("SENT", robot().status());
        accept(report("upgrade", "P0"), PROD);
        var now = LocalDateTime.now(clock);
        assertEquals(1, deliveries.claim(robot().id(), now, "old", now.plusSeconds(120)));
        clock.advance(121);
        sender.scan();
        assertEquals("UNKNOWN", robot().status());
        verify(wecom, times(1)).send(any());
    }

    @Test void concurrentWorkersClaimOneDeliveryAndRecoveryTargetsOnlySuccessfulChannels() throws Exception {
        when(wecom.send(any())).thenReturn(new WecomRobotSendResult(false, 40001, "失败"));
        accept(report("repeat", "P2"), PROD);
        long id = robot().id();
        try (var workers = Executors.newFixedThreadPool(2)) {
            var one = workers.submit(() -> sender.dispatch(id));
            var two = workers.submit(() -> sender.dispatch(id));
            one.get(10, TimeUnit.SECONDS);
            two.get(10, TimeUnit.SECONDS);
        }
        verify(wecom, times(1)).send(any());
        sender.scan();
        var recovery = report("recovered", "P2");
        ((ObjectNode) recovery.at("/findings/0")).put("disposition", "RESOLVED");
        accept(recovery, PROD);
        sender.scan();
        var recovered = deliveries.list(active().id).stream().filter(d -> "RECOVERY".equals(d.kind())).toList();
        assertEquals(1, recovered.size());
        assertEquals("dev", recovered.getFirst().target());
        assertEquals("SENT", recovered.getFirst().status());
        assertEquals("CANCELLED", robot().status());
    }

    @Test void ambiguousScopeOnlyRemindsTheCurrentlyAuthorizedPlatformOwner() {
        var r = report("ambiguous", "P0");
        ((ObjectNode) r.at("/findings/0")).put("verificationStatus", "INFERRED");
        accept(r, PROD, TEST);
        var state = journal.read(store.forReport("ambiguous").getFirst().stateJson());
        assertTrue(state.restricted());
        assertEquals("INFERRED", state.verificationStatus);
        assertNull(state.currentSeverity);
        assertEquals(1, deliveries.list(state.id).size());
        sender.scan();
        sender.scan();
        verify(notices).createSystemNotification(eq("platform-owner"), eq("PATROL_NOTICE"), eq("巡检归属待核对"),
                eq("请在巡检中心核对处置 #" + state.id + " 的业务线、环境和签名。"), isNull(), isNull(), any());
        accept(report("disabled", "P1"), PROD, TEST);
        when(permissions.permissionCodes((long) "platform-owner".hashCode())).thenReturn(java.util.List.of("agent:task:view"));
        sender.scan();
        verifyNoMoreInteractions(notices);
        verifyNoInteractions(wecom);
        assertEquals(0, count("pm_iteration_ticket"));
    }

    @Test void anExistingIncidentThatBecomesHardWarnsExactlyOnce() {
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
        assertEquals(1, deliveries.list(a.id).stream().filter(d -> "WECOM".equals(d.channel())).count());
        assertEquals("WARNING", robot().kind());
        assertEquals(0, count("pm_iteration_ticket"));
    }

    @Test void verifiedRecoveryOfUnrankedSignalKeepsItsAlertChannelAndHasNoTicket() {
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
        verify(wecom).send(any());
        clock.advance(1);
        var bindingTarget = new cn.aslight.workhub.service.ops.signal.SignalBinding.Target(PROD, 18, "f1", "disk",
                incident.getFirstSeenAt(), incident.getFirstSeenAt(), null);
        when(binding.targets(any())).thenReturn(java.util.Map.of("f1", bindingTarget));
        var recovery = report("recover-alert", "P1");
        ((ObjectNode) recovery.at("/findings/0")).put("disposition", "RESOLVED");
        acceptFrom(recovery, cn.aslight.workhub.model.agent.AgentConversationEntity.SIGNAL, PROD);
        sender.scan();
        verify(wecom, times(2)).send(any());
        assertEquals(0, count("pm_iteration_ticket"));
        assertNull(store.active(LINE, "PROD", "disk"));
    }

    @Test void repeatedRecoveryDoesNotCancelAnUnsentReceiptAndRenewedRiskSupersedesIt() {
        when(wecom.send(any())).thenReturn(new WecomRobotSendResult(true, 0, "成功"));
        accept(report("alarm", "P1"), PROD);
        sender.scan();
        for (String id : java.util.List.of("clear-1", "clear-2")) {
            clock.advance(1);
            var recovery = report(id, "P1");
            ((ObjectNode) recovery.at("/findings/0")).put("disposition", "RESOLVED");
            accept(recovery, PROD);
        }
        assertEquals(1, deliveries.list(active().id).stream().filter(d -> "RECOVERY".equals(d.kind())
                && "WECOM".equals(d.channel()) && "PENDING".equals(d.status())).count());
        var old = robot();
        clock.advance(1);
        accept(report("recurring", "P1"), PROD);
        sender.scan();
        assertEquals("CANCELLED", deliveries.lock(old.id()).status());
        assertEquals("ALERT", robot().kind());
        verify(wecom, times(2)).send(any());
    }

    @Test void unknownRobotReceiptHoldsLaterSameLevelAlertsUntilConfirmed() {
        when(wecom.send(any())).thenReturn(new WecomRobotSendResult(false, -1, "未知"));
        accept(report("unknown", "P1"), PROD);
        sender.scan();
        assertEquals("UNKNOWN", robot().status());
        clock.advance(60);
        accept(report("later", "P1"), PROD);
        sender.scan();
        verify(wecom).send(any());
        assertEquals("PENDING", robot().status());
        clock.advance(60);
        accept(report("upgrade", "P0"), PROD);
        sender.scan();
        verify(wecom, times(2)).send(any());
    }

    @Test void newAnomalyAfterRecoveryStartsAFreshSilencePeriod() {
        when(wecom.send(any())).thenReturn(new WecomRobotSendResult(true, 0, "成功"));
        accept(report("start", "P1"), PROD);
        sender.scan();
        clock.advance(1);
        accept(report("same", "P1"), PROD);
        sender.scan();
        verify(wecom, times(1)).send(any());
        var recovery = report("recover", "P1");
        ((ObjectNode) recovery.at("/findings/0")).put("disposition", "RESOLVED");
        accept(recovery, PROD);
        sender.scan();
        verify(wecom, times(2)).send(any());
        clock.advance(1);
        accept(report("repeat", "P1"), PROD);
        sender.scan();
        verify(wecom, times(3)).send(any());
        assertEquals(1, count("pm_iteration_ticket"));
    }

    @Test void pausedOrOutOfScopeLeavesPendingDataUntouched() {
        accept(report("pause", "P1"), PROD);
        mode(PatrolGradingSettings.Mode.PAUSED);
        initSender();
        sender.scan();
        verifyNoInteractions(wecom, notices);
        assertEquals("PENDING", robot().status());
        assertNull(active().acknowledgedAt);
        assertThrows(IllegalArgumentException.class, () -> new PatrolGradingSettings(PatrolGradingSettings.Mode.LIVE, "*/PROD"));
    }
}
