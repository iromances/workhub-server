package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.model.ops.PatrolSeverityStandard;
import cn.aslight.workhub.model.ops.PatrolSeverityStandard.Rule;
import cn.aslight.workhub.model.ops.grading.PatrolGrade;
import cn.aslight.workhub.model.ops.grading.PatrolGrade.RuleHit;
import cn.aslight.workhub.model.ops.grading.PatrolRisk;
import cn.aslight.workhub.model.ops.grading.PatrolRisk.*;
import cn.aslight.workhub.service.ops.PatrolSeverityStandardService;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

import static cn.aslight.workhub.model.ops.grading.PatrolGrade.*;

/** 正式判级、影子比对、试算和重评共用同一版本。规则按报告或单次操作读取，不跨批次缓存。 */
@Service
public final class PatrolGradingService {
    private final PatrolSeverityStandardService standards;

    public PatrolGradingService(PatrolSeverityStandardService standards) {
        this.standards = standards;
    }

    public PatrolSeverityStandard current() {
        var standard = standards.current();
        if (standard.content().automatic() == null) {
            throw new IllegalStateException("分级标准缺少自动判级条件，请检查数据库迁移");
        }
        return standard;
    }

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
        return grade(input, at, current());
    }

    PatrolGrade grade(Input input, Instant at, PatrolSeverityStandard standard) {
        var rules = new Matches(standard);
        var automatic = standard.content().automatic();
        PatrolRisk risk = input.risk();
        String suggested = input.suggestedSeverity();
        var hits = rules.hits;
        var missing = rules.missing;
        boolean supported = !input.evidenceRefs().isEmpty();
        if (risk != null) risk.checkAt(at);
        if (!input.verified() || !supported) {
            missing.add(input.pendingReason() == null ? "需核实原始证据和问题范围" : input.pendingReason());
        } else if (input.schemaVersion() == 2) {
            missing.add("旧版报告缺少条款或结构化事实，请按当前标准补证");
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
            // 报告对文字条款的判断须基于本版，不能把旧版证据的结论套用在新条款上。
            boolean specific = !risk.ruleEvidence().isEmpty();
            if (specific && risk.standardRevision() != standard.revision()) {
                missing.add("引用的分级标准 V" + risk.standardRevision() + " 已变更，请按 " + standard.version() + " 重新核实");
            } else {
                for (var ref : risk.ruleEvidence()) {
                    if (automatic.computedOnly().contains(ref.ruleId())) {
                        missing.add(ref.ruleId() + " 须提交结构化事实，由系统按分级标准判定");
                    } else if (risk.forcedFacts().stream().anyMatch(f -> !input.trustedFacts().contains(f.code())
                            && (ref.evidenceKey().equals(f.evidenceKey()) || ref.ruleId().equals(automatic.facts().get(f.code()))))) {
                        missing.add(ref.ruleId() + " 涉及尚未核实的强制事实");
                    } else {
                        rules.add(ref.ruleId(), ref.ruleId(), ref.reason() + " / " + ref.evidenceKey());
                    }
                }
            }
            for (var item : risk.forcedFacts()) {
                if (!input.trustedFacts().contains(item.code())) {
                    missing.add("强制事实尚未经可信来源确认 " + item.code().label);
                    continue;
                }
                rules.add(automatic.facts().get(item.code()), "FORCED", item.code().label + " / " + item.evidenceKey());
                if (item.code() != Fact.REDUNDANCY_LOST && item.code() != Fact.RECOVERY_POINT_EXCEEDED) nature = Nature.FAULT;
                else if (nature != Nature.FAULT) nature = Nature.RISK;
            }
            // 有具体条款时不走笼统的影响兜底。停用或缺失条款也不能通过兜底重新变成确认结果。
            if (!specific && risk.actualImpact() != null) {
                nature = Nature.FAULT;
                rules.add(automatic.impacts().get(risk.actualImpact()).actual(), "A01", "实际影响 " + risk.actualImpact().label);
            } else if (!specific && risk.nature() == Nature.FAULT && hits.isEmpty()) missing.add("待核实实际业务影响");
            boolean expired = risk.validUntil() != null && !risk.validUntil().isAfter(at);
            if (expired) missing.add("预测快照已过期，需重新采样");
            if (!specific && risk.potentialImpact() != null && !expired) {
                if (nature != Nature.FAULT) nature = Nature.RISK;
                next = risk.validUntil();
                failure = expectedFailure(risk);
                var impact = automatic.impacts().get(risk.potentialImpact());
                if (failure != null) {
                    long minutes = (long) risk.actionMinutes() + risk.validationMinutes() + risk.bufferMinutes();
                    start = failure.minusSeconds(minutes * 60);
                    wait = Duration.between(at, start).getSeconds();
                    long window = automatic.windowMinutes().longValue() * 60;
                    String target = wait <= 0 ? impact.due() : wait <= window ? impact.soon() : impact.later();
                    String basis = "预计失效 " + failure + "，扣除 " + risk.actionMinutes() + " + "
                            + risk.validationMinutes() + " + " + risk.bufferMinutes() + " 分钟，剩余 " + wait
                            + " 秒，潜在影响 " + risk.potentialImpact().label;
                    rules.add(target, "T01", basis);
                    if (wait > 0) next = earlier(next, wait > window ? start.minusSeconds(window) : start);
                } else if (risk.likelihood30d() != null) {
                    if (risk.likelihood30d() == Likelihood.LOW && risk.protection() != Protection.VERIFIED) {
                        missing.add("低概率须有已验证的保护措施");
                    } else {
                        boolean imminent = risk.potentialImpact() == Impact.CATASTROPHIC && risk.likelihood30d() == Likelihood.EXTREME
                                && risk.imminentEvidenceKey() != null;
                        rules.add(imminent ? automatic.imminent() : impact.likelihood().get(risk.likelihood30d()), "M01",
                                "30 天潜在影响 " + risk.potentialImpact().label + "，可能性 " + risk.likelihood30d().label
                                + (imminent ? "，迫近证据 " + risk.imminentEvidenceKey() : ""));
                    }
                } else missing.add("缺失效时间或未来 30 天可能性，非正增长不外推");
            } else if (!specific && risk.potentialImpact() == null && (risk.nature() == Nature.RISK && hits.isEmpty() || risk.failureAt() != null
                    || risk.likelihood30d() != null || risk.capacity() != null && !observation)) missing.add("待核实潜在影响");
            if (nature == Nature.IMPROVEMENT && hits.isEmpty() && missing.isEmpty() && risk.forcedFacts().isEmpty()) {
                rules.add(automatic.improvement(), "I01", "纯改进，未发现业务损失或失效路径");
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
        return new PatrolGrade(standard.version(), at, nature, suggested, confirmed, alert, List.copyOf(hits), List.copyOf(missing),
                reason, input.evidenceRefs(), failure, start, wait, wait != null && wait <= 0, next, observation,
                review || !missing.isEmpty() || input.schemaVersion() == 2);
    }

    /** 统一解析条款与计算结果，等级仅从当前标准读取，不使用报告猜测或文本关键词。 */
    private static final class Matches {
        private final Map<String, Rule> active;
        private final List<RuleHit> hits = new ArrayList<>();
        private final List<String> missing = new ArrayList<>();

        Matches(PatrolSeverityStandard standard) {
            active = standard.content().levels().stream().flatMap(level -> level.rules().stream())
                    .filter(Rule::enabled).collect(Collectors.toMap(Rule::id, Function.identity()));
        }

        void add(String target, String source, String basis) {
            if (ranked(target)) {
                hits.add(new RuleHit(source, target, basis));
                return;
            }
            if ("VERIFY".equals(target)) {
                missing.add("标准要求核实 " + basis);
                return;
            }
            Rule rule = active.get(target);
            if (rule == null) {
                missing.add("条款 " + target + " 未启用或不存在，请重新核实");
                return;
            }
            if (hits.stream().noneMatch(hit -> target.equals(hit.rule()))) {
                hits.add(new RuleHit(target, target.substring(0, 2), rule.title() + " · " + basis));
            }
        }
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
