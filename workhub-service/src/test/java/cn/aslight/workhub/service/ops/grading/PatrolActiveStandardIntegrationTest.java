package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.model.ops.PatrolSeverityStandard;
import cn.aslight.workhub.model.ops.grading.PatrolGrade;
import cn.aslight.workhub.model.ops.grading.PatrolRisk.Impact;
import cn.aslight.workhub.service.agent.AgentReportContract;
import cn.aslight.workhub.service.ops.PatrolConfigAudit;
import cn.aslight.workhub.service.ops.PatrolSeverityStandardService;
import cn.aslight.workhub.service.ticket.IterationTicketService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** 使用真实迁移、标准存储、事务、受理和试算验证保存即生效。所有渠道均为隔离数据。 */
class PatrolActiveStandardIntegrationTest extends PatrolWorkflowFixture {
    private PatrolSeverityStandard save(Consumer<ObjectNode> edit) {
        var doc = (ObjectNode) json.valueToTree(standards.current());
        edit.accept((ObjectNode) doc.path("content"));
        var request = json.treeToValue(doc, PatrolSeverityStandard.class);
        return tx.execute(t -> standards.save(request, "reviewer"));
    }

    private ObjectNode claim(String id, int revision, String rule) {
        var report = report(id, "UNASSESSED");
        var risk = ((ObjectNode) report.at("/findings/0")).putObject("risk");
        risk.put("standardRevision", revision).put("nature", "FAULT").putArray("evidenceKeys").add("e1");
        risk.putArray("ruleEvidence").addObject().put("ruleId", rule).put("evidenceKey", "e1")
                .put("reason", "核对当批调度和业务结果，已排除预期停跑");
        return report;
    }

    private PatrolGrade preview(ObjectNode sample) {
        var input = json.createObjectNode().put("businessLineCode", LINE).put("environmentCode", "PROD")
                .put("suggestedSeverity", sample.at("/findings/0/severity").asText());
        input.set("risk", sample.at("/findings/0/risk"));
        return queryService().preview(input, "primary").grade();
    }

    @Test void latestVersionDrivesIntakePreviewEventsAndAnotherReaderWithoutRestart() {
        var other = new PatrolGradingService(new PatrolSeverityStandardService(standardMapper, mock(PatrolConfigAudit.class), json));
        var sample = graded("real", "P2", "MODERATE");
        var risk = AgentReportContract.risk(sample.at("/findings/0/risk"));
        var input = new PatrolGradingService.Input(3, "P2", true, risk, risk.evidenceKeys(), null, null);
        assertEquals("V2", other.grade(input, clock.instant()).ruleVersion());
        assertEquals("P2", preview(sample).currentSeverity());
        var updated = save(c -> ((ObjectNode) c.at("/automatic/impacts/MODERATE")).put("actual", "P1-02"));
        assertEquals(3, updated.revision());
        var expected = preview(sample);
        assertEquals(expected, other.grade(input, clock.instant()));
        assertEquals("P1", expected.currentSeverity());
        assertEquals("P1-02", expected.matchedRules().getFirst().rule());
        assertTrue(accept(sample, PROD));
        assertEquals(expected, active().grade);
        assertEquals("V3", store.forReport("real").getFirst().ruleVersion());
        var ticket = active().ticketId;
        assertEquals("P1", ticketMapper.findById(ticket).getSeverity());
        assertEquals(0, count("ops_patrol_delivery"));
        save(c -> ((ObjectNode) c.at("/automatic/impacts/MODERATE")).put("actual", "P0-01"));
        assertEquals("P1", ticketMapper.findById(ticket).getSeverity());
        assertEquals("V3", queryService().detail(active().id, Long.MAX_VALUE, "primary").severityBasis().ruleVersion());
        assertEquals(0, count("ops_patrol_delivery"));
        var next = graded("next", "P2", "MODERATE");
        accept(next, PROD);
        assertEquals("P0", active().currentSeverity);
        assertEquals("V4", active().grade.ruleVersion());
        assertEquals(3, count("ops_patrol_delivery"));
        assertEquals("V3", store.forReport("real").getFirst().ruleVersion());
    }

