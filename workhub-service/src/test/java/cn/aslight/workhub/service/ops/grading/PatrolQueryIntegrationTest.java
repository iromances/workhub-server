package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.ops.grading.PatrolAssessment;
import cn.aslight.workhub.model.ops.signal.SignalIncidentEntity;
import cn.aslight.workhub.service.agent.FindingDecision;
import cn.aslight.workhub.service.ops.signal.SignalBinding;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PatrolQueryIntegrationTest extends PatrolWorkflowFixture {
    private PatrolQueryService queries;
    private PatrolReportDecisions committed;

    @BeforeEach void buildQueries() {
        queries = queryService();
        committed = new PatrolReportDecisions(store, journal, settings, access);
    }

    private PatrolQueryService.Page page(String user, String lane, boolean overdue) {
        return queries.page(new PatrolQueryService.Query(LINE, null, null, null, null, false, false, overdue,
                null, null, 1, 20, lane, null), user);
    }

    @Test void queueCardsAndLanesMatchWithRoleAndScopeCheckedForEveryTarget() {
        accept(report("urgent", "P0"), PROD);
        accept(graded("later", "P3", null), TEST);
        var all = page("primary", null, false);
        assertEquals(2L, all.total());
        assertEquals(2L, all.counts().unclaimed());
        assertEquals(1L, all.counts().immediate());
        assertEquals(1L, all.counts().unscheduled());
        assertEquals("P0", all.items().getFirst().currentSeverity());
        assertEquals(all.counts().immediate(), page("primary", "IMMEDIATE", false).total());
        assertEquals(all.counts().dueSoon(), page("primary", "DUE_SOON", false).total());
        assertEquals(all.counts().unscheduled(), page("primary", "UNSCHEDULED", false).total());
        var a = active();
        var detail = queries.detail(a.id, Long.MAX_VALUE, "primary");
        assertEquals("REPORT", detail.history().getFirst().action());
        assertTrue(detail.allowedActions().contains(PatrolAction.Code.ACK));
        assertTrue(queries.detail(a.id, 1, "primary").history().isEmpty());
        clock.advance(301);
        assertEquals(1L, page("primary", null, true).total());
        assertEquals(1L, page("primary", null, false).counts().overdue());
        when(permissions.permissionCodes((long) "backup".hashCode())).thenReturn(List.of("ops:system-alert:view"));
        assertEquals(1L, page("backup", null, false).total());
        assertEquals(404, assertThrows(PatrolException.class, () -> queries.detail(a.id, Long.MAX_VALUE, "backup")).status());
        assertTrue(committed.notes("urgent", "backup").isEmpty());
        assertEquals(0, page("visitor", null, false).total());
        assertThrows(IllegalArgumentException.class, () -> page("primary", "INVALID", false));
    }

    @Test void ticketShowsOnlyTheRulesThatSetTheEffectiveLevel() {
        var finding = graded("original", "P0", "SEVERE");
        var risk = (tools.jackson.databind.node.ObjectNode) finding.at("/findings/0/risk");
        risk.put("potentialImpact", "MODERATE").put("likelihood30d", "HIGH");
        accept(finding, PROD);
        var a = active();
        var ids = List.of(a.ticketId, a.ticketId);
        var row = queries.ticketSeverities(ids, "primary").getFirst();
        assertEquals("P1", row.severity());
        assertEquals(1, row.severityBasis().hits().size());
        assertEquals("A01", row.severityBasis().hits().getFirst().rule());
        assertTrue(row.severityBasis().hits().getFirst().basis().contains("严重"));
        assertNull(queries.ticketSeverities(ids, "visitor").getFirst().severityBasis());
        assertThrows(IllegalArgumentException.class, () -> queries.ticketSeverities(List.of(0L), "primary"));
        assertThrows(IllegalArgumentException.class, () -> queries.ticketSeverities(java.util.Collections.nCopies(101, 1L), "primary"));
        accept(graded("lower", "P2", "MODERATE"), PROD);
        var retained = queries.detail(a.id, Long.MAX_VALUE, "primary").severityBasis();
        assertEquals(row.severityBasis().hits(), retained.hits());
        assertEquals("P2", retained.latestSeverity());
        assertEquals("P1", retained.severity());
        accept(graded("raised", "P0", "CATASTROPHIC"), PROD);
        var upgraded = queries.ticketSeverities(ids, "primary").getFirst();
        assertEquals("P0", upgraded.severityBasis().hits().getFirst().severity());
        jdbc.update("UPDATE pm_iteration_ticket SET severity='P2' WHERE id=?", a.ticketId);
        assertNull(queries.ticketSeverities(ids, "primary").getFirst().severityBasis());
        jdbc.update("UPDATE pm_iteration_ticket SET assessment_id=NULL,problem_summary='历史触发条件' WHERE id=?", a.ticketId);
        var legacy = queries.ticketSeverities(ids, "primary").getFirst();
        assertNull(legacy.severityBasis());
        assertEquals("历史触发条件", legacy.problemSummary());
        when(permissions.permissionCodes((long) "backup".hashCode())).thenReturn(List.of("agent:signal-incident:view"));
        assertThrows(AccessDeniedException.class, () -> queries.ticketSeverities(ids, "backup"));
    }

    @Test void healthMetricsSeparateReceiptsTicketsAndScopedAssessments() {
        accept(report("urgent", "P0"), PROD);
        accept(graded("later", "P3", null), TEST);
        var a = active();
        jdbc.update("UPDATE pm_iteration_ticket SET severity='P2' WHERE id=?", a.ticketId);
        jdbc.update("UPDATE ops_patrol_delivery SET status='UNKNOWN' WHERE assessment_id=? AND channel='WECOM'", a.id);
        jdbc.update("UPDATE ops_patrol_delivery SET status='SENT', sent_at=? WHERE assessment_id=? AND target='primary'",
                LocalDateTime.now(clock).plusSeconds(15), a.id);
        clock.advance(301);
        var result = queries.metrics(LINE, null, "primary");
        assertEquals(2, result.size());
        var prod = queries.metrics(LINE, "PROD", "primary").getFirst();
        assertEquals(1, prod.active());
        assertEquals(1, prod.drift());
        assertEquals(1, prod.responseOverdue());
        assertEquals(1, prod.unknownReceipts());
        assertEquals(2, prod.undelivered());
        assertEquals(15.0, prod.firstAlertSeconds());
        assertEquals(1, page("primary", "UNDELIVERED", false).total(), "静默的 P3 不属于未送达");
        when(permissions.permissionCodes((long) "backup".hashCode())).thenReturn(List.of("ops:system-alert:view"));
        assertEquals(1, queries.metrics(LINE, null, "backup").size());
        assertTrue(queries.metrics(LINE, "PROD", "backup").isEmpty());
        assertTrue(queries.metrics(null, null, "visitor").isEmpty());
    }

    @Test void readOnlyReplayPreservesSuggestionAndUsesTheSameGradeAndTimingAsIntake() {
        var r = graded("sample", "P2", "CATASTROPHIC");
        accept(r, PROD);
        var body = json.createObjectNode().put("runId", "sample").put("findingKey", "f1");
        var preview = queries.preview(body, "primary");
        PatrolAssessment a = active();
        assertEquals(a.grade, preview.grade());
        assertEquals(a.timing, preview.timing());
        assertEquals(a.route, preview.route());
        var decision = committed.read("sample").get("f1");
        assertTrue(decision.urgent(PROD, r.at("/findings/0")));
        assertFalse(decision.urgent(TEST, r.at("/findings/0")));
        assertEquals("P2", r.at("/findings/0/severity").asText());
        assertEquals("P0", committed.notes("sample", "primary").getFirst().currentSeverity());
        assertThrows(PatrolException.class, () -> queries.preview(body.put("environmentCode", "TEST"), "primary"));
        var test = json.createObjectNode().put("businessLineCode", LINE).put("environmentCode", "PROD");
        test.set("risk", r.at("/findings/0/risk"));
        assertEquals("P0", queries.preview(test, "primary").grade().currentSeverity());
        assertThrows(AccessDeniedException.class, () -> queries.preview(test, "visitor"));
        assertEquals(1, count("ops_patrol_assessment_event"));
        assertEquals(1, count("pm_iteration_ticket"));
    }

    @Test void replayUsesOriginalSignalBindingAndCannotGuessAnEventFromItsSignature() {
        var observed = LocalDateTime.now(clock);
        var incident = new SignalIncidentEntity();
        incident.setBusinessLineCode(LINE);
        incident.setEnvironmentCode("PROD");
        incident.setId(27L);
        incident.setFingerprint("disk");
        incident.setActiveKey(0L);
        incident.setStatus("ACTIVE");
        when(incidents.lockById(27L)).thenReturn(incident);
        var target = new SignalBinding.Target(PROD, 27, "f1", "disk", observed.minusMinutes(18), observed, null);
        when(binding.targets(any())).thenReturn(Map.of("f1", target));
        acceptFrom(graded("bound", "P1", "SEVERE"), AgentConversationEntity.SIGNAL, PROD, TEST);
        var query = new PatrolQueryService.Query(null, null, null, null, null, false, true, false,
                null, null, 1, 100, null, List.of(27L));
        var item = queries.page(query, "primary").items().getFirst();
        assertEquals("A01", item.severityBasis().hits().getFirst().rule());
        assertEquals(item.severityBasis(), queries.ticketSeverities(List.of(item.ticketId()), "primary").getFirst().severityBasis());
        assertTrue(queries.page(query, "visitor").items().isEmpty());
        var a = active();
        when(binding.targets(any())).thenReturn(Map.of());
        var body = json.createObjectNode().put("runId", "bound").put("findingKey", "f1");
        var preview = queries.preview(body, "primary");
        assertEquals(a.timing, preview.timing());
        assertEquals(clock.instant().plusSeconds(12 * 60), preview.timing().respondDueAt());
        assertThrows(PatrolException.class, () -> queries.preview(body.put("environmentCode", "TEST"), "primary"));
        prepareIntake(graded("unbound", "P1", "SEVERE"), AgentConversationEntity.SIGNAL, PROD);
        var missing = json.createObjectNode().put("runId", "unbound").put("findingKey", "f1");
        assertThrows(PatrolException.class, () -> queries.preview(missing, "primary"));
        assertEquals(1, count("ops_patrol_assessment_event"));
    }

    @Test void replayOfIncompleteEvidenceIsPendingAndVerifiedRecoveryDoesNotReissueTheAlert() {
        var r = graded("missing-ref", "P2", "CATASTROPHIC");
        ((tools.jackson.databind.node.ObjectNode) r.at("/evidence/0")).put("key", "not-e1");
        accept(r, PROD);
        var body = json.createObjectNode().put("runId", "missing-ref").put("findingKey", "f1");
        var preview = queries.preview(body, "primary");
        assertEquals(active().grade, preview.grade());
        assertNull(preview.grade().currentSeverity());
        assertFalse(preview.grade().missingFacts().isEmpty());
        var restored = report("restored", "P0");
        ((tools.jackson.databind.node.ObjectNode) restored.at("/findings/0")).put("disposition", "RESOLVED");
        prepareIntake(restored, AgentConversationEntity.SCHEDULE, PROD);
        var recovery = queries.preview(body.put("runId", "restored"), "primary");
        assertNull(recovery.grade().currentSeverity());
        assertNull(recovery.grade().alertSeverity());
        assertEquals(0, count("pm_iteration_ticket"));
    }

    @Test void matchingSignatureWithoutBatchBindingIsNotASettledSignal() {
        var r = graded("solo", "P3", null);
        accept(r, PROD);
        var target = new SignalBinding.Target(PROD, 100, "f1", "disk", LocalDateTime.now(clock), null, null);
        var raw = target.classify(r, r.at("/findings/0"), LocalDateTime.now(clock));
        assertEquals(FindingDecision.Outcome.OPEN, raw.outcome());
        var committedDecision = committed.read("solo").get("f1");
        assertEquals(FindingDecision.Outcome.UNVERIFIED, committedDecision.confirm(target, raw).outcome());
    }

    @Test void pausePreservesWorkAndAcknowledgementWithoutAutoActions() {
        mode(PatrolGradingSettings.Mode.PAUSED);
        accept(report("hold", "P0"), PROD);
        var a = active();
        assertTrue(a.needsVerification);
        assertNull(a.ticketId);
        assertNull(a.currentSeverity);
        var ack = acknowledge(a, "primary");
        assertNotNull(ack.acknowledgedAt);
        assertEquals("primary", ack.owner);
        var actions = actionPolicy.allowed(ack, access.viewer("primary"));
        assertFalse(actions.contains(PatrolAction.Code.RECHECK));
        assertFalse(actions.contains(PatrolAction.Code.CONVERT));
        assertEquals(0, count("ops_patrol_delivery"));
        assertEquals(0, count("pm_iteration_ticket"));
    }
}
