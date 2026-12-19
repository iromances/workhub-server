package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.integration.wecom.WecomRobotMessageSender;
import cn.aslight.workhub.integration.wecom.WecomRobotSendResult;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentEventEntity;
import cn.aslight.workhub.model.agent.AgentRunSpec;
import cn.aslight.workhub.model.system.UserOptionResponse;
import cn.aslight.workhub.service.notification.NotificationService;
import cn.aslight.workhub.service.payment.PaymentCryptoService;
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
 * REQ-172f8541 数字员工巡检通知；REQ-2020a468 升级为按 Agent 配置驱动；REQ-c051a911 改为依据本轮提交的正式报告：
 * 轮次完成且报告含未解决、已核实、级别不低于员工预警级别的发现时，按预警方式分发——
 * INBOX 站内信（本轮授权范围各业务线成员，每轮至多一次，dedupe=轮次 ID）与 WECOM 企微机器人
 * （员工级预警地址，AES 密文存储、发送前解密）。渠道间独立成败；通知失败仅记日志与审计，不影响轮次结果。
 * REQ-8537152e：通报路由开关开启且发现所在业务线配了该级别的通报策略时，这条发现改按策略发给值班人，
 * 不受员工预警级别与预警渠道限制，静默期内不重复通报，判定已解决的发现发恢复通知；其余发现仍按员工配置处理。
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
    private final UserMapper users;
    private final NotificationService notifications;
    private final WecomRobotMessageSender wecom;
    private final PaymentCryptoService crypto;
    private final ObjectMapper json;

    public AgentRunNotifier(AgentMapper mapper, AgentReportService reports, UserMapper users, NotificationService notifications,
                            WecomRobotMessageSender wecom, PaymentCryptoService crypto, ObjectMapper json) {
        this.mapper = mapper;
        this.reports = reports;
        this.users = users;
        this.notifications = notifications;
        this.wecom = wecom;
        this.crypto = crypto;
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
        var config = json.readValue(agent.configurationJson(), AgentConfiguration.class);
        var scopes = json.readValue(run.specificationJson(), AgentRunSpec.class).scopes();
        // 业务线与环境取本轮授权范围的首项，与巡检自动建单的口径一致。
        boolean routing = patrolRouting != null && patrolRouting.enabled() && !scopes.isEmpty();
        String scopeLine = scopes.isEmpty() ? null : scopes.getFirst().businessLineCode();
        String scopeEnvironment = scopes.isEmpty() ? null : scopes.getFirst().environmentCode();
        var hits = new ArrayList<JsonNode>();
        var routed = new ArrayList<JsonNode>();
        var recovered = new ArrayList<JsonNode>();
        for (var finding : report.path("findings")) {
            boolean resolved = "RESOLVED".equals(finding.path("disposition").asText());
            boolean verified = "VERIFIED".equals(finding.path("verificationStatus").asText());
            if (routing && resolved && verified) recovered.add(finding);
            if (resolved || !verified) continue;
            if (patrolEvidence != null && !patrolEvidence.permits(runId, finding.path("key").asText(), "ALERT")) continue;
            if (routing && patrolRouting.covers(scopeLine, scopeEnvironment, finding.path("severity").asText())) routed.add(finding);
            else if (levelHit(finding.path("severity").asText(), config.alertLevel())) hits.add(finding);
        }
        if (routing) routeQuietly(runId, agent, config.name(), scopeLine, scopeEnvironment, routed, recovered);
        if (hits.isEmpty()) {
            mark(runId);
            return true;
        }
        String title = "[数字员工报告] " + config.name() + "·" + abbreviate(report.path("title").asText(""), 30);
        String content = content(hits);
        if (config.alertChannels().contains("INBOX")) {
            int count=sendInbox(runId, scopes, title, content);
            if (patrolEvidence!=null) for (var hit:hits)
                patrolEvidence.receipt(runId,hit.path("key").asText(),"INBOX",count>0?"SENT":"NO_RECIPIENT",null);
        }
        if (config.alertChannels().contains("WECOM")) {
            String outcome=sendWecom(runId, agent, title, content);
            if (patrolEvidence!=null) for (var hit:hits)
                patrolEvidence.receipt(runId,hit.path("key").asText(),"WECOM",outcome,null);
        }
        mark(runId);
        return true;
    }

    /** REQ-8537152e：有通报策略的发现按策略路由；已核实且判定已解决的发现发恢复通知。路由出错只记日志与审计，不影响其余通知。 */
    private void routeQuietly(String runId, AgentDefinitionEntity agent, String agentName, String businessLineCode,
                              String environmentCode, List<JsonNode> routed, List<JsonNode> recovered) {
        for (var finding : routed) {
            String key = finding.path("key").asText();
            try {
                cn.aslight.workhub.service.ops.PatrolAlertRouting.Result result =
                        patrolRouting.alert(runId, agentName, businessLineCode, environmentCode, finding, webhookUrl(agent));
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

    /** 员工级预警企微机器人地址（发送前解密）；未配置返回 null，调用方改用系统级机器人。 */
    private String webhookUrl(AgentDefinitionEntity agent) {
        String stored = agent.alertWebhook();
        if (stored == null) return null;
        return stored.startsWith(AgentWorkbenchService.WEBHOOK_CIPHER_PREFIX)
                ? crypto.decrypt(stored.substring(AgentWorkbenchService.WEBHOOK_CIPHER_PREFIX.length())) : stored;
    }

    /** 达到预警条件的发现：未解决、已核实，且级别不低于员工的预警级别。 */
    static boolean alerting(JsonNode finding, String alertLevel) {
        return !"RESOLVED".equals(finding.path("disposition").asText())
                && "VERIFIED".equals(finding.path("verificationStatus").asText())
                && levelHit(finding.path("severity").asText(), alertLevel);
    }

    /** 发现级别是否不低于配置的预警级别：P0 总是命中；P1 在预警级别为 P1/P2 时命中；P2 仅在预警级别为 P2 时命中。 */
    static boolean levelHit(String severity, String alertLevel) {
        if ("P0".equals(severity)) return true;
        if ("P1".equals(severity)) return "P1".equals(alertLevel) || "P2".equals(alertLevel);
        return "P2".equals(severity) && "P2".equals(alertLevel);
    }

    /** 通知正文：每条命中发现独立成行（级别、标题、分析、建议），不附证据全文。 */
    private static String content(List<JsonNode> hits) {
        var text = new StringBuilder();
        int index = 0;
        for (var finding : hits) {
            text.append(++index).append(". 【").append(finding.path("severity").asText()).append("】")
                    .append(finding.path("title").asText()).append('\n');
            String analysis = finding.path("analysis").asText("");
            if (!analysis.isBlank()) text.append("   分析：").append(abbreviate(analysis, 300)).append('\n');
            String recommendation = finding.path("recommendation").asText("");
            if (!recommendation.isBlank()) text.append("   建议：").append(abbreviate(recommendation, 200)).append('\n');
        }
        return abbreviate(text.toString().strip(), 1000);
    }

    private void mark(String runId) {
        mapper.insertEvent(new AgentEventEntity(UUID.randomUUID().toString(), runId, MARKER, mapper.nextEventOrdinal(runId),
                "REPORT_NOTIFIED", "{}", "agent-runtime", LocalDateTime.now(ZoneOffset.UTC)));
    }

    private int sendInbox(String runId, List<cn.aslight.workhub.model.agent.AgentScope> scopes, String title, String content) {
        int sent = 0;
        for (var scope : scopes) {
            for (String recipient : recipients(scope.businessLineCode())) {
                notifications.createSystemNotification(recipient, "AGENT_PATROL", title, content,
                        scope.businessLineCode(), scope.environmentCode(), "AGENT_RUN:" + runId);
                sent++;
            }
        }
        if (sent > 0) {
            mapper.insertAudit(UUID.randomUUID().toString(), "RUN", runId, "NOTIFIED", "agent-runtime",
                    json.writeValueAsString(Map.of("recipients", sent, "title", title)), LocalDateTime.now(ZoneOffset.UTC));
        }
        return sent;
    }

    /** 企微机器人：员工级地址密文存储，发送前解密；无地址跳过、失败记审计，均不重试、不影响其他渠道。 */
    private String sendWecom(String runId, AgentDefinitionEntity agent, String title, String content) {
        String stored = agent.alertWebhook();
        if (stored == null) {
            auditQuietly(runId, "WEBHOOK_SKIPPED", Map.of("reason", "员工未配置预警企微机器人地址"));
            return "SKIPPED";
        }
        String webhookUrl = webhookUrl(agent);
        String text = "## " + title + "\n" + content;
        try {
            WecomRobotSendResult outcome = wecom.sendTo(webhookUrl, text);
            if (outcome.sent()) {
                auditQuietly(runId, "WEBHOOK_SENT", Map.of("errcode", outcome.errcode(), "contentLength", text.length()));
            } else {
                auditQuietly(runId, "WEBHOOK_FAILED", Map.of("errcode", outcome.errcode(), "reason", abbreviate(outcome.errmsg(), 500)));
            }
            return outcome.sent()?"SENT":"FAILED";
        } catch (RuntimeException ex) {
            String reason = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            auditQuietly(runId, "WEBHOOK_FAILED", Map.of("reason", abbreviate(reason, 500)));
            return "UNKNOWN";
        }
    }

    private void auditQuietly(String runId, String action, Map<String, Object> payload) {
        try {
            mapper.insertAudit(UUID.randomUUID().toString(), "RUN", runId, action, "agent-runtime",
                    json.writeValueAsString(payload), LocalDateTime.now(ZoneOffset.UTC));
        } catch (RuntimeException ignored) {
            // 审计写入失败时仅保留日志。
        }
    }

    private List<String> recipients(String businessLineCode) {
        List<String> members = users.findBusinessLineMembers(businessLineCode).stream()
                .map(UserOptionResponse::userName)
                .filter(name -> name != null && !name.isBlank())
                .distinct()
                .toList();
        return members.isEmpty() ? List.of("admin") : members;
    }

    private static String abbreviate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
