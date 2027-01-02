package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.dao.ops.grading.PatrolAssessmentMapper;
import cn.aslight.workhub.model.ops.grading.PatrolAssessment;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PatrolDecisionIntegrationTest extends PatrolWorkflowFixture {
    @Test void gradedTicketsUseTheVerifiedIntroducerInsteadOfTheDutyOwner() {
        String sha = "a".repeat(40);
        when(reportRows.findIntroducer("source", "source", "f1", "disk")).thenReturn(
                "{\"repository\":\"disk-service\",\"commit\":\"" + sha + "\",\"authorName\":\"primary\"}");
        when(blame.commitAuthor(LINE, "disk-service", sha)).thenReturn(java.util.Optional.of(
                new cn.aslight.workhub.service.intake.RepositoryBlameService.CommitAuthor(sha, "author", "code@example.test", null, null)));
        when(users.findActiveUserIdentities()).thenReturn(List.of(
                new cn.aslight.workhub.model.system.UserIdentity("developer", "作者", "code@example.test")));
        assertTrue(accept(graded("source", "P1", "SEVERE"), PROD));
        var ticket = ticketMapper.findById(active().ticketId);
        assertEquals("developer", ticket.getDevOwner());
        assertTrue(ticket.getIntroducerJson().contains("VERIFIED"));
        assertEquals("disk-service", ticket.getRepoName());
        ticket.setDevOwner("manual");
        ticketMapper.updateWithVersion(ticket);
        clock.advance(10);
        accept(graded("second", "P1", "SEVERE"), PROD);
        assertEquals("manual", ticketMapper.findById(ticket.getId()).getDevOwner());
        verify(reportRows, never()).findIntroducer(eq("second"), any(), any(), any());
    }

    @org.junit.jupiter.api.RepeatedTest(4) void duplicateAndConcurrentUpgradeIsAtomic() throws Exception {
        assertTrue(accept(report("low", "P2"), PROD));
        var first = active();
        assertEquals("P2", first.currentSeverity);
        assertEquals(1L, first.version);
        assertEquals(0, count("ops_patrol_delivery"));
        clock.advance(1100);
        var report = graded("high", "P2", "CATASTROPHIC");
        var consume = prepareIntake(report, cn.aslight.workhub.model.agent.AgentConversationEntity.SCHEDULE, PROD);
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var one = pool.submit(() -> { gate.await(); return consume.get(); });
            var two = pool.submit(() -> { gate.await(); return consume.get(); });
            assertTrue(one.get(10, TimeUnit.SECONDS));
            assertTrue(two.get(10, TimeUnit.SECONDS));
        }
        var updated = active();
        assertEquals(2, updated.version);
        assertEquals(1, count("pm_iteration_ticket"));
        assertEquals(2, count("ops_patrol_assessment_event"));
        assertEquals("P0", updated.currentSeverity);
        assertEquals("P2", updated.initialSeverity);
        assertEquals("P0", updated.peakSeverity);
        assertTrue(updated.overdueOnUpgrade);
        assertEquals(first.detectedAt.plusSeconds(300), updated.timing.respondDueAt());
        assertEquals(3, deliveries.list(first.id).stream().filter(d -> "UPGRADE".equals(d.kind())).count());
        var ticket = ticketMapper.findById(first.ticketId);
        assertEquals(updated.id, ticket.getAssessmentId());
        assertEquals("P0", ticket.getSeverity());
        assertTrue(ticketMapper.listEscalationCandidates(LocalDateTime.now(clock), 50).isEmpty());
        accept(report("lower", "P2"), PROD);
        assertEquals("P0", active().currentSeverity);
        assertEquals(first.id, store.forReport("high").getFirst().assessmentId());
        assertEquals(3, store.history(first.id, Long.MAX_VALUE, 10).size());
    }

    @Test void onlyTheCorrectScopeCanJoinWithPerFindingEvidence() {
        var multi = graded("explicit", "P3", null);
        ((ObjectNode) multi.at("/findings/0/risk")).put("businessLineCode", LINE).put("environmentCode", "TEST");
        accept(multi, PROD, TEST);
        var improvement = journal.read(store.find(store.active(LINE, "TEST", "disk")));
        assertEquals(PatrolAssessment.Status.IMPROVEMENT, improvement.handlingStatus);
        assertTrue(deliveries.list(improvement.id).stream().noneMatch(d -> "WECOM".equals(d.channel())));
        accept(report("ambiguous", "P0"), PROD, TEST);
        assertEquals(2, count("ops_patrol_assessment"));
        assertNull(store.active(LINE, "PROD", "disk"));
        assertEquals(0, count("pm_iteration_ticket"));
        var filter = new PatrolAssessmentMapper.Filter(null, null, null, null, null, null, null, null, false, false,
                List.of(new PatrolAssessmentMapper.Scope(LINE, "TEST", true, true)), false, LocalDateTime.now(clock), null, List.of());
        assertEquals(1, store.count(filter));
        assertEquals(improvement.id, store.page(filter, 20, 0).getFirst().id());
        var forged = graded("escaped", "P0", "CATASTROPHIC");
        ((ObjectNode) forged.at("/findings/0/risk")).put("businessLineCode", LINE).put("environmentCode", "TEST");
        accept(forged, PROD);
        assertEquals(2, count("ops_patrol_assessment"));
        verify(agents).insertAudit(any(), eq("RUN"), eq("escaped"), eq("PATROL_ACTION_DENIED"), any(), any(), any());
    }

    @Test void missingRiskReferenceDoesNotBlockASecondValidFinding() {
        var report = graded("split", "P2", "CATASTROPHIC");
        var second = (ObjectNode) report.at("/findings/0").deepCopy();
        second.put("key", "f2").put("signature", "queue");
        ((tools.jackson.databind.node.ArrayNode) report.get("findings")).add(second);
        ((ObjectNode) report.at("/evidence/0")).put("targetKey", "f2");
        accept(report, PROD);
        assertTrue(active().needsVerification);
        assertNull(active().ticketId);
        var sibling = journal.read(store.find(store.active(LINE, "PROD", "queue")));
        assertEquals("P0", sibling.currentSeverity);
        assertNotNull(sibling.ticketId);
        assertEquals(1, count("pm_iteration_ticket"));
    }

    @Test void staleSignalCannotChangeTheBindingOrInvalidateTheCurrentReview() {
        accept(report("fresh", "P1"), PROD);
        var a = active();
        var old = new cn.aslight.workhub.model.ops.signal.SignalIncidentEntity();
        old.setId(77L);
        old.setBusinessLineCode(LINE);
        old.setEnvironmentCode("PROD");
        old.setFingerprint("disk");
        old.setFirstSeenAt(LocalDateTime.now(clock).minusDays(1));
        old.setLastSeenAt(LocalDateTime.now(clock).minusHours(2));
        tx.executeWithoutResult(t -> decisions.signal(old, "old-transition", true, clock.instant()));
        assertNull(active().incidentId);
        assertEquals(a.lastAnomalyAt, active().lastAnomalyAt);
        assertEquals(a.signalCount, active().signalCount);
        assertEquals("HISTORICAL", store.event("old-transition").action());
    }

    @Test void v3RequiresEveryScopeToBeLiveAndOffCannotCreateManagedWork() {
        var scopes = LINE + "/PROD";
        var one = new PatrolGradingSettings(PatrolGradingSettings.Mode.LIVE, scopes);
        assertTrue(one.useV3(List.of(PROD)));
        assertFalse(one.useV3(List.of()));
        assertFalse(one.useV3(List.of(PROD, TEST)));
        assertFalse(one.live(LINE, "PRODUCTION"));
        var empty = new PatrolGradingSettings(PatrolGradingSettings.Mode.LIVE, "");
        assertFalse(empty.useV3(List.of(PROD)));
        assertEquals(PatrolGradingSettings.Mode.OFF, empty.effectiveMode());
        assertThrows(IllegalArgumentException.class, () -> new PatrolGradingSettings(PatrolGradingSettings.Mode.LIVE, LINE + "/*"));
        for (var status : List.of(PatrolGradingSettings.Mode.OFF, PatrolGradingSettings.Mode.SHADOW, PatrolGradingSettings.Mode.PAUSED)) {
            assertFalse(new PatrolGradingSettings(status, scopes).useV3(List.of(PROD)));
        }
        mode(PatrolGradingSettings.Mode.OFF);
        assertFalse(accept(legacyReport("legacy", "P1"), PROD));
        assertTrue(accept(graded("blocked", "P3", null), PROD));
        assertEquals(0, count("ops_patrol_assessment"));
        assertEquals(0, count("ops_patrol_delivery"));
        assertEquals(0, count("pm_iteration_ticket"));
    }

    @Test void authorizationForTicketsAndAlertsIsIndependentAndShadowHasNoWrites() {
        mode(PatrolGradingSettings.Mode.SHADOW);
        assertFalse(accept(legacyReport("shadow", "P1"), PROD));
        assertEquals(0, count("ops_patrol_assessment"));
        assertEquals(0, count("ops_patrol_delivery"));
        assertEquals(0, count("pm_iteration_ticket"));
        mode(PatrolGradingSettings.Mode.LIVE);
        when(evidence.permits("denied", "f1", "TICKET")).thenReturn(false);
        accept(report("denied", "P0"), PROD);
        assertEquals(0, count("pm_iteration_ticket"));
        assertFalse(active().ticketAllowed);
        assertEquals(3, count("ops_patrol_delivery"));
        when(evidence.permits("silent", "f1", "ALERT")).thenReturn(false);
        accept(report("silent", "P0"), TEST);
        assertEquals(1, count("pm_iteration_ticket"));
        assertEquals(3, count("ops_patrol_delivery"));
    }

    @Test void recoveryRequiresFreshMatchingEvidenceAndDoesNotCloseAnIncident() {
        var stale = report("stale", "P1");
        ((ObjectNode) stale.at("/findings/0")).put("disposition", "RESOLVED");
        clock.advance(60);
        accept(report("open", "P1"), PROD);
        accept(stale, PROD);
        assertNull(active().resolvedAt);
        var missing = report("missing", "P1");
        ((ObjectNode) missing.at("/findings/0")).put("disposition", "RESOLVED").put("verificationStatus", "UNVERIFIED");
        accept(missing, PROD);
        assertNull(active().resolvedAt);
        assertEquals("P1", active().currentSeverity);
        clock.advance(60);
        var valid = report("restored", "P1");
        ((ObjectNode) valid.at("/findings/0")).put("disposition", "RESOLVED");
        accept(valid, PROD);
        assertEquals(clock.instant(), active().resolvedAt);
        assertTrue(active().active());
        assertEquals(0, deliveries.list(active().id).stream().filter(d -> "RECOVERY".equals(d.kind())).count());
    }

    @Test void failureToPersistDeliveryRollsBackTheEntireDecision() {
        jdbc.execute("ALTER TABLE ops_patrol_delivery ADD CONSTRAINT reject_test CHECK (channel <> 'WECOM')");
        assertThrows(RuntimeException.class, () -> accept(report("fault", "P0"), PROD));
        for (String table : List.of("ops_patrol_assessment", "ops_patrol_assessment_event", "pm_iteration_ticket",
                "pm_iteration_ticket_log", "ops_patrol_delivery")) assertEquals(0, count(table), table);
    }
}
