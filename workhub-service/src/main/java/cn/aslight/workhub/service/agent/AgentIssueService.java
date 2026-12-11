package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentIssueMapper;
import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.agent.AgentReportMapper;
import cn.aslight.workhub.model.agent.AgentIssueEntity;
import cn.aslight.workhub.model.agent.AgentIssueResponse;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.agent.AgentRunSpec;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * REQ-4d361388：巡检问题工单域。同一员工内按签名跨轮聚合（REQ-c051a911 起 (agent_id, signature) 唯一）：复发更新观测不重建；
 * FIXED 后再出现自动重开；状态机 OPEN→ANALYZED→FIXING→PENDING_REVIEW→TESTING→FIXED（拒绝回开放）。
 * 摄取来源是本轮提交的正式报告（巡检类报告里已核实的 P0–P2 发现）。
 */
@Service
public class AgentIssueService {
    public static final Set<String> DOMAINS = Set.of("SYSTEM_ALERT", "BUSINESS_MONITOR", "ACCOUNTING");
    public static final Set<String> TERMINAL = Set.of("OPEN", "ANALYZED", "FIXING", "PENDING_REVIEW", "TESTING", "FIXED", "REJECTED", "CLOSED");
    /** 对话内手动建单的域值：非巡检摄取三域，标记工单来自数字员工会话（create_issue 工具，REQ-5e0a9e11 T-13）。 */
    public static final String CHAT_ISSUE_DOMAIN = "CHAT";
    private static final String INGESTED = "report:issues-ingested";

    private AgentReportMapper reportMapper;
    @Autowired
    public void setReportMapper(AgentReportMapper mapper) { this.reportMapper = mapper; }
    private AgentReportService reports;
    @Autowired
    public void setReports(AgentReportService service) { this.reports = service; }
    private final AgentIssueMapper issues;
    private final AgentMapper mapper;
    private final ObjectMapper json;

    public AgentIssueService(AgentIssueMapper issues, AgentMapper mapper, ObjectMapper json) {
        this.issues = issues;
        this.mapper = mapper;
        this.json = json;
    }

    /** 轮次完成后摄取正式报告里的巡检问题：按签名聚合；FIXED 复现自动重开。同一轮次只摄取一次。 */
    @Transactional
    public void ingest(String runId) {
        var run = mapper.lockRun(runId);
        if (run == null || !"COMPLETED".equals(run.status())) return;
        if (mapper.findEventByKey(runId, INGESTED) != null || reports == null) return;
        var report = reports.findings(runId);
        if (report == null) return;
        var result = json.createObjectNode();
        result.put("schemaVersion", 2);
        result.set("report", report);
        JsonNode problems = AgentReportContract.problems(result);
        var seen = new ArrayList<String>();
        if (problems.isArray()) {
            for (JsonNode problem : problems) {
                String signature = ingestOne(run, problem);
                if (signature == null) continue;
                seen.add(signature);
                var issue = issues.findBySignature(run.agentId(), signature);
                if (reportMapper != null && issue != null) reportMapper.linkIssue(run.id(), signature, issue.id());
            }
        }
        if (completeCoverage(report)) markUnseen(run.agentId(), run.id(), seen);
        mapper.insertEvent(new cn.aslight.workhub.model.agent.AgentEventEntity(UUID.randomUUID().toString(), runId,
                INGESTED, mapper.nextEventOrdinal(runId), "REPORT_ISSUES_INGESTED",
                json.writeValueAsString(java.util.Map.of("ingested", seen.size())), "agent-runtime", LocalDateTime.now(ZoneOffset.UTC)));
    }

    /** 覆盖完整（结论可信、无未验证事项、检查项都有结论）时才累计“未复现轮数”。 */
    private boolean completeCoverage(JsonNode report) {
        if ("INCONCLUSIVE".equals(report.path("assessment").asText()) || !report.path("limitations").isEmpty() || report.path("checks").isEmpty()) return false;
        for (var check : report.path("checks")) if (!Set.of("PASS", "FAIL", "NOT_APPLICABLE").contains(check.path("outcome").asText())) return false;
        return true;
    }

