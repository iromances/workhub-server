package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.dao.ops.PatrolAlertStateMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketMapper;
import cn.aslight.workhub.model.ops.NotifyPolicyEntity;
import cn.aslight.workhub.model.ops.OncallRole;
import cn.aslight.workhub.model.ops.PatrolAlertStateEntity;
import cn.aslight.workhub.model.system.UserOptionResponse;
import cn.aslight.workhub.model.ticket.IterationTicketEntity;
import cn.aslight.workhub.service.ops.grading.PatrolGradingSettings;
import cn.aslight.workhub.service.project.BusinessLineNames;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/** 普通巡检仅发送已核实的 P0 首报和仍然逾期的提醒。受管处置接管后不再从这里投递。 */
@Service
public class PatrolAlertRouting {
    private static final Logger log = LoggerFactory.getLogger(PatrolAlertRouting.class);
    private static final Result SILENT = new Result(false, 0, "SKIPPED", null);
    private static final int PAGE_SIZE = 200;
    /** 通报状态里问题签名的长度上限，与工单签名一致。 */
    static final int MAX_SIGNATURE_LENGTH = 200;
    private static final int MAX_DEDUPE_KEY_LENGTH = 255;

    /**
     * 一次通报的结果：是否发出、站内信送达人数、企微结果（SENT、FAILED、SKIPPED），
     * 以及收件人没有按值班表解析时的原因（值班人已不是平台活跃用户，退给了业务线成员；按值班表发时为 null）。
     */
    public record Result(boolean sent, int inboxRecipients, String wecom, String note) {
    }

    /** 收件人的解析结果：用户名列表与退回业务线成员的原因。 */
    record Recipients(List<String> names, String note) {
    }

    private final ClosedLoopSwitches switches;
    private final NotifyPolicyService policies;
    private final OncallRosterService roster;
    private final PatrolAlertStateMapper states;
    private final PatrolNoticeSender sender;
    private final UserMapper users;
    private final Clock clock;
    private final IterationTicketMapper tickets;
    private final PatrolGradingSettings settings;
    private final TransactionTemplate tx;
    /** 业务线写给人看的文字（名称（编码））；单元测试里不接，不接时只写编码。 */
    private BusinessLineNames businessLineNames = BusinessLineNames.none();

    @Autowired(required = false)
    void setBusinessLineNames(BusinessLineNames businessLineNames) {
        this.businessLineNames = businessLineNames;
    }

    @Autowired
    public PatrolAlertRouting(ClosedLoopSwitches switches, NotifyPolicyService policies, OncallRosterService roster,
                              PatrolAlertStateMapper states, PatrolNoticeSender sender, UserMapper users,
                              IterationTicketMapper tickets, PatrolGradingSettings settings, PlatformTransactionManager manager) {
        this(switches, policies, roster, states, sender, users, tickets, settings, manager, Clock.systemUTC());
    }

    PatrolAlertRouting(ClosedLoopSwitches switches, NotifyPolicyService policies, OncallRosterService roster,
                       PatrolAlertStateMapper states, PatrolNoticeSender sender, UserMapper users, IterationTicketMapper tickets,
                       PatrolGradingSettings settings, PlatformTransactionManager manager, Clock clock) {
        this.tickets = tickets;
        this.settings = settings;
        this.tx = new TransactionTemplate(manager);
        this.switches = switches;
        this.policies = policies;
        this.roster = roster;
        this.states = states;
        this.sender = sender;
        this.users = users;
        this.clock = clock;
    }

    public boolean enabled() {
        return switches.notifyRouting();
    }

    public boolean covers(String line, String env, String severity) {
        return enabled() && severity != null && "P0".equalsIgnoreCase(severity.strip())
                && line != null && !line.isBlank() && env != null && !env.isBlank()
                && !settings.managed(line, env) && policies.resolve(line, env, "P0") != null;
    }

