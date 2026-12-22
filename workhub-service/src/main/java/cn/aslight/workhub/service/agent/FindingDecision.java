package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.agent.AgentScope;
import tools.jackson.databind.JsonNode;

import java.time.DateTimeException;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.Set;

/** v2 发现的判定。范围由平台绑定，报告里的范围只能缩小授权，不能扩大授权。所有时刻都是 UTC。 */
public record FindingDecision(Outcome outcome, LocalDateTime firstObservation, LocalDateTime lastObservation, String reason) {
    public enum Outcome { OPEN, RESOLVED, UNVERIFIED }

    private static final Set<String> DOMAINS = Set.of("SYSTEM_ALERT", "BUSINESS_MONITOR", "ACCOUNTING");
    private static final Set<String> SEVERITIES = Set.of("P0", "P1", "P2");

    public static FindingDecision pending(String reason) {
        return new FindingDecision(Outcome.UNVERIFIED, null, null, reason);
    }

    /** 单条建议的结构门槛。产生业务动作前还必须核对所属报告、范围和证据。 */
    static Outcome outcomeOf(JsonNode finding) {
        if (finding == null || !finding.isObject() || !DOMAINS.contains(finding.path("domain").asText(""))
                || !"VERIFIED".equals(finding.path("verificationStatus").asText())
                || finding.path("signature").asText("").isBlank()) return Outcome.UNVERIFIED;
        String severity = finding.path("severity").asText("");
        return switch (finding.path("disposition").asText("")) {
            case "OPEN", "PARTIAL" -> SEVERITIES.contains(severity) ? Outcome.OPEN : Outcome.UNVERIFIED;
            case "RESOLVED" -> SEVERITIES.contains(severity) || "UNASSESSED".equals(severity)
                    ? Outcome.RESOLVED : Outcome.UNVERIFIED;
            default -> Outcome.UNVERIFIED;
        };
    }

    public static FindingDecision classify(JsonNode report, JsonNode finding, AgentScope scope, String expectedSignature,
                                           LocalDateTime earliestRecovery, LocalDateTime now) {
        if (report == null || !"INSPECTION".equals(report.path("reportType").asText()) || finding == null) {
            return pending("报告没有覆盖这个事件");
        }
        if (scope == null || blank(scope.businessLineCode()) || blank(scope.environmentCode())
                || !compatible(report.path("scope").path("businessLines"), scope.businessLineCode())
                || !compatible(report.path("scope").path("environments"), scope.environmentCode())) {
            return pending("业务线或环境未明确，或超出本轮范围");
        }
        String key = finding.path("key").asText("");
        if (key.isBlank() || blank(expectedSignature) || expectedSignature.length() > 200
                || !expectedSignature.equals(finding.path("signature").asText("").strip())) {
            return pending("发现编号或签名与目标不符");
        }
        Outcome outcome = outcomeOf(finding);
        if (outcome == Outcome.UNVERIFIED) return pending("监测域、核实状态、处置结论或等级不明确");
        int keys = 0;
        int signatures = 0;
        boolean bound = false;
        for (var other : report.path("findings")) {
            if (key.equals(other.path("key").asText())) keys++;
            if (expectedSignature.equals(other.path("signature").asText("").strip())) signatures++;
            if (finding.equals(other)) bound = true;
        }
        if (!bound || keys != 1 || signatures != 1) return pending("报告中发现编号或签名不唯一");
        LocalDateTime first = null;
        LocalDateTime last = null;
        boolean hasProof = false;
        for (var proof : report.path("evidence")) {
            if (!"FINDING".equals(proof.path("targetType").asText()) || !key.equals(proof.path("targetKey").asText())) continue;
            String environment = proof.path("environment").asText("").strip();
            if (!environment.isEmpty() && !scope.environmentCode().equalsIgnoreCase(environment)) {
                return pending("证据环境与目标不符");
            }
            if (proof.path("source").asText("").isBlank() || proof.path("result").asText("").isBlank()) continue;
            hasProof = true;
            String time = proof.path("observedAt").asText("").strip();
            if (time.isEmpty()) continue;
            try {
                var observed = OffsetDateTime.parse(time).withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime();
                if (observed.isAfter(now)) return pending("证据观测时间晚于判定时间");
                if (first == null || observed.isBefore(first)) first = observed;
                if (last == null || observed.isAfter(last)) last = observed;
            } catch (DateTimeException ex) {
                return pending("证据观测时间需要包含时区");
            }
        }
        if (!hasProof) return pending("缺少与发现关联的核实证据");
        if (outcome == Outcome.RESOLVED && (last == null || earliestRecovery != null && last.isBefore(earliestRecovery))) {
            return pending("缺少覆盖最近异常或本次复查的恢复证据");
        }
        return new FindingDecision(outcome, first, last, null);
    }

    private static boolean compatible(JsonNode values, String expected) {
        // v2 范围允许留空，仅在调用方有唯一授权目标时填充。
        return values.isMissingNode() || values.isArray()
                && (values.isEmpty() || values.size() == 1 && expected.equalsIgnoreCase(values.get(0).asText("").strip()));
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }
}