    @Test void editedClauseRequiresFreshEvidenceAndNeverFallsBackToTitleOrOldSuggestion() {
        var before = claim("original", 2, "P0-04");
        assertEquals("P0", preview(before).currentSeverity());
        var next = save(c -> ((ObjectNode) c.at("/levels/0/rules/3")).put("title", "核实当批关键出账作业异常"));
        assertTrue(standards.guide().contains("核实当批关键出账作业异常"));
        assertNull(preview(before).currentSeverity());
        accept(before, PROD);
        assertNull(active().currentSeverity);
        assertTrue(active().needsVerification);
        assertNull(active().ticketId);
        assertEquals(0, count("ops_patrol_delivery"));
        var fresh = claim("confirmed", next.revision(), "P0-04");
        ((ArrayNode) fresh.at("/findings/0/risk/ruleEvidence")).addObject()
                .put("ruleId", "P2-01").put("evidenceKey", "e1").put("reason", "同时核实关联的辅助任务");
        var expected = preview(fresh);
        assertEquals(2, expected.matchedRules().size());
        assertTrue(expected.reason().contains("核实当批关键出账作业异常"));
        accept(fresh, PROD);
        assertEquals(expected, active().grade);
        assertEquals("P0", active().currentSeverity);
        assertEquals(3, count("ops_patrol_delivery"));
    }

    @Test void staleReportAfterRecoveryDoesNotRestartP0NotificationsOrChangeHistory() {
        accept(claim("first", 2, "P0-04"), PROD);
        assertEquals("P0", active().currentSeverity);
        assertEquals(3, count("ops_patrol_delivery"));
        clock.advance(60);
        var restored = report("restored", "P0");
        ((ObjectNode) restored.at("/findings/0")).put("disposition", "RESOLVED");
        accept(restored, PROD);
        assertNotNull(active().resolvedAt);
        save(c -> ((ObjectNode) c.at("/levels/0/rules/3")).put("enabled", false));
        clock.advance(60);
        accept(claim("outdated", 2, "P0-04"), PROD);
        var pending = active();
        assertEquals("V3", pending.grade.ruleVersion());
        assertTrue(pending.needsVerification);
        assertNull(pending.grade.currentSeverity());
        assertEquals("P0", pending.currentSeverity);
        assertEquals("V2", queryService().detail(pending.id, Long.MAX_VALUE, "primary").severityBasis().ruleVersion());
        assertEquals("UNVERIFIED", pending.verificationStatus);
        assertNotNull(pending.resolvedAt);
        assertFalse(PatrolJournal.eligible(pending));
        clock.advance(3601);
        runClocks();
        assertEquals(3, count("ops_patrol_delivery"));
    }

    @Test void verifiedSupplementUsesTheSameNewVersionAsPreviewWithoutReplayingTheReport() {
        accept(legacyReport("initial-pending", "P2"), PROD);
        var initial = active();
        assertNull(initial.currentSeverity);
        var version = save(c -> ((ObjectNode) c.at("/automatic/impacts/MODERATE")).put("actual", "P1-02"));
        var risk = graded("evidence", "P2", "MODERATE").at("/findings/0/risk");
        var command = command(initial, "VERIFY").put("observedAt", clock.instant().toString()).put("reason", "已核对生产影响");
        command.putArray("evidenceRefs").add("e1");
        command.set("risk", risk);
        var sample = json.createObjectNode().put("assessmentId", initial.id);
        sample.set("risk", risk);
        var expected = queryService().preview(sample, "primary");
        var verified = act(initial, "primary", command);
        assertEquals(version.version(), verified.grade.ruleVersion());
        assertEquals(expected.grade(), verified.grade);
        assertEquals("P1", verified.currentSeverity);
        assertEquals("P1", ticketMapper.findById(verified.ticketId).getSeverity());
        assertEquals(0, count("ops_patrol_delivery"));
    }

