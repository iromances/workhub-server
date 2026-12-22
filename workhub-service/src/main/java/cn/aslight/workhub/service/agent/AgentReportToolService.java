package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * MCP 工具 submit_report（REQ-c051a911）：模型把正式报告写成 JSON（结构见工位 .workhub/report-schema.json）后提交，
 * 平台读取工位目录内的文件、按 report-v2 / report-v3 校验后存档。每轮一份，重复提交内容相同则视为已提交，内容不同则拒绝。
 * 存档后：报告卡片显示在回复下方；轮次结束时按报告走巡检通报，已核实、未解决的 P0–P2 监测域问题自动建单（REQ-2c66af44 v2.2）。
 */
@Service
public class AgentReportToolService {
    /** 报告文件大小上限：结构化报告远小于此，超限说明文件内容不是报告。 */
    private static final long MAX_REPORT_BYTES = 2L * 1024 * 1024;
    @org.springframework.beans.factory.annotation.Autowired
    private cn.aslight.workhub.service.ops.grading.PatrolReportIntake grading;
    private final AgentMapper mapper;
    private final AgentRunStore store;
    private final AgentReportService reports;
    private final AgentWorkspaceService workspaces;
    private final ObjectMapper json;

    public AgentReportToolService(AgentMapper mapper, AgentRunStore store, AgentReportService reports,
                                  AgentWorkspaceService workspaces, ObjectMapper json) {
        this.mapper = mapper;
        this.store = store;
        this.reports = reports;
        this.workspaces = workspaces;
        this.json = json;
    }

    @Transactional
    public Map<String, Object> submitForChatTurn(String path) {
        var run = AgentChatRunLocator.requireRun(mapper, "submit_report");
        store.toolContext(run.id());
        if (path == null || path.isBlank()) throw new IllegalArgumentException("报告文件路径不能为空");
        JsonNode result = read(run.agentId(), path.trim(), grading != null && grading.usesV3(run));
        boolean created = reports.save(run, result, null);
        var report = result.path("report");
        var payload = new LinkedHashMap<String, Object>();
        payload.put("title", report.path("title").asText());
        payload.put("reportType", report.path("reportType").asText());
        payload.put("assessment", report.path("assessment").asText());
        payload.put("findings", report.path("findings").size());
        payload.put("verifiedFindings", countVerified(report));
        payload.put("path", path.trim());
        store.recordToolEvent(run.id(), "report:submitted", "REPORT_SUBMITTED", payload);
        if (created) {
            mapper.insertAudit(UUID.randomUUID().toString(), "REPORT", run.id(), "SUBMIT", run.requestedBy(),
                    json.writeValueAsString(Map.of("agentId", run.agentId(), "title", report.path("title").asText(),
                            "reportType", report.path("reportType").asText())), java.time.LocalDateTime.now(java.time.ZoneOffset.UTC));
        }
        Map<String, Object> outcome = new LinkedHashMap<>();
        outcome.put("accepted", true);
        outcome.put("alreadySubmitted", !created);
        outcome.put("runId", run.id());
        outcome.putAll(payload);
        outcome.put("note", note(created));
        return outcome;
    }

    /**
     * 返回给模型的说明：报告存档后的去向。数字员工没有预警级别，通报由巡检的通报策略决定（REQ-33693caf），
     * 这里不再提员工级预警，只说明自动建单。
     */
    static String note(boolean created) {
        return created ? "报告已存档：本轮回复下方会显示报告卡片；其中带稳定签名的 P0–P2 监测域问题会在本轮结束后自动在「需求管理 → 工单中心」建单。"
                : "本轮已提交过相同内容的报告，未重复存档。";
    }

    /** 读取并规范化：文件可以是完整的 report-v2 / report-v3 文档（含 schemaVersion），也可以只写 report 对象（平台补外层）。 */
    private JsonNode read(String agentId, String path, boolean useV3) {
        Path workspace = workspaces.workspaceRoot(agentId).toAbsolutePath().normalize();
        Path file = workspace.resolve(path).toAbsolutePath().normalize();
        if (!file.startsWith(workspace)) {
            throw new IllegalArgumentException("报告路径不在当前数字员工的工位目录内: " + path);
        }
        // 与交付物同一口径：只收普通文件，不存在、目录、符号链接一律拒绝（NOFOLLOW 不穿透符号链接）。
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("报告必须是工位目录内的普通文件（拒绝符号链接、目录或不存在的路径）: " + path);
        }
        String raw;
        try {
            long size = Files.size(file);
            if (size > MAX_REPORT_BYTES) throw new IllegalArgumentException("报告文件超过 2 MB 上限");
            raw = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new IllegalStateException("无法读取报告文件: " + path, ex);
        }
        JsonNode parsed;
        try {
            parsed = json.reader().with(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(raw.strip());
        } catch (RuntimeException ex) {
            throw new IllegalArgumentException("报告文件不是合法的 JSON（结构见工位 .workhub/report-schema.json）", ex);
        }
        if (!parsed.isObject()) throw new IllegalArgumentException("报告必须是 JSON 对象（结构见工位 .workhub/report-schema.json）");
        if (parsed.has("report") || parsed.has("schemaVersion")) return parsed;
        var wrapped = json.createObjectNode();
        wrapped.put("schemaVersion", useV3 ? 3 : 2).put("type", "RESULT");
        wrapped.set("report", parsed);
        return wrapped;
    }

    private static int countVerified(JsonNode report) {
        int count = 0;
        for (var finding : report.path("findings")) {
            if ("VERIFIED".equals(finding.path("verificationStatus").asText())) count++;
        }
        return count;
    }
}
