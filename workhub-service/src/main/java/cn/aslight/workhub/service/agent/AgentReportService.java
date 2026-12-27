package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentReportMapper;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.agent.AgentReportRows.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.*;

/** 正式报告存档与读取（REQ-c051a911）：对话内 submit_report 工具提交，每轮一份，重复提交内容不同则拒绝。 */
@Service
public class AgentReportService {
    private static final Logger log = LoggerFactory.getLogger(AgentReportService.class);
    @org.springframework.beans.factory.annotation.Autowired
    private cn.aslight.workhub.service.collaboration.PatrolEvidence patrolEvidence;
    @org.springframework.beans.factory.annotation.Autowired
    private cn.aslight.workhub.service.ops.grading.PatrolReportIntake grading;
    private final AgentReportMapper mapper;
    private final ObjectMapper json;

    public AgentReportService(AgentReportMapper mapper, ObjectMapper json) { this.mapper = mapper; this.json = json; }

    /** 必须在调用方的事务内执行。result 为完整的 report-v2 或 report-v3 文档（含 schemaVersion 与 report）。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public boolean save(AgentRunEntity run, JsonNode result, String originalEventId) {
        AgentReportContract.validate(result);
        if (!AgentReportContract.isStructured(result)) throw new IllegalArgumentException("报告必须是 report-v2 或 report-v3 结构");
        var report = result.path("report");
        String hash = digest(canonical(result));
        var existing = mapper.find(run.id());
        if (existing != null) {
            if (!hash.equals(existing.payloadHash())) throw new IllegalStateException("本轮已提交过内容不同的报告；每轮只能有一份正式报告");
            return false;
        }
        if (result.path("schemaVersion").asInt() == 3 && (grading == null || !grading.usesV3(run))) {
            throw new IllegalArgumentException("本轮执行范围未启用 report-v3，请使用原报告契约");
        }
        String id = UUID.randomUUID().toString();
        LocalDateTime submittedAt = LocalDateTime.now(ZoneOffset.UTC);
        mapper.insertReport(new Report(id, run.id(), run.agentId(), result.path("schemaVersion").asInt(),
                report.path("reportType").asText(), report.path("title").asText(), report.path("conclusion").asText(), report.path("assessment").asText(),
                json.writeValueAsString(report.path("scope")), json.writeValueAsString(report.path("limitations")), originalEventId, hash, submittedAt));
        int ordinal = 0;
        for (var row : report.path("checks")) mapper.insertCheck(row(row, id, ordinal++, Check.class));
        ordinal = 0;
        for (var row : report.path("findings")) mapper.insertFinding(findingRow(row, id, ordinal++));
        ordinal = 0;
        for (var row : report.path("evidence")) mapper.insertEvidence(row(row, id, ordinal++, Evidence.class));
        ordinal = 0;
        if (patrolEvidence != null) patrolEvidence.capture(run, report);
        if (grading != null) grading.submitted(run, report.path("reportType").asText(), submittedAt);
        for (var row : report.path("actions")) mapper.insertAction(row(row, id, ordinal++, Action.class));
        return true;
    }

    private <T> T row(JsonNode input, String id, int ordinal, Class<T> type) {
        ObjectNode node = (ObjectNode) input.deepCopy();
        node.put("id", UUID.randomUUID().toString()).put("reportId", id).put("ordinal", ordinal);
        return json.treeToValue(node, type);
    }

    /** 问题行里的「问题引入人」结构（REQ-2c66af44）单独存成 JSON 文本；没填或填 null 时存空值。 */
    private Finding findingRow(JsonNode input, String id, int ordinal) {
        var introducer = input.path("introducer");
        String introducerJson = introducer.isObject() ? json.writeValueAsString(introducer) : null;
        ObjectNode node = (ObjectNode) input.deepCopy();
        node.remove("introducer");
        node.remove("risk");
        if (input.path("risk").isObject()) node.put("riskJson", json.writeValueAsString(input.path("risk")));
        node.put("id", UUID.randomUUID().toString()).put("reportId", id).put("ordinal", ordinal).put("introducerJson", introducerJson);
        return json.treeToValue(node, Finding.class);
    }

    /** 结构化报告（报告头的四类明细）；没有报告时返回 null。 */
    @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
    public JsonNode read(String runId) {
        var stored = mapper.find(runId);
        if (stored == null) return null;
        var report = json.createObjectNode();
        report.put("reportType", stored.reportType()).put("title", stored.title()).put("conclusion", stored.conclusion()).put("assessment", stored.assessment());
        report.set("scope", json.readTree(stored.scopeJson())); report.set("limitations", json.readTree(stored.limitationsJson()));
        report.set("checks", items(mapper.listCheck(stored.id())));
        report.set("findings", items(mapper.listFinding(stored.id())));
        report.set("evidence", items(mapper.listEvidence(stored.id())));
        report.set("actions", items(mapper.listAction(stored.id())));
        return report;
    }

