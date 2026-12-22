package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.model.ops.grading.PatrolAssessment;
import cn.aslight.workhub.service.ticket.IterationTicketService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.node.ObjectNode;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PatrolWatchdogTest extends PatrolWorkflowFixture {
    private final IterationTicketService tickets = mock(IterationTicketService.class);
    private PatrolWatchdog watchdog;

    @BeforeEach void up() {
        watchdog = new PatrolWatchdog(settings, gates, store, journal, evaluation, decisions, projection,
                mock(PatrolDeliveryService.class), rechecks, tickets, manager);
        ReflectionTestUtils.setField(watchdog, "clock", clock);
    }

    @Test void bothTimeBoundariesUpgradeWithoutNewReportsAndRepeatedScanDoesNothing() {
        var r = report("timed", "P2").put("schemaVersion", 3);
        var risk = ((ObjectNode) r.at("/findings/0")).putObject("risk");
        risk.put("nature", "RISK").put("potentialImpact", "CATASTROPHIC")
                .put("failureAt", clock.instant().plusSeconds(86401 + 2400).toString())
                .put("actionMinutes", 25).put("validationMinutes", 10).put("bufferMinutes", 5)
                .putArray("evidenceKeys").add("e1");
        accept(r, PROD);
        assertEquals("P2", active().currentSeverity);
        clock.advance(1);
        watchdog.clocks();
        assertEquals("P1", active().currentSeverity);
        var id = active().ticketId;
        assertEquals("P1", ticketMapper.findById(id).getSeverity());
        clock.advance(86400);
        watchdog.clocks();
        var a = active();
        assertTrue(a.grade.immediate());
        assertTrue(a.actionOverdue);
        assertTrue(a.responseOverdue);
        assertEquals("P0", ticketMapper.findById(id).getSeverity());
        assertEquals("P0", a.peakSeverity);
        watchdog.clocks();
        assertEquals(a.version, active().version);
    }

    @Test void expiredControlDemandsNewEvidence() {
        accept(report("risk", "P1"), PROD);
        var ack = acknowledge(active(), "primary");
        var command = command(ack, "CONTROL").put("evidence", "已扩容").put("remainingRisk", "增长仍未停止")
                .put("until", clock.instant().plusSeconds(3600).toString()).put("expiryAlert", "剩余容量小于 30 GB")
                .put("permanentOwner", "dev").put("permanentDueAt", clock.instant().plusSeconds(86400).toString());
        var controlled = act(ack, "primary", command);
        assertEquals(PatrolAssessment.Status.CONTROLLED, controlled.handlingStatus);
        assertNotNull(controlled.reviewDueAt);
        clock.advance(2700);
        watchdog.clocks();
        assertTrue(active().controlWarned);
        clock.advance(900);
        watchdog.clocks();
        var expired = active();
        assertNull(expired.control);
        assertEquals(PatrolAssessment.Status.PROCESSING, expired.handlingStatus);
        assertEquals("P1", expired.currentSeverity);
        assertTrue(expired.needsVerification);
        assertTrue(deliveries.list(expired.id).stream().anyMatch(d -> "EXPIRED".equals(d.kind())));
    }

    @Test void missingPrimaryAndRepeatedClockDoNotMarkDeliveryAsAck() {
        jdbc.update("DELETE FROM ops_oncall_roster WHERE role='PRIMARY'");
        accept(report("urgent", "P0"), PROD);
        var before = active();
        assertTrue(before.route.gaps().contains("缺少主值班"));
        assertTrue(before.route.recipients().contains("backup"));
        clock.advance(300);
        watchdog.clocks();
        watchdog.clocks();
        assertEquals(2, active().version);
        assertTrue(active().responseOverdue);
        assertNull(active().acknowledgedAt);
        assertEquals("P0", active().currentSeverity);
        clock.advance(900);
        watchdog.clocks();
        assertEquals(3, active().version);
    }

    @Test void closedHighPriorityIncidentRetainsOnlyItsInboxPostmortemDeadline() {
        accept(report("incident", "P1"), PROD);
        var a = acknowledge(active(), "primary");
        var before = journal.snapshot(a);
        a.reviewDueAt = clock.instant().plusSeconds(120);
        PatrolDecisionService.finish(a, cn.aslight.workhub.model.ops.grading.PatrolAssessment.Status.CLOSED, clock.instant());
        tx.executeWithoutResult(t -> journal.save(a, before, PatrolJournal.Entry.system("confirm-test", "CONFIRM", "已核对"), null));
        clock.advance(121);
        watchdog.clocks();
        watchdog.clocks();
        var reminders = deliveries.list(a.id).stream().filter(r -> "POSTMORTEM_DUE".equals(r.kind())).toList();
        assertEquals(1, reminders.size());
        assertEquals("INBOX", reminders.getFirst().channel());
        assertEquals("primary", reminders.getFirst().target());
        var closed = journal.read(store.find(a.id));
        var written = act(closed, "primary", command(closed, "POSTMORTEM").put("evidence", "复盘编号-1"));
        assertFalse(written.active());
        assertNull(written.nextDueAt);
        assertEquals("CANCELLED", deliveries.lock(reminders.getFirst().id()).status());
    }

    @Test void compensationSkipsOldUnregisteredReportsAndContinuesAfterOneFailure() {
        jdbc.execute("CREATE TABLE pm_agent_run(id VARCHAR(36) PRIMARY KEY, status VARCHAR(32))");
        for (String run : new String[]{"bad", "ok", "history", "running"}) {
            jdbc.update("INSERT INTO pm_agent_run VALUES (?, ?)", run, "running".equals(run) ? "RUNNING" : "COMPLETED");
            if (!"history".equals(run)) store.enqueue(run, LocalDateTime.now(clock));
        }
        doThrow(new IllegalArgumentException("演练失败")).when(tickets).ingestReport("bad");
        watchdog.compensate();
        watchdog.compensate();
        verify(tickets).ingestReport("bad");
        verify(tickets).ingestReport("ok");
        verifyNoMoreInteractions(tickets);
        assertTrue(store.pending(LocalDateTime.now(clock), 100).isEmpty());
        clock.advance(60);
        assertEquals("bad", store.pending(LocalDateTime.now(clock), 100).getFirst());
    }
}
