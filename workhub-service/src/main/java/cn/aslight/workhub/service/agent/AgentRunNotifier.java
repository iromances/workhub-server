package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentEventEntity;
import cn.aslight.workhub.model.agent.AgentRunSpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * REQ-8537152e 巡检通报路由：轮次完成且提交过正式报告时，把发现交给巡检的通报策略——发现所在业务线与环境配了该级别的策略，
 * 就按策略发给值班人，静默期内不重复通报，判定已解决的发一次恢复通知。
 * REQ-33693caf：数字员工没有预警级别、预警方式与预警机器人，通报只由巡检的通报策略决定；没有策略覆盖的发现、
 * 轮次没有明确业务线（范围为空）、路由开关关闭时都不通报。通报失败只记日志与审计，不影响轮次结果。
 */
@Service
public class AgentRunNotifier {
    @org.springframework.beans.factory.annotation.Autowired
    private cn.aslight.workhub.service.collaboration.PatrolEvidence patrolEvidence;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private cn.aslight.workhub.service.ops.PatrolAlertRouting patrolRouting;
    private static final Logger log = LoggerFactory.getLogger(AgentRunNotifier.class);
    private static final String MARKER = "report:notified";
    private final AgentMapper mapper;
    private final AgentReportService reports;
    private final ObjectMapper json;

    public AgentRunNotifier(AgentMapper mapper, AgentReportService reports, ObjectMapper json) {
        this.mapper = mapper;
        this.reports = reports;
        this.json = json;
    }

    public void notifyCompletion(String runId) {
        // 巡检刚结束时连接池可能被 CLI 的密集查询瞬时占满，短退避重试避免瞬态拿不到连接。
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                if (attempt > 1) Thread.sleep(2000L * attempt);
                if (notifyOnce(runId)) return;
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return;
            } catch (RuntimeException ex) {
                if (attempt == 3) {
                    String reason = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                    log.warn("Agent run notification failed. runId={}, reason={}", runId, reason);
                    auditQuietly(runId, "NOTIFY_FAILED", Map.of("reason", abbreviate(reason, 1500)));
                }
            }
        }
    }

    /** @return true=已通知或无需通知。同一轮次只处理一次（report:notified 事件幂等）。 */
    private boolean notifyOnce(String runId) {
        var run = mapper.findRun(runId);
        if (run == null || !"COMPLETED".equals(run.status())) return true;
        if (mapper.findEventByKey(runId, MARKER) != null) return true;
        AgentDefinitionEntity agent = mapper.findAgent(run.agentId());
        if (agent == null) return true;
        JsonNode report = reports.findings(runId);
        if (report == null) {
            mark(runId);
            return true;
        }
        var scopes = json.readValue(run.specificationJson(), AgentRunSpec.class).scopes();
        if (patrolRouting == null || !patrolRouting.enabled() || scopes.isEmpty()) {
            mark(runId);
            return true;
        }
        // 业务线与环境取本轮范围的首项，与巡检自动建单的口径一致。
        String scopeLine = scopes.getFirst().businessLineCode();
        String scopeEnvironment = scopes.getFirst().environmentCode();
        var routed = new ArrayList<JsonNode>();
        var recovered = new ArrayList<JsonNode>();
        for (var finding : report.path("findings")) {
            boolean resolved = "RESOLVED".equals(finding.path("disposition").asText());
            boolean verified = "VERIFIED".equals(finding.path("verificationStatus").asText());
            if (resolved && verified) recovered.add(finding);
            if (resolved || !verified) continue;
            if (patrolEvidence != null && !patrolEvidence.permits(runId, finding.path("key").asText(), "ALERT")) continue;
            if (patrolRouting.covers(scopeLine, scopeEnvironment, finding.path("severity").asText())) routed.add(finding);
        }
        routeQuietly(runId, agent.name(), scopeLine, scopeEnvironment, routed, recovered);
        mark(runId);
        return true;
    }

    /** 有通报策略的发现按策略路由；已核实且判定已解决的发现发恢复通知。路由出错只记日志与审计，不影响其余通知。 */
    private void routeQuietly(String runId, String agentName, String businessLineCode,
                              String environmentCode, List<JsonNode> routed, List<JsonNode> recovered) {
        for (var finding : routed) {
            String key = finding.path("key").asText();
            try {
                cn.aslight.workhub.service.ops.PatrolAlertRouting.Result result =
                        patrolRouting.alert(runId, agentName, businessLineCode, environmentCode, finding);
                if (!result.sent()) continue;
                Map<String, Object> audit = new java.util.LinkedHashMap<>();
                audit.put("routed", true);
                audit.put("inboxRecipients", result.inboxRecipients());
                audit.put("wecom", result.wecom());
                audit.put("title", finding.path("title").asText(""));
                if (result.note() != null) audit.put("recipientsNote", result.note());
                auditQuietly(runId, "NOTIFIED", audit);
                if (patrolEvidence == null) continue;
                if (result.inboxRecipients() > 0) patrolEvidence.receipt(runId, key, "INBOX", "SENT", null);
                patrolEvidence.receipt(runId, key, "WECOM", result.wecom(), null);
            } catch (RuntimeException ex) {
                String reason = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                log.warn("Patrol alert routing failed. runId={}, key={}, reason={}", runId, key, reason);
                auditQuietly(runId, "PATROL_ROUTE_FAILED", Map.of("key", key, "reason", abbreviate(reason, 500)));
            }
        }
        for (var finding : recovered) {
            try {
                patrolRouting.recover(runId, agentName, businessLineCode, environmentCode, finding);
            } catch (RuntimeException ex) {
                log.warn("Patrol recovery notice failed. runId={}, reason={}", runId, ex.getMessage());
            }
        }
    }

    private void mark(String runId) {
        mapper.insertEvent(new AgentEventEntity(UUID.randomUUID().toString(), runId, MARKER, mapper.nextEventOrdinal(runId),
                "REPORT_NOTIFIED", "{}", "agent-runtime", LocalDateTime.now(ZoneOffset.UTC)));
    }

    private void auditQuietly(String runId, String action, Map<String, Object> payload) {
        try {
            mapper.insertAudit(UUID.randomUUID().toString(), "RUN", runId, action, "agent-runtime",
                    json.writeValueAsString(payload), LocalDateTime.now(ZoneOffset.UTC));
        } catch (RuntimeException ignored) {
            // 审计写入失败时仅保留日志。
        }
    }

    private static String abbreviate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