    public Result alert(String runId, String agentName, String line, String environment, Long ticketId, JsonNode finding) {
        String signature = signatureOf(finding);
        if (!enabled() || !PatrolNotifications.confirmedP0(finding.path("severity").asText(""),
                finding.path("verificationStatus").asText("")) || signature.isBlank()
                || line == null || line.isBlank() || environment == null || environment.isBlank()
                || !Set.of("OPEN", "PARTIAL").contains(finding.path("disposition").asText(""))) return SILENT;
        String env = OncallRosterService.normalizeEnvironment(environment);
        if (settings.managed(line, env)) return SILENT;
        return tx.execute(status -> {
            // 工单、通报状态依次加锁，与接管及超时扫描使用同一顺序。
            var ticket = ticketId == null ? null : tickets.lockById(ticketId);
            if (ticketId != null && (!activeP0(ticket) || !line.equals(ticket.getBusinessLineCode())
                    || !env.equals(ticket.getEnvironmentCode()) || !signature.equals(ticket.getSignature())
                    || !Objects.equals(runId, ticket.getSourceRunId()))) return SILENT;
            var policy = policies.resolve(line, env, "P0");
            if (policy == null) return SILENT;
            states.ensure(line, env, signature, now());
            var state = states.lock(line, env, signature);
            if (state.getAlertCount() > 0 && state.getResolvedAt() == null && "P0".equals(state.getSeverity())
                    && (ticket == null || state.coversTicket(ticketId, ticket.getCreatedAt()))) return SILENT;
            String title = "[巡检通报]【P0】" + abbreviate(finding.path("title").asText(""), 60);
            String content = alertContent(agentName, "P0", finding, state.getAlertCount() > 0 ? state : null,
                    businessLineNames.label(line), env);
            Result result = send(title, content, line, env, policy, dedupeKey("PATROL_ALERT", line, env, signature, runId));
            if (result.sent()) states.markAlerted(state.getId(), ticketId, now());
            else status.setRollbackOnly();
            return result;
        });
    }

    private Result send(String title, String content, String line, String env, NotifyPolicyEntity policy, String key) {
        var recipients = resolveRecipients(line, env);
        var outcome = sender.send(title, content, recipients.names(), NotifyPolicyService.channels(policy), line, env, key);
        return new Result(outcome.inboxRecipients() > 0 || "SENT".equals(outcome.wecom()),
                outcome.inboxRecipients(), outcome.wecom(), recipients.note());
    }

    /** 只关闭本轮通报，不再为恢复单独发送消息。 */
    public void recover(String line, String environment, JsonNode finding, LocalDateTime observedAt) {
        if (!enabled() || signatureOf(finding).isEmpty() || line == null || line.isBlank()
                || environment == null || environment.isBlank() || observedAt == null || observedAt.isAfter(now())
                || !"VERIFIED".equals(finding.path("verificationStatus").asText())
                || !"RESOLVED".equals(finding.path("disposition").asText())) return;
        String env = OncallRosterService.normalizeEnvironment(environment);
        tx.executeWithoutResult(status -> {
            var state = states.lock(line, env, signatureOf(finding));
            if (state != null && state.getResolvedAt() == null && !observedAt.isBefore(state.getLastAlertedAt())) {
                states.markResolved(state.getId(), now());
            }
        });
    }

    public void remindOverdue() {
        if (!enabled() || !switches.ticketSla()) return;
        LocalDateTime now = now();
        long after = 0;
        while (true) {
            var page = states.overdue(after, now, PAGE_SIZE);
            for (var row : page) {
                after = row.stateId();
                try {
                    tx.executeWithoutResult(status -> remind(row, now));
                } catch (RuntimeException ex) {
                    log.warn("Patrol reminder failed. ticketId={}, type={}", row.ticketId(), ex.getClass().getSimpleName());
                }
            }
            if (page.size() < PAGE_SIZE) return;
        }
    }

    private void remind(PatrolAlertStateMapper.Candidate row, LocalDateTime now) {
        var ticket = tickets.lockById(row.ticketId());
        if (!activeP0(ticket)) return;
        boolean responseDue = ticket.getAcknowledgedAt() == null && ticket.getRespondDueAt() != null
                && !ticket.getRespondDueAt().isAfter(now);
        boolean resolutionDue = ticket.getResolveDueAt() != null && !ticket.getResolveDueAt().isAfter(now);
        if (!responseDue && !resolutionDue) return;
        String line = ticket.getBusinessLineCode();
        String env = ticket.getEnvironmentCode();
        if (settings.mode(line, env) == PatrolGradingSettings.Mode.PAUSED) return;
        var state = states.lock(line, env, ticket.getSignature());
        if (state == null || state.getId() != row.stateId() || !state.coversTicket(ticket.getId(), ticket.getCreatedAt())) return;
        var policy = policies.resolve(line, env, "P0");
        if (policy == null || PatrolNotifications.nextReminder(state.lastNoticeAt().toInstant(ZoneOffset.UTC),
                PatrolNotifications.intervalMinutes(policy)).isAfter(now.toInstant(ZoneOffset.UTC))) return;
        String title = "[巡检处置超时]【P0】" + ticket.getTicketNo();
        String cause = responseDue ? resolutionDue ? "响应、解决超时" : "响应超时" : "解决超时";
        String content = businessLineNames.label(line) + " / " + env + "，" + cause + "，请跟进工单 "
                + ticket.getTicketNo() + " " + ticket.getTitle();
        var result = send(title, content, line, env, policy, "PATROL_REMINDER:" + ticket.getId() + ":" + state.lastNoticeAt());
        if (result.sent()) states.markReminded(state.getId(), ticket.getId(), now());
    }

