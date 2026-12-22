package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.model.ops.grading.PatrolGrade;
import cn.aslight.workhub.model.ops.grading.PatrolGrade.RuleHit;
import cn.aslight.workhub.model.ops.grading.PatrolRisk;
import cn.aslight.workhub.model.ops.grading.PatrolRisk.*;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static cn.aslight.workhub.model.ops.grading.PatrolGrade.*;

/** v1.17 试行规则。无 I/O，无系统时钟。授权与来源校验在调用层完成。 */
@Service
public final class PatrolGradingService {
    public static final String VERSION = "1.17-trial.1";
    private static final String[][] TIME = {
            {"P0", "P1", "P2", "P2"}, {"P1", "P1", "P2", "P2"}, {"P2", "P2", "P2", "P3"}};
    private static final String[][] MATRIX = {
            {"P1", "P1", "P1", "P2"}, {"P1", "P1", "P2", "P2"},
            {"P2", "P2", "P2", "P3"}, {"P2", "P3", "P3", "P3"}};

    /** trustedFacts 只由平台或复核过引用的授权人员提供，报告中不存在这个字段。 */
    public record Input(int schemaVersion, String suggestedSeverity, boolean verified, PatrolRisk risk,
                        List<String> evidenceRefs, Set<Fact> trustedFacts, String pendingReason) {
        public Input {
            evidenceRefs = evidenceRefs == null ? List.of() : List.copyOf(evidenceRefs);
            trustedFacts = trustedFacts == null ? Set.of() : Set.copyOf(trustedFacts);
            if (schemaVersion != 2 && schemaVersion != 3) throw new IllegalArgumentException("巡检报告版本无效");
            if (risk != null && (!evidenceRefs.containsAll(risk.evidenceKeys()) || schemaVersion != 3)) {
                throw new IllegalArgumentException("风险证据须属于本次发现且使用 v3");
            }
        }
    }