    /** 摄取一条发现；@return 入库用的签名（截断到 200 字符），发现不合规时返回 null。 */
    private String ingestOne(AgentRunEntity run, JsonNode problem) {
        String domain = text(problem, "domain");
        String signature = text(problem, "signature");
        String title = text(problem, "title");
        String severity = text(problem, "severity");
        if (!DOMAINS.contains(domain) || signature.isBlank() || title.isBlank()
                || !Set.of("P0", "P1", "P2").contains(severity)) return null;
        signature = signature.length() > 200 ? signature.substring(0, 200) : signature;
        title = title.length() > 500 ? title.substring(0, 500) : title;
        var existing = issues.findBySignature(run.agentId(), signature);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        if (existing == null) {
            var entity = new AgentIssueEntity(UUID.randomUUID().toString(), run.agentId(),
                    scopeLine(run), scopeEnvironment(run), domain, signature, title, severity, "ANALYZED",
                    json.writeValueAsString(analysisOf(problem)), json.writeValueAsString(evidenceOf(problem, run)),
                    null, null, null, run.id(), run.id(), now, now, 1, 0, 0, 0, now, now);
            issues.insert(entity);
            mapper.insertAudit(UUID.randomUUID().toString(), "ISSUE", entity.id(), "CREATE", "agent-runtime",
                    json.writeValueAsString(java.util.Map.of("title", title, "severity", severity, "domain", domain)), now);
            return signature;
        }
        // 同一轮次里已按该签名建过单（如对话内 create_issue）：不重复累计。
        if (run.id().equals(existing.lastRunId())) return signature;
        // 复发：更新观测；FIXED/TESTING 后再出现自动重开（修复无效信号）。
        boolean reopen = Set.of("FIXED", "CLOSED").contains(existing.status());
        var updated = new AgentIssueEntity(existing.id(), existing.agentId(),
                existing.businessLineCode(), existing.environmentCode(), existing.domain(), existing.signature(),
                title, severity, reopen ? "OPEN" : existing.status(),
                hasAnalysis(problem) ? json.writeValueAsString(analysisOf(problem)) : existing.analysisJson(),
                json.writeValueAsString(evidenceOf(problem, run)), existing.fixJson(), existing.reviewJson(),
                existing.deployJson(), existing.firstRunId(), run.id(), existing.firstSeenAt(), now,
                existing.occurrenceCount() + 1, 0, existing.reopenCount() + (reopen ? 1 : 0), existing.version(),
                existing.createdAt(), now);
        if (issues.updateObservation(updated) != 1) throw new IllegalStateException("工单观测更新冲突: " + existing.id());
        if (reopen) {
            mapper.insertAudit(UUID.randomUUID().toString(), "ISSUE", existing.id(), "REOPEN", "agent-runtime",
                    json.writeValueAsString(java.util.Map.of("reason", "已修复问题再次出现", "reopenCount", existing.reopenCount() + 1)), now);
        }
        return signature;
    }

    /** 本轮未出现且仍开放的工单：累计未复现轮数（不自动关闭）。 */
    private void markUnseen(String agentId, String runId, List<String> seen) {
        for (var issue : issues.list(null, null, null, null, agentId, null, 500)) {
            if (!Set.of("OPEN", "ANALYZED", "REJECTED").contains(issue.status())) continue;
            if (seen.contains(issue.signature()) || runId.equals(issue.lastRunId())) continue;
            LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
            var updated = new AgentIssueEntity(issue.id(), issue.agentId(),
                    issue.businessLineCode(), issue.environmentCode(), issue.domain(), issue.signature(),
                    issue.title(), issue.severity(), issue.status(), issue.analysisJson(), issue.evidenceJson(),
                    issue.fixJson(), issue.reviewJson(), issue.deployJson(), issue.firstRunId(), issue.lastRunId(),
                    issue.firstSeenAt(), issue.lastSeenAt(), issue.occurrenceCount(), issue.unseenRounds() + 1,
                    issue.reopenCount(), issue.version(), issue.createdAt(), now);
            try { issues.updateObservation(updated); } catch (RuntimeException ignored) { }
        }
    }

    /** 对话内手动建单（REQ-5e0a9e11 T-13 create_issue）的结果：created=false 表示签名命中既有工单（entity 为既有记录）。 */
    public record ManualIssueResult(boolean created, AgentIssueEntity issue) {
    }

