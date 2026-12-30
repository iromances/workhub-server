package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.ops.grading.PatrolRisk;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.regex.Pattern;

/** A single contract for generation, validation and persistence. No model calls during parsing. */
public final class AgentReportContract {
    private static final ObjectMapper JSON = new ObjectMapper();
    public static final String SCHEMA = schema(2);
    public static final String SCHEMA_V3 = schema(3);
    private static final JsonNode CONTRACT = JSON.readTree(SCHEMA);
    private static final JsonNode CONTRACT_V3 = JSON.readTree(SCHEMA_V3);
    private static final Pattern FENCE = Pattern.compile("(?m)^\\s*```(?:json)?[ \\t]*\\R([\\s\\S]*?)^\\s*```[ \\t]*$");
    private static String schema(int version) {
        try (var input = AgentReportContract.class.getResourceAsStream("/agent/report-v" + version + ".schema.json")) {
            if (input == null) throw new IllegalStateException("报告契约资源缺失");
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (java.io.IOException e) { throw new ExceptionInInitializerError(e); }
    }
    private AgentReportContract() {}

    public static JsonNode extract(String raw) {
        try { var result = read(raw.strip()); if (result == null) throw invalid("$", "空结果"); return result; }
        catch (RuntimeException notWholeJson) {
            var matcher = FENCE.matcher(raw);
            String candidate = null;
            int count = 0;
            while (matcher.find()) { candidate = matcher.group(1); count++; }
            if (count != 1 || raw.lines().filter(line -> line.strip().startsWith("```")).count() != 2)
                throw invalid("$", "必须返回单个完整 JSON；无法唯一提取报告");
            try { return read(candidate); }
            catch (RuntimeException badJson) { throw invalid("$", "JSON 不完整或语法错误"); }
        }
    }
    private static JsonNode read(String text) {
        return JSON.reader().with(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(text);
    }
    public static boolean isStructured(JsonNode result) { return result.has("schemaVersion") || result.has("report"); }
    public static String summary(JsonNode result) {
        return isStructured(result) ? result.path("report").path("conclusion").asText() : result.path("summary").asText();
    }
    public static void validate(JsonNode result) {
        if (!isStructured(result)) {
            if (!result.isObject() || result.properties().stream().anyMatch(e -> !Set.of("type", "summary", "deliveries", "problems").contains(e.getKey()))
                    || (result.has("problems") && !result.path("problems").isArray())
                    || (result.has("deliveries") && !result.path("deliveries").isArray())
                    || !Set.of("RESULT", "NEEDS_INPUT").contains(result.path("type").asText())
                    || !result.path("summary").isString() || result.path("summary").asText().isBlank())
                throw invalid("$", "旧版结果缺少有效 type/summary");
            return;
        }
        boolean v3 = result.path("schemaVersion").asInt(0) == 3;
        validateNode(result, v3 ? CONTRACT_V3 : CONTRACT, "$");
        var report = result.path("report");
        var checks = keys(report.path("checks"), "checks");
        var findings = keys(report.path("findings"), "findings");
        keys(report.path("evidence"), "evidence"); keys(report.path("actions"), "actions");
        for (var e : report.path("evidence")) {
            String type = e.path("targetType").asText();
            if ("REPORT".equals(type) ? !e.path("targetKey").isNull()
                    : !("CHECK".equals(type) ? checks : findings).contains(e.path("targetKey").asText()))
                throw invalid("$.report.evidence." + e.path("key").asText(), "证据引用不属于本报告");
        }
        if (v3) validateRisk(report);
        for (var a : report.path("actions")) if (!a.path("findingKey").isNull() && !findings.contains(a.path("findingKey").asText()))
            throw invalid("$.report.actions." + a.path("key").asText(), "问题引用不存在");
        if ("NORMAL".equals(report.path("assessment").asText())) {
            if (report.path("checks").isEmpty() || !report.path("limitations").isEmpty())
                throw invalid("$.report.assessment", "缺少检查或存在未验证事项，不能认定正常");
            for (var c : report.path("checks")) if (!Set.of("PASS", "NOT_APPLICABLE").contains(c.path("outcome").asText()))
                throw invalid("$.report.assessment", "检查未通过或未验证，不能认定正常");
            for (var f : report.path("findings")) if (!"RESOLVED".equals(f.path("disposition").asText()))
                throw invalid("$.report.assessment", "存在未解决或未核实问题，不能认定正常");
        }
    }
    public static PatrolRisk risk(JsonNode value) {
        validateNode(value, CONTRACT_V3.at("/properties/report/properties/findings/items/properties/risk"), "$.risk");
        try { return JSON.treeToValue(value, PatrolRisk.class); }
        catch (RuntimeException ex) { throw invalid("$.risk", "事实组合、时刻、耗时、范围或证据引用不合法"); }
    }

    private static void validateRisk(JsonNode report) {
        Map<String, Map<String, String>> evidence = new HashMap<>();
        for (var item : report.path("evidence")) {
            if (!"FINDING".equals(item.path("targetType").asText())) continue;
            String time = item.path("observedAt").asText("");
            if (!time.isBlank()) {
                try { java.time.OffsetDateTime.parse(time); }
                catch (java.time.DateTimeException ex) { throw invalid("$.report.evidence", "观察时间须带时区"); }
            }
            evidence.computeIfAbsent(item.path("targetKey").asText(), key -> new HashMap<>())
                    .put(item.path("key").asText(), item.path("environment").asText(""));
        }
        for (var item : report.path("findings")) {
            if (!item.has("risk")) continue;
            String key = item.path("key").asText();
            String path = "$.report.findings." + key + ".risk";
            PatrolRisk risk;
            try { risk = JSON.treeToValue(item.path("risk"), PatrolRisk.class); }
            catch (RuntimeException ex) { throw invalid(path, "事实组合、时刻、耗时、范围或证据引用不合法"); }
            Map<String, String> own = evidence.getOrDefault(key, Map.of());
            for (String ref : risk.evidenceKeys()) {
                String env = own.get(ref);
                if (env == null || !env.isBlank() && risk.environmentCode() != null && !env.equalsIgnoreCase(risk.environmentCode())) {
                    throw invalid(path, "证据不属于本发现或环境不匹配");
                }
            }
            if (!inScope(report.path("scope").path("businessLines"), risk.businessLineCode())
                    || !inScope(report.path("scope").path("environments"), risk.environmentCode())) {
                throw invalid(path, "风险范围超出报告范围");
            }
        }
    }

    private static boolean inScope(JsonNode values, String target) {
        if (target == null || values.isEmpty()) return true;
        for (var value : values) if (target.equalsIgnoreCase(value.asText(""))) return true;
        return false;
    }

    /** 工单只展示本项已注明来源的核验结果。原报告保留来源、定位和观测范围，供核验与追溯。 */
    public static String findingEvidence(JsonNode report, String findingKey) {
        var facts = new LinkedHashSet<String>();
        for (var proof : report.path("evidence")) {
            if (!"FINDING".equals(proof.path("targetType").asText())
                    || !findingKey.equals(proof.path("targetKey").asText())
                    || proof.path("source").asText("").isBlank()) continue;
            String fact = proof.path("result").asText("").strip();
            if (!fact.isEmpty()) facts.add(fact);
        }
        return String.join("\n", facts);
    }

    public static JsonNode problems(JsonNode result) {
        if (!isStructured(result)) return result.path("problems");
        if (!"INSPECTION".equals(result.path("report").path("reportType").asText())) return tools.jackson.databind.node.MissingNode.getInstance();
        var problems = JSON.createArrayNode();
        for (var f : result.path("report").path("findings")) {
            if (!ticketable(f)) continue;
            var p = JSON.createObjectNode();
            for (String name : List.of("domain", "signature", "title", "severity")) p.set(name, f.path(name));
            p.put("evidence", findingEvidence(result.path("report"), f.path("key").asText()));
            p.set("analysis", JSON.createObjectNode().put("repro", f.path("trigger").asText())
                    .put("rootCause", f.path("analysis").asText()).put("impactVerification", f.path("impact").asText())
                    .put("fixDirection", f.path("recommendation").asText()));
            problems.add(p);
        }
        return problems;
    }
    /** 巡检可建单问题的统一门槛（REQ-2c66af44 v2.2）：监测域、签名非空、已核实、未解决、级别 P0–P2。 */
    public static boolean ticketable(JsonNode finding) {
        return FindingDecision.outcomeOf(finding) == FindingDecision.Outcome.OPEN;
    }
    /** v3 允许员工未定级，是否能产生动作还须经过后端判级和逐项授权。 */
    public static boolean patrolCandidate(JsonNode finding) {
        return FindingDecision.outcomeOf(finding, true) == FindingDecision.Outcome.OPEN;
    }

    private static Set<String> keys(JsonNode items, String field) {
        var keys = new HashSet<String>();
        for (var item : items) if (!keys.add(item.path("key").asText())) throw invalid("$.report." + field, "key 重复");
        return keys;
    }
    private static void validateNode(JsonNode value, JsonNode schema, String path) {
        var types = schema.path("type");
        boolean matched = types.isArray() ? java.util.stream.StreamSupport.stream(types.spliterator(), false).anyMatch(t -> type(value, t.asText())) : type(value, types.asText());
        if (!matched) throw invalid(path, "类型错误");
        if (schema.has("enum")) {
            boolean found = false;
            for (var item : schema.path("enum")) found |= value.equals(item);
            if (!found) throw invalid(path, "枚举值非法");
        }
        if (value.isString()) {
            if (schema.has("minLength") && value.asText().isBlank()) throw invalid(path, "不能为空");
            if (schema.has("maxLength") && value.asText().length() > schema.path("maxLength").asInt()) throw invalid(path, "标识长度超限");
            if (schema.has("pattern") && !value.asText().matches(schema.path("pattern").asText())) throw invalid(path, "格式错误");
        }
        if (value.isIntegralNumber() && (schema.has("minimum") && value.longValue() < schema.path("minimum").asLong()
                || schema.has("maximum") && value.longValue() > schema.path("maximum").asLong())) throw invalid(path, "数值超出范围");
        if (value.isArray() && schema.has("maxItems") && value.size() > schema.path("maxItems").asInt()) throw invalid(path, "条目过多");
        if (value.isObject()) {
            for (var required : schema.path("required")) if (!value.has(required.asText())) throw invalid(path + "." + required.asText(), "缺少字段");
            for (var field : value.properties()) {
                var contract = schema.path("properties").path(field.getKey());
                if (contract.isMissingNode()) throw invalid(path + "." + field.getKey(), "未知字段");
                validateNode(field.getValue(), contract, path + "." + field.getKey());
            }
        }
        if (value.isArray()) for (int i = 0; i < value.size(); i++) validateNode(value.get(i), schema.path("items"), path + "[" + i + "]");
    }
    private static boolean type(JsonNode v, String type) {
        return switch (type) {
            case "object" -> v.isObject(); case "array" -> v.isArray(); case "string" -> v.isString();
            case "number" -> v.isNumber(); case "boolean" -> v.isBoolean();
            case "integer" -> v.isIntegralNumber(); case "null" -> v.isNull(); default -> false;
        };
    }
    private static IllegalArgumentException invalid(String path, String reason) {
        return new IllegalArgumentException("报告结构校验失败 " + path + "：" + reason + "；原始答复保留，可单独恢复");
    }
}