    public PatrolGrade grade(Input input, Instant at) {
        PatrolRisk risk = input.risk();
        String suggested = input.suggestedSeverity();
        var hits = new ArrayList<RuleHit>();
        var missing = new ArrayList<String>();
        boolean supported = !input.evidenceRefs().isEmpty();
        if (risk != null) risk.checkAt(at);
        if (!input.verified() || !supported) {
            missing.add(input.pendingReason() == null ? "需核实原始证据和问题范围" : input.pendingReason());
        } else if (input.schemaVersion() == 2) {
            if (ranked(suggested) && !"P3".equals(suggested)) {
                hits.add(new RuleHit("V2", suggested, "旧版依据有限，沿用已核实的原建议"));
            } else missing.add("旧版报告未确认等级");
        } else if (risk == null || risk.evidenceKeys().isEmpty()) {
            missing.add("缺少结构化风险事实或对应证据");
        }

        Nature nature = risk == null ? null : risk.nature();
        Instant failure = null;
        Instant start = null;
        Long wait = null;
        Instant next = null;
        boolean observation = false;
        if (risk != null && missing.isEmpty()) {
            if (risk.normal() != null) {
                hits.add(new RuleHit("N01", null, risk.normal().reason()));
                observation = true;
            }
            for (var item : risk.forcedFacts()) {
                if (!input.trustedFacts().contains(item.code())) {
                    missing.add("强制事实尚未经可信来源确认 " + item.code().label);
                    continue;
                }
                boolean top = switch (item.code()) {
                    case CORE_OUTAGE_NO_ALTERNATIVE, REPEATED_DEBIT_ONGOING, IRREVERSIBLE_DATA_LOSS, LARGE_LEAK_ONGOING -> true;
                    default -> false;
                };
                hits.add(new RuleHit(top ? "F01" : "F02", top ? "P0" : "P1", item.code().label + " / " + item.evidenceKey()));
                if (item.code() != Fact.REDUNDANCY_LOST && item.code() != Fact.RECOVERY_POINT_EXCEEDED) nature = Nature.FAULT;
                else if (nature != Nature.FAULT) nature = Nature.RISK;
            }
            if (risk.actualImpact() != null) {
                nature = Nature.FAULT;
                hits.add(new RuleHit("A01", "P" + risk.actualImpact().ordinal(), "实际影响 " + risk.actualImpact().label));
            } else if (risk.nature() == Nature.FAULT) missing.add("待核实实际业务影响");
            boolean expired = risk.validUntil() != null && !risk.validUntil().isAfter(at);
            if (expired) missing.add("预测快照已过期，需重新采样");
            if (risk.potentialImpact() != null && !expired) {
                if (nature != Nature.FAULT) nature = Nature.RISK;
                next = risk.validUntil();
                failure = expectedFailure(risk);
                int impact = risk.potentialImpact().ordinal();
                if (failure != null) {
                    long minutes = (long) risk.actionMinutes() + risk.validationMinutes() + risk.bufferMinutes();
                    start = failure.minusSeconds(minutes * 60);
                    wait = Duration.between(at, start).getSeconds();
                    int range = wait <= 0 ? 0 : wait <= 86400 ? 1 : 2;
                    String basis = "预计失效 " + failure + "，扣除 " + risk.actionMinutes() + " + "
                            + risk.validationMinutes() + " + " + risk.bufferMinutes() + " 分钟，剩余 " + wait
                            + " 秒，潜在影响 " + risk.potentialImpact().label;
                    hits.add(new RuleHit("T01", TIME[range][impact], basis));
                    if (range != 0) next = earlier(next, range == 2 ? start.minusSeconds(86400) : start);
                } else if (risk.likelihood30d() != null) {
                    if (risk.likelihood30d() == Likelihood.LOW && risk.protection() != Protection.VERIFIED) {
                        missing.add("低概率须有已验证的保护措施");
                    } else {
                        boolean imminent = impact == 0 && risk.likelihood30d() == Likelihood.EXTREME
                                && risk.imminentEvidenceKey() != null;
                        hits.add(new RuleHit("M01", imminent ? "P0" : MATRIX[impact][risk.likelihood30d().ordinal()],
                                "30 天潜在影响 " + risk.potentialImpact().label + "，可能性 " + risk.likelihood30d().label
                                + (imminent ? "，迫近证据 " + risk.imminentEvidenceKey() : "")));
                    }
                } else missing.add("缺失效时间或未来 30 天可能性，非正增长不外推");
            } else if (risk.potentialImpact() == null && (risk.nature() == Nature.RISK || risk.failureAt() != null
                    || risk.likelihood30d() != null || risk.capacity() != null && !observation)) missing.add("待核实潜在影响");
            if (nature == Nature.IMPROVEMENT && hits.isEmpty() && missing.isEmpty() && risk.forcedFacts().isEmpty()) {
                hits.add(new RuleHit("I01", "P3", "纯改进，未发现业务损失或失效路径"));
            }
            if (hits.isEmpty() && missing.isEmpty()) missing.add("缺少可确认的后果或正常观察依据");
        }
        String confirmed = null;
        for (RuleHit hit : hits) confirmed = highest(hit.severity(), confirmed);
        boolean review = !observation && supported && higher(suggested, confirmed);
        String alert = review && (confirmed != null || urgent(suggested)) ? suggested : null;
        if (review) missing.add("原建议高于已证实结果，待人工复核");
        String reason = hits.stream().map(hit -> hit.rule() + " " + hit.basis()).collect(Collectors.joining("；"));
        if (reason.isEmpty()) reason = String.join("；", missing);
        return new PatrolGrade(VERSION, at, nature, suggested, confirmed, alert, List.copyOf(hits), List.copyOf(missing),
                reason, input.evidenceRefs(), failure, start, wait, wait != null && wait <= 0, next, observation,
                review || !missing.isEmpty() || input.schemaVersion() == 2);
    }

    private static Instant expectedFailure(PatrolRisk risk) {
        if (risk.failureAt() != null) return risk.failureAt();
        Capacity sample = risk.capacity();
        if (sample == null || sample.netGrowth().signum() <= 0) return null;
        BigDecimal seconds = sample.remaining().multiply(BigDecimal.valueOf(sample.windowSeconds()))
                .divide(sample.netGrowth(), 0, RoundingMode.FLOOR);
        if (seconds.compareTo(BigDecimal.valueOf(253402300799L - sample.sampledAt().getEpochSecond())) > 0) {
            throw new IllegalArgumentException("计算的失效时间超出可存储范围");
        }
        return sample.sampledAt().plusSeconds(seconds.longValueExact());
    }
}
