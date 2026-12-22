package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.model.ops.grading.PatrolRisk;
import cn.aslight.workhub.service.agent.AgentReportContract;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.*;

/** 每个动作都有独立的字段白名单。角色、操作人、核实结果均不能由请求体指定。 */
public record PatrolAction(Code action, long expectedVersion, String requestId, JsonNode body) {
    public enum Code {
        VERIFY("risk", "reason", "businessLineCode", "environmentCode", "signature", "evidenceRefs", "observedAt", "sourceRunId", "sourceFindingKey"),
        ACK("nextAction", "nextUpdateAt", "ticketVersion"),
        START("progress", "nextUpdateAt"),
        PROGRESS("progress", "nextUpdateAt"),
        ASSIGN("owner", "reason"),
        CONTROL("evidence", "remainingRisk", "until", "expiryAlert", "permanentOwner", "permanentDueAt"),
        SCHEDULE("iteration", "owner", "acceptanceAt"),
        CONVERT("reason"), FOLLOW_UP("reason"),
        REQUEST_DOWNGRADE("severity", "reason", "evidenceRefs"),
        APPROVE_DOWNGRADE("reason", "evidenceRefs"),
        REQUEST_EXTENSION("targetDate", "reason", "evidenceRefs", "targetType"),
        APPROVE_BUSINESS("reason"), APPROVE_SYSTEM("reason"), REJECT_CHANGE("reason"),
        RECHECK("fixVersion", "triggerPoint", "evidence", "acceptanceCriteria", "testEnvironment"),
        RETRY_RECHECK("reason"),
        REVIEW("evidence", "businessMetrics", "reconciliation", "restoreTest"),
        RETURN("reason", "owner"),
        CONFIRM("reason"),
        TERMINATE("terminationType", "reason", "duplicateId"),
        REOPEN("reason"),
        NEW_ROUND("reason"), RESTORE_ROUND("reason"),
        CONFIRM_DELIVERY("deliveryId", "received", "reason"),
        POSTMORTEM("evidence");

        private final Set<String> fields;
        Code(String... fields) { this.fields = Set.of(fields); }
    }

    public static PatrolAction parse(JsonNode node) {
        if (node == null || !node.isObject()) throw new IllegalArgumentException("请提供处置动作");
        Code code;
        try { code = Code.valueOf(node.path("action").asText("")); }
        catch (IllegalArgumentException ex) { throw new IllegalArgumentException("处置动作不合法"); }
        var version = node.path("expectedVersion");
        if (!version.isIntegralNumber() || !version.canConvertToLong() || version.asLong() < 0) {
            throw new IllegalArgumentException("需提供有效的处置版本");
        }
        String id = node.path("requestId").asText("");
        if (!node.path("requestId").isString() || !id.matches("[a-zA-Z0-9][a-zA-Z0-9._:-]{0,99}")) {
            throw new IllegalArgumentException("请求编号不合法");
        }
        for (var entry : node.properties()) {
            var key = entry.getKey();
            if (!Set.of("action", "expectedVersion", "requestId").contains(key) && !code.fields.contains(key)) {
                throw new IllegalArgumentException("该动作不支持字段 " + key);
            }
        }
        return new PatrolAction(code, version.asLong(), id, node);
    }

    public String optional(String name, int max) {
        JsonNode v = body.path(name);
        if (v.isNull() || v.isMissingNode()) return null;
        if (!v.isString() || v.asText().strip().isEmpty() || v.asText().length() > max) {
            throw new IllegalArgumentException(name + " 内容为空或超长");
        }
        return v.asText().strip();
    }

    public String text(String name, int max) {
        String value = optional(name, max);
        if (value == null) throw new IllegalArgumentException("缺少 " + name);
        return value;
    }

    public long id(String name) {
        var v = body.path(name);
        if (!v.isIntegralNumber() || !v.canConvertToLong() || v.asLong() <= 0) throw new IllegalArgumentException("缺少有效的 " + name);
        return v.asLong();
    }

    public Instant time(String name) {
        String value = text(name, 48);
        try {
            OffsetDateTime date = OffsetDateTime.parse(value);
            if (date.getYear() < 1970 || date.getYear() > 9998) throw new IllegalArgumentException("时刻超出范围");
            return date.toInstant();
        } catch (java.time.DateTimeException ex) {
            throw new IllegalArgumentException(name + " 必须是带时区的 ISO 8601 时刻");
        }
    }

    public Instant future(String name, Instant now) {
        Instant date = time(name);
        if (!date.isAfter(now)) throw new IllegalArgumentException(name + " 必须晚于当前时间");
        return date;
    }

    public List<String> refs() {
        var nodes = body.path("evidenceRefs");
        if (!nodes.isArray() || nodes.isEmpty() || nodes.size() > 100) throw new IllegalArgumentException("请提供证据引用");
        var refs = new LinkedHashSet<String>();
        for (var node : nodes) {
            if (!node.isString() || node.asText().isBlank() || node.asText().length() > 128 || !refs.add(node.asText())) {
                throw new IllegalArgumentException("证据引用为空、重复或超长");
            }
        }
        return List.copyOf(refs);
    }

    public PatrolRisk risk() {
        return AgentReportContract.risk(body.path("risk"));
    }

    /** 请求体的属性顺序不影响幂等。 */
    public String hash(ObjectMapper json) {
        return PatrolJournal.digest(json.writeValueAsString(sorted(body)));
    }
    private static Object sorted(JsonNode node) {
        if (node.isArray()) {
            var children = new ArrayList<Object>();
            for (var child : node) children.add(sorted(child));
            return children;
        }
        if (!node.isObject()) return node;
        var fields = new TreeMap<String, Object>();
        node.properties().forEach(entry -> fields.put(entry.getKey(), sorted(entry.getValue())));
        return fields;
    }
}
