package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketMapper;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.service.ops.signal.SignalBinding;
import org.springframework.dao.DuplicateKeyException;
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
import java.util.HashMap;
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
    private static final String CLAIM = "report:notification-claimed";
    private final IterationTicketMapper tickets;
    private final SignalBinding signalBinding;
    private final AgentMapper mapper;
    private final AgentReportService reports;
    private final ObjectMapper json;

    public AgentRunNotifier(AgentMapper mapper, AgentReportService reports, ObjectMapper json,
                            IterationTicketMapper tickets, SignalBinding signalBinding) {
        this.tickets = tickets;
        this.signalBinding = signalBinding;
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
        if (mapper.findEventByKey(runId, MARKER) != null || mapper.findEventByKey(runId, CLAIM) != null) return true;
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
        // 老的摄取事件没有决定，不能重放历史通知。受理失败时不能改走另一条通报路径。
        var committed = mapper.findEventByKey(runId, PatrolReportAction.EVENT_KEY);
        if (committed == null) return true;
        var findings = new HashMap<String, JsonNode>();
        for (var finding : report.path("findings")) findings.put(finding.path("key").asText(), finding);
        var routes = new ArrayList<Route>();
        Map<String, SignalBinding.Target> signals = null;
        for (var action : PatrolReportAction.read(committed, json)) {
            JsonNode finding = findings.get(action.key());
            if (!scopes.contains(action.scope()) || !action.matches(finding)) continue;
            if (patrolEvidence != null && !patrolEvidence.permits(runId, action.key(), "ALERT")) continue;
            if (action.incidentId() != null) {
                if (signals == null) signals = signalBinding.targets(run);
                var target = signals.get(action.key());
                if (target == null || target.incidentId() != action.incidentId() || !target.scope().equals(action.scope())
                        || target.classify(report, finding, LocalDateTime.now(ZoneOffset.UTC)).outcome() != action.outcome()) continue;
            }
            if (current(action, run)) routes.add(new Route(action, finding));
        }
        if (!routes.isEmpty()) {
            if (!claim(runId)) return true;
            for (var route : routes) routeQuietly(runId, agent.name(), route.action(), route.finding());
        }
        mark(runId);
        return true;
    }

    private record Route(PatrolReportAction action, JsonNode finding) {}

    private boolean current(PatrolReportAction action, AgentRunEntity run) {
        String line = action.scope().businessLineCode();
        String environment = action.scope().environmentCode();
        var ticket = tickets.findActivePatrol(line, environment, action.signature());
        if (action.outcome() == FindingDecision.Outcome.RESOLVED) {
            return action.observedAt() != null && (ticket == null || ticket.getLastSeenAt() == null
                    || !action.observedAt().isBefore(ticket.getLastSeenAt()));
        }
        if (action.outcome() != FindingDecision.Outcome.OPEN) return false;
        if (action.ticketId() != null && (ticket == null || !action.ticketId().equals(ticket.getId())
                || !run.id().equals(ticket.getSourceRunId()) || !action.severity().equals(ticket.getSeverity()))) return false;
        return patrolRouting.covers(line, environment, action.severity());
    }

    /** 先用轮次事件唯一键抢占，再触达外部渠道。同一轮次并发重放时只有一个发送者。 */
    private boolean claim(String runId) {
        try {
            mapper.insertEvent(new AgentEventEntity(UUID.randomUUID().toString(), runId, CLAIM, mapper.nextEventOrdinal(runId),
                    "REPORT_NOTIFICATION_CLAIMED", "{}", "agent-runtime", LocalDateTime.now(ZoneOffset.UTC)));
            return true;
        } catch (DuplicateKeyException ex) {
            if (mapper.findEventByKey(runId, CLAIM) != null) return false;
            throw ex; // 与其他轮次事件的序号冲突，交给外层重新取号
        }
    }

    /** 单条通报失败只记审计，不影响同报告的其余发现。 */
    private void routeQuietly(String runId, String agentName, PatrolReportAction action, JsonNode finding) {
        String key = action.key();
        String line = action.scope().businessLineCode();
        String environment = action.scope().environmentCode();
        try {
            if (action.outcome() == FindingDecision.Outcome.RESOLVED) {
                patrolRouting.recover(runId, agentName, line, environment, finding, action.observedAt());
                return;
            }
            var result = patrolRouting.alert(runId, agentName, line, environment, finding);
            if (!result.sent()) return;
            Map<String, Object> audit = new java.util.LinkedHashMap<>();
            audit.put("routed", true);
            audit.put("inboxRecipients", result.inboxRecipients());
            audit.put("wecom", result.wecom());
            audit.put("title", finding.path("title").asText(""));
            if (result.note() != null) audit.put("recipientsNote", result.note());
            auditQuietly(runId, "NOTIFIED", audit);
            if (patrolEvidence == null) return;
            if (result.inboxRecipients() > 0) patrolEvidence.receipt(runId, key, "INBOX", "SENT", null);
            patrolEvidence.receipt(runId, key, "WECOM", result.wecom(), null);
        } catch (RuntimeException ex) {
            String reason = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            log.warn("Patrol alert routing failed. runId={}, key={}, reason={}", runId, key, reason);
            auditQuietly(runId, "PATROL_ROUTE_FAILED", Map.of("key", key, "reason", abbreviate(reason, 500)));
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