    /** 本轮是否已有正式报告（消息上的报告卡片）。 */
    @Transactional(readOnly = true)
    public long count(String runId) {
        return runId == null ? 0 : mapper.countByRun(runId);
    }

    public int schemaVersion(String runId) {
        var stored = mapper.find(runId);
        return stored == null ? 2 : stored.schemaVersion();
    }

    /** 本轮报告里的发现（通报与工单摄取用）：返回 null 表示本轮没有正式报告。 */
    @Transactional(readOnly = true)
    public JsonNode findings(String runId) {
        var stored = mapper.find(runId);
        if (stored == null) return null;
        var result = json.createObjectNode();
        result.put("schemaVersion", stored.schemaVersion()).put("reportId", stored.id())
                .put("storedAt", stored.createdAt().toInstant(ZoneOffset.UTC).toString());
        result.put("reportType", stored.reportType()).put("assessment", stored.assessment())
                .put("title", stored.title()).put("conclusion", stored.conclusion());
        result.set("scope", json.readTree(stored.scopeJson()));
        result.set("limitations", json.readTree(stored.limitationsJson()));
        result.set("checks", items(mapper.listCheck(stored.id())));
        result.set("findings", items(mapper.listFinding(stored.id())));
        result.set("evidence", items(mapper.listEvidence(stored.id())));
        return result;
    }

    /** 工单详情只需要同一签名的发现和对应证据，不装载检查项、行动项或报告结论。 */
    @Transactional(readOnly = true)
    public JsonNode findingsForImpact(String runId, String reportId, String signature) {
        var stored = mapper.find(runId);
        if (stored == null || !stored.id().equals(reportId) || !"INSPECTION".equals(stored.reportType())) return null;
        var findings = mapper.listFinding(reportId).stream()
                .filter(row -> row.signature() != null && row.signature().strip().equals(signature))
                .toList();
        if (findings.isEmpty()) return null;
        Set<String> keys = new HashSet<>();
        for (var finding : findings) keys.add(finding.key());
        var evidence = mapper.listEvidence(reportId).stream()
                .filter(row -> "FINDING".equals(row.targetType()) && keys.contains(row.targetKey()))
                .toList();
        try {
            var report = json.createObjectNode().put("schemaVersion", stored.schemaVersion()).put("reportType", stored.reportType());
            report.set("scope", json.readTree(stored.scopeJson()));
            report.set("findings", items(findings));
            report.set("evidence", items(evidence));
            return report;
        } catch (tools.jackson.core.JacksonException ex) {
            // 影响说明只供阅读。旧报告解析失败不能让同一事务中的工单编辑回滚。
            log.warn("Cannot read patrol impact. reportId={}", reportId);
            return null;
        }
    }

    private JsonNode items(List<?> rows) {
        var items = json.createArrayNode();
        for (var row : rows) {
            ObjectNode node = json.valueToTree(row);
            for (String field : List.of("id", "reportId", "ordinal", "issueId")) node.remove(field);
            if (node.has("introducerJson")) {
                String introducer = node.path("introducerJson").asText(null);
                node.remove("introducerJson");
                if (introducer != null && !introducer.isBlank()) node.set("introducer", json.readTree(introducer));
            }
            if (node.has("riskJson")) {
                String risk = node.path("riskJson").asText(null);
                node.remove("riskJson");
                if (risk != null) node.set("risk", json.readTree(risk));
            }
            items.add(node);
        }
        return items;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public int deleteConversation(String conversationId) {
        return mapper.deleteCheckByConversation(conversationId) + mapper.deleteFindingByConversation(conversationId)
                + mapper.deleteEvidenceByConversation(conversationId) + mapper.deleteActionByConversation(conversationId)
                + mapper.deleteReportByConversation(conversationId);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public int deleteAgent(String agentId) {
        return mapper.deleteCheckByAgent(agentId) + mapper.deleteFindingByAgent(agentId) + mapper.deleteEvidenceByAgent(agentId)
                + mapper.deleteActionByAgent(agentId) + mapper.deleteReportByAgent(agentId);
    }

    private String canonical(JsonNode value) {
        if (value.isObject()) {
            var sorted = new TreeMap<String, JsonNode>(); value.properties().forEach(e -> sorted.put(e.getKey(), e.getValue()));
            var node = json.createObjectNode(); sorted.forEach((k, v) -> node.set(k, json.readTree(canonical(v))));
            return json.writeValueAsString(node);
        }
        if (value.isArray()) { var array = json.createArrayNode(); value.forEach(v -> array.add(json.readTree(canonical(v)))); return json.writeValueAsString(array); }
        return json.writeValueAsString(value);
    }

    private String digest(String value) {
        try { return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8))); }
        catch (java.security.NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
