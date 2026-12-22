package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.dao.ops.PatrolAlertStateMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.ops.NotifyPolicyEntity;
import cn.aslight.workhub.model.ops.OncallRole;
import cn.aslight.workhub.model.ops.PatrolAlertStateEntity;
import cn.aslight.workhub.model.system.UserOptionResponse;
import cn.aslight.workhub.service.project.BusinessLineNames;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * REQ-8537152e 巡检通报路由：按通报策略把巡检发现发给值班人或业务线成员，按策略配置的渠道发送。
 * 同一问题在静默期内不重复通报，级别上升时立即再报，恢复后发一次恢复通知。
 * 只处理配置了通报策略的级别。
 */
@Service
public class PatrolAlertRouting {
    private static final Logger log = LoggerFactory.getLogger(PatrolAlertRouting.class);
    private static final Set<String> SEVERITIES = Set.of("P0", "P1", "P2", "P3");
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
    /** 业务线写给人看的文字（名称（编码））；单元测试里不接，不接时只写编码。 */
    private BusinessLineNames businessLineNames = BusinessLineNames.none();

    @Autowired(required = false)
    void setBusinessLineNames(BusinessLineNames businessLineNames) {
        this.businessLineNames = businessLineNames;
    }

    @Autowired
    public PatrolAlertRouting(ClosedLoopSwitches switches, NotifyPolicyService policies, OncallRosterService roster,
                              PatrolAlertStateMapper states, PatrolNoticeSender sender, UserMapper users) {
        this(switches, policies, roster, states, sender, users, Clock.systemUTC());
    }