    @Test void supplementWithSupersededClauseCannotWriteTheAssessmentOrTicket() {
        accept(legacyReport("initial", "P2"), PROD);
        var initial = active();
        var old = claim("stale-supplement", 2, "P0-04");
        var command = command(initial, "VERIFY").put("observedAt", clock.instant().toString()).put("reason", "已核实出账任务");
        command.putArray("evidenceRefs").add("e1");
        command.set("risk", old.at("/findings/0/risk"));
        save(c -> ((ObjectNode) c.at("/levels/0/rules/3")).put("exclusion", "已批准的停跑除外"));
        var conflict = assertThrows(PatrolException.class, () -> act(initial, "primary", command));
        assertEquals(409, conflict.status());
        assertTrue(conflict.getMessage().contains("V3"));
        assertEquals(initial.version, active().version);
        assertNull(active().ticketId);
        assertEquals(0, count("ops_patrol_delivery"));
        command.set("risk", claim("checked-again", 3, "P0-04").at("/findings/0/risk"));
        assertEquals("P0", act(initial, "primary", command).currentSeverity);
        assertEquals("V3", active().grade.ruleVersion());
    }

    @Test void disabledOrUnknownRuleCannotCreateATicketEvenWithGenericCatastrophicClaim() {
        save(c -> ((ObjectNode) c.at("/levels/0/rules/3")).put("enabled", false));
        for (var rule : List.of("P0-04", "P0-99")) {
            var sample = claim(rule, 3, rule);
            ((ObjectNode) sample.at("/findings/0")).put("title", "关键 XXL-JOB 任务异常").put("severity", "P0");
            ((ObjectNode) sample.at("/findings/0/risk")).put("actualImpact", "CATASTROPHIC");
            assertNull(preview(sample).currentSeverity());
            assertTrue(accept(sample, PROD));
            assertNull(active().currentSeverity);
            assertTrue(active().needsVerification);
        }
        assertEquals(0, count("pm_iteration_ticket"));
        assertEquals(0, count("ops_patrol_delivery"));
    }

    @Test void newRuleWorksWithoutChangingJavaAndUnverifiedOrMisboundClaimsAreRejected() {
        save(c -> ((ArrayNode) c.at("/levels/1/rules")).addObject()
                .put("id", "P1-11").put("title", "新增核实情形").put("basis", "回查业务结果").put("enabled", true));
        var bad = claim("bad-reference", 3, "P1-11");
        ((ObjectNode) bad.at("/findings/0/risk/ruleEvidence/0")).put("evidenceKey", "another-finding");
        assertThrows(IllegalArgumentException.class, () -> preview(bad));
        var unverified = claim("pending", 3, "P1-11");
        ((ObjectNode) unverified.at("/findings/0")).put("verificationStatus", "UNVERIFIED");
        accept(unverified, PROD);
        assertNull(active().currentSeverity);
        var confirmed = claim("good", 3, "P1-11");
        assertEquals("P1", preview(confirmed).currentSeverity());
        accept(confirmed, PROD);
        assertEquals("P1-11", active().grade.matchedRules().getFirst().rule());
        assertEquals("P1", active().currentSeverity);
        assertEquals(0, count("ops_patrol_delivery"));
    }

    @Test void savedWindowAndProbabilityTakeEffectIncludingScheduledReassessment() {
        var timed = graded("capacity", "P2", "MODERATE");
        var risk = ((ObjectNode) timed.at("/findings/0")).putObject("risk");
        risk.put("nature", "RISK").put("potentialImpact", "CATASTROPHIC")
                .put("failureAt", clock.instant().plusSeconds(3601).toString())
                .put("actionMinutes", 0).put("validationMinutes", 0).put("bufferMinutes", 0)
                .putArray("evidenceKeys").add("e1");
        assertEquals("P1", preview(timed).currentSeverity());
        save(c -> ((ObjectNode) c.path("automatic")).put("windowMinutes", 60));
        assertEquals("P2", preview(timed).currentSeverity());
        var guide = json.readTree(standards.guide());
        assertTrue(guide.at("/content/levels/1/time").asText().contains("60 分钟"));
        assertFalse(standards.guide().contains("24 小时"));
        assertEquals(standards.current().content().levels().get(1).time(), guide.at("/content/levels/1/time").asText());
        accept(timed, PROD);
        assertEquals(clock.instant().plusSeconds(1), active().nextEvaluateAt);
        save(c -> {
            ((ObjectNode) c.at("/automatic/impacts/CATASTROPHIC")).put("soon", "P0-15");
            ((ObjectNode) c.at("/automatic/impacts/MODERATE/likelihood")).put("HIGH", "P1-10");
        });
        var newGuide = json.readTree(standards.guide());
        assertTrue(newGuide.at("/content/levels/0/time").asText().contains("60 分钟"));
        assertTrue(newGuide.at("/content/levels/1/likelihood").asText().contains("中等影响，概率为高"));
        clock.advance(1);
        runClocks();
        assertEquals("V4", active().grade.ruleVersion());
        assertEquals("P0", active().currentSeverity);
        var probability = report("chance", "P2");
        ((ObjectNode) probability.at("/findings/0")).putObject("risk").put("potentialImpact", "MODERATE")
                .put("likelihood30d", "HIGH").putArray("evidenceKeys").add("e1");
        assertEquals("P1", preview(probability).currentSeverity());
    }