    /**
     * 对话内手动建单——签名去重与结构化摄取同口径（同一员工内 signature 唯一）；字段口径照摄取路径
     * （标题截断 500、签名截断 200、初始状态 ANALYZED）；description 落证据摘要。
     */
    @Transactional
    public ManualIssueResult createForChatRun(AgentRunEntity run, String title, String severity,
                                              String description, String signature) {
        String safeTitle = title == null ? "" : title.strip();
        if (safeTitle.isEmpty()) throw new IllegalArgumentException("工单标题不能为空");
        if (safeTitle.length() > 500) safeTitle = safeTitle.substring(0, 500);
        if (!Set.of("P0", "P1", "P2").contains(severity)) {
            throw new IllegalArgumentException("严重级别必须为 P0、P1 或 P2");
        }
        String safeDescription = description == null ? "" : description.strip();
        if (safeDescription.length() > 4000) safeDescription = safeDescription.substring(0, 4000);
        // 签名缺省按标题派生：同名工单自然去重，与摄取路径“同签名聚合”口径一致。
        String effective = signature == null || signature.isBlank() ? "chat:" + hash(safeTitle) : signature.strip();
        if (effective.length() > 200) effective = effective.substring(0, 200);
        var existing = issues.findBySignature(run.agentId(), effective);
        if (existing != null) return new ManualIssueResult(false, existing);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        var entity = new AgentIssueEntity(UUID.randomUUID().toString(), run.agentId(),
                scopeLine(run), scopeEnvironment(run), CHAT_ISSUE_DOMAIN, effective, safeTitle, severity, "ANALYZED",
                json.writeValueAsString(new AgentIssueResponse.Analysis("", "", "", "", "", List.of())),
                json.writeValueAsString(new AgentIssueResponse.Evidence(safeDescription, List.of(run.id()), "")),
                null, null, null, run.id(), run.id(), now, now, 1, 0, 0, 0, now, now);
        issues.insert(entity);
        mapper.insertAudit(UUID.randomUUID().toString(), "ISSUE", entity.id(), "CREATE", "agent-runtime",
                json.writeValueAsString(java.util.Map.of("title", safeTitle, "severity", severity,
                        "domain", CHAT_ISSUE_DOMAIN, "source", "chat")), now);
        return new ManualIssueResult(true, entity);
    }

    private static String hash(String value) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    public AgentIssueResponse detail(String id) {
        var issue = issues.find(id);
        if (issue == null) throw new IllegalArgumentException("工单不存在");
        return response(issue);
    }

    public List<AgentIssueResponse> list(String status, String domain, String severity,
                                         String businessLineCode, String agentId, String runId, int limit) {
        int size = Math.min(Math.max(limit, 1), 500);
        return issues.list(status, domain, severity, businessLineCode, agentId, runId, size)
                .stream().map(this::response).toList();
    }

    public AgentIssueResponse response(AgentIssueEntity entity) {
        return new AgentIssueResponse(entity.id(), entity.agentId(), entity.businessLineCode(),
                entity.environmentCode(), entity.domain(), entity.signature(), entity.title(), entity.severity(),
                entity.status(), parse(entity.analysisJson(), AgentIssueResponse.Analysis.class),
                parse(entity.evidenceJson(), AgentIssueResponse.Evidence.class),
                parse(entity.fixJson(), AgentIssueResponse.Fix.class),
                parse(entity.reviewJson(), AgentIssueResponse.Review.class),
                parse(entity.deployJson(), AgentIssueResponse.Deploy.class),
                entity.firstRunId(), entity.lastRunId(), entity.firstSeenAt(), entity.lastSeenAt(),
                entity.occurrenceCount(), entity.unseenRounds(), entity.reopenCount(), entity.version(),
                entity.createdAt(), entity.updatedAt());
    }

    private <T> T parse(String value, Class<T> type) {
        if (value == null || value.isBlank()) return null;
        try { return json.readValue(value, type); } catch (RuntimeException ex) { return null; }
    }

    private AgentIssueResponse.Analysis analysisOf(JsonNode problem) {
        JsonNode node = problem.path("analysis");
        List<AgentIssueResponse.RepoRef> repos = new ArrayList<>();
        for (JsonNode repo : node.path("repos")) {
            repos.add(new AgentIssueResponse.RepoRef(text(repo, "system"), text(repo, "repository"), text(repo, "path")));
        }
        return new AgentIssueResponse.Analysis(text(node, "codeLocation"), text(node, "repro"),
                text(node, "rootCause"), text(node, "impactVerification"), text(node, "fixDirection"), List.copyOf(repos));
    }

    private boolean hasAnalysis(JsonNode problem) {
        JsonNode node = problem.path("analysis");
        return !text(node, "rootCause").isBlank() || !text(node, "codeLocation").isBlank();
    }

    private AgentIssueResponse.Evidence evidenceOf(JsonNode problem, AgentRunEntity run) {
        return new AgentIssueResponse.Evidence(text(problem, "evidence"), List.of(run.id()), text(problem, "window"));
    }

    /** 工单的业务线与环境取本轮授权范围的首个（报告发现本身不带环境）。 */
    private String scopeLine(AgentRunEntity run) {
        var scopes = scopes(run);
        return scopes.isEmpty() ? "" : scopes.getFirst().businessLineCode();
    }

    private String scopeEnvironment(AgentRunEntity run) {
        var scopes = scopes(run);
        return scopes.isEmpty() ? "" : scopes.getFirst().environmentCode();
    }

    private List<cn.aslight.workhub.model.agent.AgentScope> scopes(AgentRunEntity run) {
        try {
            return json.readValue(run.specificationJson(), AgentRunSpec.class).scopes();
        } catch (RuntimeException ex) { return List.of(); }
    }

    private static String text(JsonNode node, String field) {
        var value = node.path(field);
        return value.isString() ? value.asText() : "";
    }
}
