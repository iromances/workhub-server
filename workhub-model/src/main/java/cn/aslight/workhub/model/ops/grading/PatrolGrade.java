package cn.aslight.workhub.model.ops.grading;

import java.time.Instant;
import java.util.List;

/** 判级快照，currentSeverity 为空代表本次没有确认等级，不能用于覆盖既有的确认值。 */
public record PatrolGrade(String ruleVersion, Instant assessedAt, PatrolRisk.Nature nature, String suggestedSeverity,
                          String currentSeverity, String alertSeverity, List<RuleHit> matchedRules,
                          List<String> missingFacts, String reason, List<String> evidenceRefs, Instant failureAt,
                          Instant latestStartAt, Long waitSeconds, boolean immediate, Instant nextEvaluateAt,
                          boolean observation, boolean requiresReview) {
    public record RuleHit(String rule, String severity, String basis) {}

    public static boolean ranked(String value) {
        return "P0".equals(value) || "P1".equals(value) || "P2".equals(value) || "P3".equals(value);
    }
    public static boolean higher(String candidate, String current) {
        return ranked(candidate) && (!ranked(current) || candidate.compareTo(current) < 0);
    }
    public static String highest(String first, String second) {
        return higher(first, second) ? first : ranked(second) ? second : null;
    }
    public static boolean urgent(String value) {
        return "P0".equals(value) || "P1".equals(value);
    }
    public static Instant earlier(Instant first, Instant second) {
        return first == null || second != null && second.isBefore(first) ? second : first;
    }
}