    private static boolean activeP0(IterationTicketEntity ticket) {
        return ticket != null && ticket.trackedPatrol() && ticket.getAssessmentId() == null
                && "P0".equals(ticket.getSeverity()) && !"RELEASED".equals(ticket.getStatus()) && !"CLOSED".equals(ticket.getStatus());
    }

    /**
     * 主值班必须是平台里仍然启用的用户：值班表建好后人被停用或删除的，跳过；一个都不剩时退回业务线成员，
     * 并把原因带回给调用方写审计。
     */
    Recipients resolveRecipients(String businessLineCode, String environmentCode) {
        List<String> oncall = roster.resolve(businessLineCode, environmentCode, OncallRole.PRIMARY);
        if (!oncall.isEmpty()) {
            Set<String> active = activeUserNames();
            List<String> valid = oncall.stream().filter(active::contains).toList();
            if (valid.size() == oncall.size()) return new Recipients(valid, null);
            List<String> dropped = oncall.stream().filter(name -> !active.contains(name)).toList();
            if (!valid.isEmpty()) {
                String note = "部分值班人不是平台启用的用户，已跳过：" + String.join("、", dropped);
                log.warn("Patrol notice skips inactive on-call users. line={}, reason={}", businessLineCode, note);
                return new Recipients(valid, note);
            }
            String note = "值班人不是平台启用的用户，已退回业务线成员：" + String.join("、", dropped);
            log.warn("Patrol notice falls back to line members. line={}, reason={}", businessLineCode, note);
            return new Recipients(lineMembers(businessLineCode), note);
        }
        return new Recipients(lineMembers(businessLineCode), null);
    }

    private List<String> lineMembers(String businessLineCode) {
        List<String> members = users.findBusinessLineMembers(businessLineCode).stream()
                .map(UserOptionResponse::userName)
                .filter(name -> name != null && !name.isBlank())
                .distinct()
                .toList();
        return members.isEmpty() ? List.of("admin") : members;
    }

    private Set<String> activeUserNames() {
        return users.findActiveUsers().stream()
                .map(UserOptionResponse::userName)
                .filter(name -> name != null && !name.isBlank())
                .collect(Collectors.toSet());
    }

    private static String alertContent(String agentName, String severity, JsonNode finding,
                                       PatrolAlertStateEntity state, String businessLine, String environmentCode) {
        var text = new StringBuilder();
        text.append("数字员工「").append(agentName).append("」巡检发现：\n");
        text.append("【").append(severity).append("】").append(finding.path("title").asText("")).append('\n');
        String analysis = finding.path("analysis").asText("");
        if (!analysis.isBlank()) text.append("分析：").append(abbreviate(analysis, 300)).append('\n');
        String recommendation = finding.path("recommendation").asText("");
        if (!recommendation.isBlank()) text.append("建议：").append(abbreviate(recommendation, 200)).append('\n');
        text.append("业务线：").append(businessLine).append("  环境：").append(environmentCode.isEmpty() ? "全部" : environmentCode);
        if (state != null) {
            text.append("\n该问题此前已通报 ").append(state.getAlertCount() == null ? 1 : state.getAlertCount())
                    .append(" 次，最近一次通报：").append(state.getLastAlertedAt()).append("（UTC）");
        }
        return abbreviate(text.toString(), 1000);
    }

    /** 缺签名不允许用同名标题替代。 */
    private static String signatureOf(JsonNode finding) {
        String signature = finding.path("signature").asText("").strip();
        return signature.length() > MAX_SIGNATURE_LENGTH ? "" : signature;
    }

    private static String dedupeKey(String prefix, String businessLineCode, String environmentCode,
                                    String signature, String runId) {
        String key = prefix + ":" + businessLineCode + ":" + environmentCode + ":" + abbreviate(signature, 120)
                + ":" + (runId == null ? "" : runId);
        return abbreviate(key, MAX_DEDUPE_KEY_LENGTH);
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private static String abbreviate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
