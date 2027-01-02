package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.model.ops.grading.PatrolGrade;
import cn.aslight.workhub.model.ops.grading.PatrolRisk.Impact;
import cn.aslight.workhub.model.ops.grading.PatrolRisk.Likelihood;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 按 v1.17 §7.1 单独构造输入。在冻结时钟、同范围、同策略下比较试算、回放及事务提交的完整快照。 */
class PatrolParityIntegrationTest extends PatrolWorkflowFixture {
    private PatrolQueryService queries;

    @BeforeEach void queries() {
        queries = queryService();
    }

    private ObjectNode risk() {
        var risk = json.createObjectNode().put("nature", "RISK");
        risk.putArray("evidenceKeys").add("e1");
        return risk;
    }

    private ObjectNode durations() {
        return risk().put("actionMinutes", 25).put("validationMinutes", 10).put("bufferMinutes", 5);
    }

    private PatrolGrade compare(String id, ObjectNode risk, String expected) {
        var sample = report(id, "UNASSESSED").put("schemaVersion", 3).put("storedAt", clock.instant().toString());
        ((ObjectNode) sample.at("/findings/0")).put("signature", id).set("risk", risk);
        if (risk.has("imminentEvidenceKey")) {
            ((ArrayNode) sample.get("evidence")).add(((ObjectNode) sample.at("/evidence/0")).deepCopy().put("key", "e2"));
        }
        var body = json.createObjectNode().put("businessLineCode", LINE).put("environmentCode", "PROD");
        body.set("risk", risk);
        int events = count("ops_patrol_assessment_event");
        var preview = queries.preview(body, "primary");
        assertEquals(expected, preview.grade().currentSeverity(), id);
        assertEquals(events, count("ops_patrol_assessment_event"));
        assertTrue(accept(sample, PROD));
        var state = journal.read(store.forReport(id).getFirst().stateJson());
        var replay = queries.preview(json.createObjectNode().put("runId", id).put("findingKey", "f1"), "primary");
        assertEquals(preview, replay, id);
        assertEquals(preview.grade(), state.grade, id);
        assertEquals(preview.timing(), state.timing, id);
        assertEquals(preview.route(), state.route, id);
        assertEquals(events + 1, count("ops_patrol_assessment_event"));
        return state.grade;
    }

    @Test void timeWindowAndImpactBoundaries() {
        for (long wait : new long[]{-1, 0, 1, 86399, 86400, 86401}) {
            String row = wait <= 0 ? "0122" : wait <= 86400 ? "1122" : "2223";
            for (var impact : Impact.values()) {
                var r = durations().put("potentialImpact", impact.name())
                        .put("failureAt", clock.instant().plusSeconds(2400 + wait).toString());
                var grade = compare("time-" + wait + "-" + impact, r, "P" + row.charAt(impact.ordinal()));
                assertEquals(wait, grade.waitSeconds());
                assertEquals(List.of("P0-15", "P1-10", "P2-07", "T01").get(row.charAt(impact.ordinal()) - '0'),
                        grade.matchedRules().getFirst().rule());
            }
        }
    }

    @Test void everyProbabilityCellAndIndependentImminence() {
        for (var impact : Impact.values()) {
            String row = List.of("1112", "1122", "2223", "2333").get(impact.ordinal());
            for (var likelihood : Likelihood.values()) {
                var r = risk().put("potentialImpact", impact.name()).put("protection", "VERIFIED")
                        .put("likelihood30d", likelihood.name());
                var grade = compare("matrix-" + impact + "-" + likelihood, r, "P" + row.charAt(likelihood.ordinal()));
                assertEquals(List.of("P1-10", "P2-07", "M01").get(row.charAt(likelihood.ordinal()) - '1'),
                        grade.matchedRules().getFirst().rule());
            }
        }
        var imminent = risk().put("potentialImpact", "CATASTROPHIC").put("likelihood30d", "EXTREME")
                .put("imminentEvidenceKey", "e2");
        ((ArrayNode) imminent.get("evidenceKeys")).add("e2");
        compare("imminent", imminent, "P0");
        compare("uncertain", risk().put("potentialImpact", "CATASTROPHIC").put("likelihood30d", "LOW")
                .put("protection", "PENDING"), null);
    }

    @Test void capacityGrowthAndNormalObservation() {
        int[] growth = {6, 20, 8};
        int[] window = {60, 3600, 86400};
        for (int index = 0; index < growth.length; index++) {
            var r = durations().put("potentialImpact", "CATASTROPHIC")
                    .put("validUntil", clock.instant().plusSeconds(3600).toString());
            r.putObject("capacity").put("remaining", 120).put("unit", "GB").put("netGrowth", growth[index])
                    .put("windowSeconds", window[index]).put("sampledAt", clock.instant().toString());
            var grade = compare("capacity-" + index, r, "P" + index);
            assertEquals(120L * window[index] / growth[index] - 2400, grade.waitSeconds());
        }
        var normal = risk();
        normal.remove("nature");
        normal.putObject("normal").put("noLoss", true).put("noFailurePath", true).put("reason", "只读盘无增长，已核实健康")
                .put("from", clock.instant().minusSeconds(3600).toString()).put("to", clock.instant().toString());
        assertTrue(compare("normal", normal, null).observation());
    }

    @Test void actualLossAndSimultaneousRisk() {
        for (var impact : Impact.values()) {
            var r = risk().put("nature", "FAULT").put("actualImpact", impact.name());
            compare("loss-" + impact, r, "P" + impact.ordinal());
        }
        var both = durations().put("nature", "FAULT").put("actualImpact", "MINOR").put("potentialImpact", "CATASTROPHIC")
                .put("failureAt", clock.instant().plusSeconds(60).toString());
        var grade = compare("both", both, "P0");
        assertEquals(List.of("A01", "P0-15"), grade.matchedRules().stream().map(PatrolGrade.RuleHit::rule).toList());
        compare("improvement", risk().put("nature", "IMPROVEMENT"), "P3");
    }
}
