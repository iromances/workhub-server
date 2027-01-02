package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.model.ops.NotifyPolicyEntity;
import cn.aslight.workhub.model.ops.grading.PatrolGrade;
import cn.aslight.workhub.model.ops.grading.PatrolRisk;
import cn.aslight.workhub.model.ops.grading.PatrolRisk.*;
import cn.aslight.workhub.service.intake.ChinaWorkdayCalendar;
import cn.aslight.workhub.service.ops.PatrolClosedLoopTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class PatrolGradingServiceTest extends PatrolClosedLoopTestBase {
    private static final Instant NOW = Instant.parse("2026-12-22T01:00:00Z");
    private static final List<String> REFS = List.of("capacity01", "runbook02");
    private PatrolGradingService service;

    @BeforeEach void install() throws Exception {
        service = new PatrolGradingService(installStandards());
    }
    private final PatrolClockService clocks = new PatrolClockService(new ChinaWorkdayCalendar());

    private PatrolGrade grade(PatrolRisk risk) {
        return service.grade(new PatrolGradingService.Input(3, "UNASSESSED", true, risk, REFS, Set.of(), null), NOW);
    }

    private PatrolRisk timed(Impact impact, long wait) {
        return new PatrolRisk("DEMO", "PROD", Nature.RISK, null, impact, null, Protection.NONE,
                NOW.plusSeconds(wait + 2400), null, 25, 10, 5, null, null, null, null, REFS, null);
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0, 1, 86399, 86400, 86401})
    void t01ComparesSecondsAndSetsNextBoundary(long wait) {
        String row = wait <= 0 ? "0122" : wait <= 86400 ? "1122" : "2223";
        for (var impact : Impact.values()) {
            var grade = grade(timed(impact, wait));
            assertEquals("P" + row.charAt(impact.ordinal()), grade.currentSeverity());
            assertEquals(wait, grade.waitSeconds());
            assertEquals(NOW.plusSeconds(wait), grade.latestStartAt());
            assertEquals(wait <= 0, grade.immediate());
            assertEquals(wait <= 0 ? null : NOW.plusSeconds(wait > 86400 ? wait - 86400 : wait), grade.nextEvaluateAt());
        }
    }

    @ParameterizedTest
    @EnumSource(Impact.class)
    void m01RequiresIndependentImminenceAndVerifiedProtection(Impact impact) {
        String row = List.of("1112", "1122", "2223", "2333").get(impact.ordinal());
        for (var likelihood : Likelihood.values()) {
            var risk = matrix(impact, likelihood, Protection.VERIFIED, null);
            assertEquals("P" + row.charAt(likelihood.ordinal()), grade(risk).currentSeverity());
        }
        assertNull(grade(matrix(impact, Likelihood.LOW, Protection.PENDING, null)).currentSeverity());
        String expected = impact == Impact.CATASTROPHIC ? "P0" : "P" + row.charAt(0);
        assertEquals(expected, grade(matrix(impact, Likelihood.EXTREME, Protection.FAILED, "runbook02")).currentSeverity());
    }

    private PatrolRisk matrix(Impact impact, Likelihood likelihood, Protection protection, String imminent) {
        return new PatrolRisk(null, null, Nature.RISK, null, impact, likelihood, protection, null, null,
                null, null, null, null, null, null, imminent, REFS, null);
    }

    @ParameterizedTest
    @EnumSource(Fact.class)
    void forcedFactsAreTrustedOnlyByTheServer(Fact fact) {
        var risk = new PatrolRisk(null, null, Nature.RISK, null, null, null, null, null, null,
                null, null, null, null, null, List.of(new ForcedFact(fact, REFS.getFirst())), null, REFS, null);
        assertNull(grade(risk).currentSeverity());
        var result = service.grade(new PatrolGradingService.Input(3, "P3", true, risk, REFS, Set.of(fact), null), NOW);
        String rule = switch (fact) {
            case CORE_OUTAGE_NO_ALTERNATIVE -> "P0-02";
            case REPEATED_DEBIT_ONGOING -> "P0-03";
            case IRREVERSIBLE_DATA_LOSS -> "P0-05";
            case LARGE_LEAK_ONGOING, SENSITIVE_LEAK -> "P0-06";
            case FUND_LOSS -> "FORCED";
            case ACCOUNTING_ERROR -> "P1-04";
            case REDUNDANCY_LOST, RECOVERY_POINT_EXCEEDED -> "P1-07";
        };
        assertEquals(rule.startsWith("P0") ? "P0" : "P1", result.currentSeverity());
        assertEquals(rule, result.matchedRules().getFirst().rule());
        assertEquals("P3", result.suggestedSeverity());
    }

    @ParameterizedTest
    @EnumSource(Impact.class)
    void actualLossSurvivesInsufficientForecast(Impact impact) {
        var risk = new PatrolRisk(null, null, Nature.FAULT, impact, Impact.SEVERE, null, Protection.NONE,
                null, null, null, null, null, null, NOW, null, null, REFS, null);
        var result = grade(risk);
        assertEquals("P" + impact.ordinal(), result.currentSeverity());
        assertFalse(result.missingFacts().isEmpty());
        var combined = new PatrolRisk(null, null, Nature.FAULT, impact, Impact.CATASTROPHIC, null, Protection.NONE,
                NOW, null, 25, 10, 5, null, NOW, null, null, REFS, null);
        assertEquals("P0", grade(combined).currentSeverity());
        assertEquals(2, grade(combined).matchedRules().size());
    }

    private PatrolRisk disk(long net, int window) {
        var sample = new Capacity(BigDecimal.valueOf(120), BigDecimal.valueOf(net), "GB", window, NOW);
        return new PatrolRisk(null, null, Nature.RISK, null, Impact.CATASTROPHIC, null, null,
                null, sample, 25, 10, 5, NOW.plusSeconds(600), null, null, null, REFS, null);
    }

    @Test void threeDiskExamplesAndNonPositiveGrowth() {
        var urgent = grade(disk(6, 60));
        assertEquals("P0", urgent.currentSeverity());
        assertEquals(-1200, urgent.waitSeconds());
        var today = grade(disk(20, 3600));
        assertEquals("P1", today.currentSeverity());
        assertEquals(19200, today.waitSeconds());
        assertEquals(Instant.parse("2026-12-22T06:20:00Z"), today.latestStartAt());
        assertEquals(NOW.plusSeconds(600), today.nextEvaluateAt());
        assertEquals("P2", grade(disk(8, 86400)).currentSeverity());
        assertNull(grade(disk(0, 60)).currentSeverity());
        assertNull(grade(disk(-1, 60)).currentSeverity());
        var expired = service.grade(new PatrolGradingService.Input(3, "P1", true, disk(6, 60), REFS, Set.of(), null),
                NOW.plusSeconds(600));
        assertNull(expired.currentSeverity());
        assertEquals("P1", expired.alertSeverity());
        assertTrue(expired.reason().contains("过期"));
    }

    @Test void improvementNormalLegacyAndUnverifiedAreSeparate() {
        var simple = new PatrolRisk(null, null, Nature.IMPROVEMENT, null, null, null, null,
                null, null, null, null, null, null, null, null, null, REFS, null);
        var review = service.grade(new PatrolGradingService.Input(3, "P1", true, simple, REFS, Set.of(), null), NOW);
        assertEquals("P3", review.currentSeverity());
        assertEquals("P1", review.alertSeverity());
        assertTrue(review.requiresReview());
        var normal = new PatrolRisk(null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null, null, REFS,
                new NormalObservation(true, true, "只读归档盘", NOW.minusSeconds(3600), NOW));
        assertTrue(grade(normal).observation());
        assertNull(grade(normal).currentSeverity());
        var unverified = service.grade(new PatrolGradingService.Input(3, "P0", false, simple, REFS, Set.of(), null), NOW);
        assertNull(unverified.currentSeverity());
        assertEquals("P0", unverified.alertSeverity());
        var legacy = service.grade(new PatrolGradingService.Input(2, "P2", true, null, REFS, Set.of(), null), NOW);
        assertNull(legacy.currentSeverity());
        assertTrue(legacy.reason().contains("旧版"));
        assertNull(service.grade(new PatrolGradingService.Input(2, "UNASSESSED", true, null, REFS, Set.of(), null), NOW).currentSeverity());
        assertFalse(PatrolGrade.higher("UNASSESSED", "P3"));
    }

    @Test void clocksKeepStricterOriginalAndSeparateTargets() {
        var p1 = clocks.targets("P1", NOW, NOW.plusSeconds(19200), null, null, null);
        assertEquals(NOW.plusSeconds(1800), p1.respondDueAt());
        assertEquals(NOW.plusSeconds(3600), p1.progressDueAt());
        assertEquals(NOW.plusSeconds(86400), p1.controlDueAt());
        assertNull(p1.fixDueAt());
        var policy = new NotifyPolicyEntity();
        policy.setResolveMinutes(90);
        policy.setRespondMinutes(3);
        var p0 = clocks.targets("P0", NOW, NOW.minusSeconds(1200), null, policy, p1);
        assertEquals(NOW.minusSeconds(1200), p0.respondDueAt());
        assertEquals(NOW.plusSeconds(900), p0.progressDueAt());
        assertEquals(NOW.plusSeconds(5400), p0.fixDueAt());
        assertEquals(p1.controlDueAt(), p0.controlDueAt());
        var later = clocks.targets("P1", NOW, null, null, null, p0);
        assertEquals(p0.respondDueAt(), later.respondDueAt());
        assertEquals(p0.fixDueAt(), later.fixDueAt());
        assertEquals(NOW.plusSeconds(1020), p0.progress(NOW.plusSeconds(120), null).progressDueAt());
    }

    @Test void workdaysRespectHolidaysWeekendShiftsAndMissingYears() {
        var policy = new NotifyPolicyEntity();
        policy.setCalendarVersion("CN-2026");
        Instant friday = Instant.parse("2026-02-13T09:00:00Z");
        var p2 = clocks.targets("P2", friday, null, null, policy, null);
        assertEquals(Instant.parse("2026-02-14T09:00:00Z"), p2.respondDueAt());
        assertEquals(Instant.parse("2026-02-20T09:00:00Z"), p2.submitDueAt());
        assertFalse(p2.calendarMissing());
        var p3 = clocks.targets("P3", friday, null, null, policy, null);
        assertEquals(Instant.parse("2026-02-25T09:00:00Z"), p3.respondDueAt());
        assertEquals(friday.plusSeconds(30 * 86400), p3.planDueAt());
        assertTrue(clocks.targets("P3", Instant.parse("2026-12-30T06:00:00Z"), null, null, policy, null).calendarMissing());
        assertTrue(clocks.targets("P2", friday, null, null, null, null).calendarMissing());
    }
}