    private void runClocks() {
        var watchdog = new PatrolWatchdog(settings, gates, store, journal, evaluation, decisions, projection,
                mock(PatrolDeliveryService.class), rechecks, mock(IterationTicketService.class), manager);
        ReflectionTestUtils.setField(watchdog, "clock", clock);
        watchdog.clocks();
    }

    @Test void disabledMappingAndInvalidEditsDoNotFallBackToTheOldMatrix() {
        save(c -> ((ObjectNode) c.at("/levels/0/rules/0")).put("enabled", false));
        assertEquals("VERIFY", json.readTree(standards.guide()).at("/content/automatic/impacts/CATASTROPHIC/actual").asText());
        assertNull(preview(report("inactive", "P0")).currentSeverity());
        for (var value : List.of(0, 1.5, 525601)) {
            assertThrows(IllegalArgumentException.class, () -> save(c ->
                    ((ObjectNode) c.at("/automatic")).put("windowMinutes", value.doubleValue())));
        }
        assertThrows(IllegalArgumentException.class, () -> save(c -> ((ObjectNode) c.at("/automatic/facts")).remove("FUND_LOSS")));
        assertThrows(IllegalArgumentException.class, () -> save(c -> ((ObjectNode) c.at("/automatic")).put("imminent", "P0-98")));
        assertEquals(3, standards.current().revision());
        save(c -> {
            c.remove("automatic");
            c.put("guidance", "先核实证据，再判级");
        });
        assertEquals("P0-01", standards.current().content().automatic().impacts()
                .get(Impact.CATASTROPHIC).actual());
        assertNull(preview(report("still-inactive", "P0")).currentSeverity());
    }

    @Test void aDirectClaimCannotReplaceTrustedFactsOrRawMeasurements() {
        for (String id : List.of("P0-02", "P0-06", "P0-15", "P1-10", "P2-07")) {
            var sample = claim("direct-" + id, 2, id);
            var grade = preview(sample);
            assertNull(grade.currentSeverity());
            assertTrue(grade.reason().contains("结构化事实"));
            accept(sample, PROD);
            assertNull(active().currentSeverity);
        }
        var forged = claim("untrusted", 2, "P0-04");
        ((ObjectNode) forged.at("/findings/0/risk")).putArray("forcedFacts").addObject()
                .put("code", "SENSITIVE_LEAK").put("evidenceKey", "e1");
        accept(forged, PROD);
        assertNull(active().currentSeverity);
        assertEquals(0, count("pm_iteration_ticket"));
        assertEquals(0, count("ops_patrol_delivery"));
        assertEquals("P0", preview(claim("single-debit", 2, "P0-03")).currentSeverity());
    }

    @Test void legacySuggestionsAreNotProofInAManagedScope() {
        accept(legacyReport("unbound", "P0"), PROD);
        assertNull(active().currentSeverity);
        assertTrue(active().grade.requiresReview());
        assertEquals(0, count("pm_iteration_ticket"));
        assertEquals(0, count("ops_patrol_delivery"));
    }
}