    PatrolAlertRouting(ClosedLoopSwitches switches, NotifyPolicyService policies, OncallRosterService roster,
                       PatrolAlertStateMapper states, PatrolNoticeSender sender, UserMapper users, Clock clock) {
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

    /** 该业务线在该环境下该级别是否配置了通报策略；开关关闭时恒为 false。 */
    public boolean covers(String businessLineCode, String environmentCode, String severity) {
        String level = normalizeSeverity(severity);
        return enabled() && level != null && businessLineCode != null && !businessLineCode.isBlank()
                && environmentCode != null && !environmentCode.isBlank()
                && policies.resolve(businessLineCode, environmentCode, level) != null;
    }

    /**
     * 通报一条巡检发现。静默期内且级别未上升时不发并返回 sent=false；否则按策略渠道发送并记入通报状态。
     * 企微走系统级机器人：数字员工没有自己的预警机器人地址（REQ-33693caf）。
     */
    public Result alert(String runId, String agentName, String businessLineCode, String environmentCode,
                        JsonNode finding) {
        String severity = normalizeSeverity(finding.path("severity").asText());
        if (!enabled() || severity == null || signatureOf(finding).isBlank()
                || businessLineCode == null || businessLineCode.isBlank() || environmentCode == null || environmentCode.isBlank()
                || !"VERIFIED".equals(finding.path("verificationStatus").asText())
                || !Set.of("OPEN", "PARTIAL").contains(finding.path("disposition").asText(""))) {
            return new Result(false, 0, "SKIPPED", null);
        }
        NotifyPolicyEntity policy = policies.resolve(businessLineCode, environmentCode, severity);
        if (policy == null) return new Result(false, 0, "SKIPPED", null);
        String env = OncallRosterService.normalizeEnvironment(environmentCode);
        String signature = signatureOf(finding);
        LocalDateTime now = now();
        PatrolAlertStateEntity state = states.find(businessLineCode, env, signature);
        if (state != null && suppressed(state, severity, policy, now)) {
            return new Result(false, 0, "SKIPPED", null);
        }
        String title = "[巡检通报]【" + severity + "】" + abbreviate(finding.path("title").asText(""), 60);
        String content = alertContent(agentName, severity, finding, state, businessLineNames.label(businessLineCode), env);
        Recipients recipients = resolveRecipients(businessLineCode, env, severity);
        PatrolNoticeSender.Outcome outcome = sender.send(title, content, recipients.names(),
                NotifyPolicyService.channels(policy), businessLineCode, env,
                dedupeKey("PATROL_ALERT", businessLineCode, env, signature, runId));
        if (outcome.inboxRecipients() == 0 && !"SENT".equals(outcome.wecom())) {
            return new Result(false, 0, outcome.wecom(), recipients.note());
        }
        recordAlerted(state, businessLineCode, env, signature, severity, now);
        return new Result(true, outcome.inboxRecipients(), outcome.wecom(), recipients.note());
    }

    /**
     * REQ-8537152e：平台直出的通报（硬信号、兜底、积压、状态恢复），不经巡检报告。按级别的通报策略取渠道与收件人；
     * 该级别没有策略时只发站内信。去重完全交给调用方给的 dedupeKey。
     */
    public Result notice(String title, String content, String businessLineCode, String environmentCode, String severity, String dedupeKey) {
        String env = OncallRosterService.normalizeEnvironment(environmentCode);
        String level = normalizeSeverity(severity);
        if (level == null) return new Result(false, 0, "SKIPPED", null);
        NotifyPolicyEntity policy = policies.resolve(businessLineCode, env, level);
        List<String> channels = policy == null || "P3".equals(level) ? List.of("INBOX") : NotifyPolicyService.channels(policy);
        Recipients recipients = resolveRecipients(businessLineCode, env, level);
        PatrolNoticeSender.Outcome outcome = sender.send(title, content, recipients.names(), channels, businessLineCode, env,
                abbreviate(dedupeKey, MAX_DEDUPE_KEY_LENGTH));
        log.debug("Patrol notice sent. line={}, env={}, severity={}, inboxRecipients={}, wecom={}",
                businessLineCode, env, level, outcome.inboxRecipients(), outcome.wecom());
        boolean sent = outcome.inboxRecipients() > 0 || "SENT".equals(outcome.wecom());
        return new Result(sent, outcome.inboxRecipients(), outcome.wecom(), recipients.note());
    }

    /** 巡检判定问题已解决：通报过且尚未标记恢复时，发一次恢复通知。@return 是否发出了恢复通知。 */
    public boolean recover(String runId, String agentName, String businessLineCode, String environmentCode, JsonNode finding,
                           LocalDateTime observedAt) {
        if (!enabled() || signatureOf(finding).isEmpty() || businessLineCode == null || businessLineCode.isBlank()
                || environmentCode == null || environmentCode.isBlank() || observedAt == null || observedAt.isAfter(now())
                || !"VERIFIED".equals(finding.path("verificationStatus").asText())
                || !"RESOLVED".equals(finding.path("disposition").asText())) return false;
        String env = OncallRosterService.normalizeEnvironment(environmentCode);
        String signature = signatureOf(finding);
        PatrolAlertStateEntity state = states.find(businessLineCode, env, signature);
        if (state == null || state.getResolvedAt() != null
                || state.getLastAlertedAt() != null && observedAt.isBefore(state.getLastAlertedAt())) return false;
        LocalDateTime now = now();
        String severity = state.getSeverity() == null ? normalizeSeverity(finding.path("severity").asText()) : state.getSeverity();
        NotifyPolicyEntity policy = policies.resolve(businessLineCode, env, severity);
        String channel = "SKIPPED";
        int inbox = 0;
        if (policy != null) {
            String title = "[巡检恢复]【" + severity + "】" + abbreviate(finding.path("title").asText(""), 60);
            PatrolNoticeSender.Outcome outcome = sender.send(title, recoverContent(agentName, severity, finding, state),
                    resolveRecipients(businessLineCode, env, severity).names(), NotifyPolicyService.channels(policy),
                    businessLineCode, env, dedupeKey("PATROL_RECOVERED", businessLineCode, env, signature, runId));
            inbox = outcome.inboxRecipients();
            channel = outcome.wecom();
        }
        if (states.markResolved(state.getId(), now) != 1) {
            log.warn("Patrol alert state already changed when marking resolved. stateId={}", state.getId());
        }
        log.debug("Patrol finding recovered. stateId={}, inboxRecipients={}, wecom={}", state.getId(), inbox, channel);
        return inbox > 0 || "SENT".equals(channel);
    }

    /** 收件人：P0、P1 发给该业务线的主值班，P2 或没有主值班时发给业务线成员；成员为空时退回系统管理员。 */
    List<String> recipients(String businessLineCode, String environmentCode, String severity) {
        return resolveRecipients(businessLineCode, environmentCode, severity).names();
    }

    /**
     * 主值班必须是平台里仍然启用的用户：值班表建好后人被停用或删除的，跳过；一个都不剩时退回业务线成员，
     * 并把原因带回给调用方写审计。
     */
    Recipients resolveRecipients(String businessLineCode, String environmentCode, String severity) {
        if (!"P2".equals(severity)) {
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

    /** 静默期内不重复通报；上次已恢复、或本次级别更高时不算静默。 */
    private boolean suppressed(PatrolAlertStateEntity state, String severity, NotifyPolicyEntity policy, LocalDateTime now) {
        if (state.getResolvedAt() != null) return false;
        if (rank(severity) != rank(state.getSeverity())) return rank(severity) > rank(state.getSeverity());
        int hours = policy.getSuppressHours() == null ? switches.defaultSuppressHours() : policy.getSuppressHours();
        return state.getLastAlertedAt() != null && state.getLastAlertedAt().plusHours(hours).isAfter(now);
    }

    private void recordAlerted(PatrolAlertStateEntity state, String businessLineCode, String env, String signature,
                               String severity, LocalDateTime now) {
        if (state != null) {
            states.markAlerted(state.getId(), severity, now);
            return;
        }
        PatrolAlertStateEntity created = new PatrolAlertStateEntity();
        created.setBusinessLineCode(businessLineCode);
        created.setEnvironmentCode(env);
        created.setSignature(signature);
        created.setSeverity(severity);
        created.setAlertCount(1);
        created.setFirstAlertedAt(now);
        created.setLastAlertedAt(now);
        try {
            states.insert(created);
        } catch (DuplicateKeyException ex) {
            // 两轮巡检同时首次通报同一问题：以已写入的那条为准，累加次数。
            PatrolAlertStateEntity existing = states.find(businessLineCode, env, signature);
            if (existing != null) states.markAlerted(existing.getId(), severity, now);
        }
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

    private static String recoverContent(String agentName, String severity, JsonNode finding, PatrolAlertStateEntity state) {
        var text = new StringBuilder();
        text.append("数字员工「").append(agentName).append("」最新一轮巡检判定以下问题已解决：\n");
        text.append("【").append(severity).append("】").append(finding.path("title").asText("")).append('\n');
        text.append("首次通报：").append(state.getFirstAlertedAt()).append("（UTC）；累计通报 ")
                .append(state.getAlertCount() == null ? 1 : state.getAlertCount()).append(" 次");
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

    private static String normalizeSeverity(String severity) {
        String normalized = severity == null ? "" : severity.trim().toUpperCase(Locale.ROOT);
        return SEVERITIES.contains(normalized) ? normalized : null;
    }

    /** 级别高低：P0 最高；未知级别按最低处理。 */
    private static int rank(String severity) {
        return switch (severity == null ? "" : severity) {
            case "P0" -> 0;
            case "P1" -> 1;
            case "P2" -> 2;
            default -> 3;
        };
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private static String abbreviate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
