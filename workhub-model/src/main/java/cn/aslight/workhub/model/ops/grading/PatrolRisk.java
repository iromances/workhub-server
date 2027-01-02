package cn.aslight.workhub.model.ops.grading;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** v3 只描述观察到的事实。来源可信性、授权、核实人和最终判级由服务端另行决定。 */
public record PatrolRisk(
        String businessLineCode, String environmentCode, Nature nature, Impact actualImpact, Impact potentialImpact,
        Likelihood likelihood30d, Protection protection, Instant failureAt, Capacity capacity, Integer actionMinutes,
        Integer validationMinutes, Integer bufferMinutes, Instant validUntil, Instant firstImpactAt,
        List<ForcedFact> forcedFacts, String imminentEvidenceKey, List<String> evidenceKeys, NormalObservation normal,
        Integer standardRevision, List<RuleEvidence> ruleEvidence) {

    public PatrolRisk(String businessLineCode, String environmentCode, Nature nature, Impact actualImpact,
                      Impact potentialImpact, Likelihood likelihood30d, Protection protection, Instant failureAt,
                      Capacity capacity, Integer actionMinutes, Integer validationMinutes, Integer bufferMinutes,
                      Instant validUntil, Instant firstImpactAt, List<ForcedFact> forcedFacts, String imminentEvidenceKey,
                      List<String> evidenceKeys, NormalObservation normal) {
        this(businessLineCode, environmentCode, nature, actualImpact, potentialImpact, likelihood30d, protection,
                failureAt, capacity, actionMinutes, validationMinutes, bufferMinutes, validUntil, firstImpactAt,
                forcedFacts, imminentEvidenceKey, evidenceKeys, normal, null, List.of());
    }

    /** 只接受条款引用和本项证据，不接收由客户端指定的判定级别。 */
    public record RuleEvidence(String ruleId, String evidenceKey, String reason) {
        public RuleEvidence {
            require(ruleId != null && ruleId.matches("P[0-3]-(0[1-9]|[1-9][0-9])") && key(evidenceKey)
                    && reason != null && !reason.isBlank() && reason.length() <= 500, "条款编号、证据或核实说明不合法");
        }
    }

    public enum Nature { FAULT, RISK, IMPROVEMENT }
    public enum Impact {
        CATASTROPHIC("灾难性"), SEVERE("严重"), MODERATE("中等"), MINOR("轻微");
        public final String label;
        Impact(String label) { this.label = label; }
    }
    public enum Likelihood {
        EXTREME("极高"), HIGH("高"), MEDIUM("中"), LOW("低");
        public final String label;
        Likelihood(String label) { this.label = label; }
    }
    public enum Protection { NONE, PENDING, VERIFIED, FAILED }
    public enum Fact {
        CORE_OUTAGE_NO_ALTERNATIVE("核心链路中断且无替代方案"), REPEATED_DEBIT_ONGOING("大规模重复扣款持续发生"),
        IRREVERSIBLE_DATA_LOSS("数据不可逆丢失"), LARGE_LEAK_ONGOING("大规模泄露持续发生"),
        FUND_LOSS("资金损失"), ACCOUNTING_ERROR("账务错误"), SENSITIVE_LEAK("敏感数据泄露"),
        REDUNDANCY_LOST("冗余失效"), RECOVERY_POINT_EXCEEDED("超过恢复点目标");
        public final String label;
        Fact(String label) { this.label = label; }
    }
    public record ForcedFact(Fact code, String evidenceKey) {
        public ForcedFact {
            require(code != null && key(evidenceKey), "强制事实须注明类型和证据");
        }
    }
    /** 剩余量和采样窗口内的净增量使用同一单位。零增长和负增长均不能外推失效时刻。 */
    public record Capacity(BigDecimal remaining, BigDecimal netGrowth, String unit, int windowSeconds, Instant sampledAt) {
        public Capacity {
            require(finite(remaining) && remaining.signum() >= 0 && finite(netGrowth), "容量或增长量不合法");
            require(unit != null && unit.matches("[A-Za-z0-9%/]{1,16}") && windowSeconds > 0
                    && windowSeconds <= 31_536_000 && time(sampledAt), "采样单位、窗口或时刻不合法");
        }
        private static boolean finite(BigDecimal number) {
            return number != null && number.precision() <= 24 && number.scale() >= -12 && number.scale() <= 12;
        }
    }
    public record NormalObservation(boolean noLoss, boolean noFailurePath, String reason, Instant from, Instant to) {
        public NormalObservation {
            require(noLoss && noFailurePath && reason != null && !reason.isBlank() && reason.length() <= 500
                    && time(from) && time(to) && from.isBefore(to), "正常观察须确认无损失和失效路径，并注明理由及观察窗口");
        }
    }

    public PatrolRisk {
        if (businessLineCode != null) require(scope(businessLineCode, 32), "业务线编码不合法");
        if (environmentCode != null) require(scope(environmentCode, 64), "环境编码不合法");
        require((businessLineCode == null) == (environmentCode == null), "业务线和环境应成对提供");
        evidenceKeys = evidenceKeys == null ? List.of() : List.copyOf(evidenceKeys);
        forcedFacts = forcedFacts == null ? List.of() : List.copyOf(forcedFacts);
        Set<String> keys = new HashSet<>(evidenceKeys);
        require(keys.size() <= 100 && keys.size() == evidenceKeys.size() && keys.stream().allMatch(PatrolRisk::key),
                "证据键为空、重复或数量超限");
        ruleEvidence = ruleEvidence == null ? List.of() : List.copyOf(ruleEvidence);
        require(ruleEvidence.size() <= 20 && (ruleEvidence.isEmpty() ? standardRevision == null
                : standardRevision != null && standardRevision > 0), "引用条款须同时提供标准版本和 1 至 20 个判定依据");
        Set<String> rules = new HashSet<>();
        for (RuleEvidence ref : ruleEvidence) {
            require(rules.add(ref.ruleId()) && keys.contains(ref.evidenceKey()), "条款重复或未关联本项证据");
        }
        Set<Fact> codes = new HashSet<>();
        for (ForcedFact fact : forcedFacts) {
            require(codes.add(fact.code()) && keys.contains(fact.evidenceKey()), "强制事实重复或缺少对应证据");
        }
        if (imminentEvidenceKey != null) {
            require(keys.contains(imminentEvidenceKey) && keys.size() >= 2, "迫近须有独立证据");
        }
        require(failureAt == null || time(failureAt) && capacity == null, "失效时刻非法或重复提供预测");
        require((firstImpactAt == null || time(firstImpactAt)) && (validUntil == null || time(validUntil)), "事实时间超出范围");
        if (capacity != null) require(validUntil != null && validUntil.isAfter(capacity.sampledAt()), "容量预测须有采样有效期");
        boolean prediction = failureAt != null || capacity != null && capacity.netGrowth().signum() > 0;
        if (prediction || actionMinutes != null || validationMinutes != null || bufferMinutes != null) {
            require((failureAt != null || capacity != null) && minutes(actionMinutes) && minutes(validationMinutes)
                    && minutes(bufferMinutes), "失效预测与处置、验证、安全余量须成组，分钟数应在 0 至 525600 之间");
            require(!keys.isEmpty(), "时间预测须提供证据");
        }
        if (normal != null) {
            require(nature == null && actualImpact == null && potentialImpact == null && forcedFacts.isEmpty()
                    && ruleEvidence.isEmpty() && !prediction && likelihood30d == null && !keys.isEmpty(), "正常观察与风险证据冲突或缺少证据");
        }
    }

    public void checkAt(Instant assessedAt) {
        require(time(assessedAt) && (firstImpactAt == null || !firstImpactAt.isAfter(assessedAt))
                && (normal == null || !normal.to().isAfter(assessedAt))
                && (capacity == null || !capacity.sampledAt().isAfter(assessedAt)), "观测时间不能晚于评估时间");
    }

    public static boolean scope(String value, int limit) {
        return value != null && value.length() <= limit && value.matches("[A-Za-z0-9][A-Za-z0-9_.-]*");
    }
    private static boolean minutes(Integer value) {
        return value != null && value >= 0 && value <= 525600;
    }
    private static boolean key(String value) {
        return value != null && !value.isBlank() && value.equals(value.strip()) && value.length() <= 128;
    }
    private static boolean time(Instant value) {
        return value != null && value.getEpochSecond() >= 0 && value.getEpochSecond() < 253402300800L;
    }
    private static void require(boolean ok, String reason) {
        if (!ok) throw new IllegalArgumentException(reason);
    }
}
