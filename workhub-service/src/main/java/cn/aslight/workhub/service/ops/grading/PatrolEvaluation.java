package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.integration.wecom.WecomRobotMessageSender;
import cn.aslight.workhub.model.ops.NotifyPolicyEntity;
import cn.aslight.workhub.model.ops.OncallRole;
import cn.aslight.workhub.model.ops.PatrolSeverityStandard;
import cn.aslight.workhub.model.ops.grading.PatrolAssessment;
import cn.aslight.workhub.model.ops.grading.PatrolGrade;
import cn.aslight.workhub.model.ops.grading.PatrolRisk;
import cn.aslight.workhub.model.ops.grading.PatrolTiming;
import cn.aslight.workhub.service.ops.ClosedLoopSwitches;
import cn.aslight.workhub.service.ops.NotifyPolicyService;
import cn.aslight.workhub.service.ops.OncallRosterService;
import cn.aslight.workhub.service.ops.PatrolNotifications;
import cn.aslight.workhub.service.system.SysConfigService;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.stream.Collectors;

import static cn.aslight.workhub.model.ops.grading.PatrolGrade.*;

/** 试算和事务内判级共用的读路径。临时预警决定通知紧急度，不能覆盖已确认等级。 */
@Service
public class PatrolEvaluation {
    private final PatrolGradingService grading;
    private final PatrolClockService clocks;
    private final NotifyPolicyService policies;
    private final OncallRosterService roster;
    private final UserMapper users;
    private final ClosedLoopSwitches switches;
    private final SysConfigService configs;

    public PatrolEvaluation(PatrolGradingService grading, PatrolClockService clocks, NotifyPolicyService policies,
                            OncallRosterService roster, UserMapper users, ClosedLoopSwitches switches, SysConfigService configs) {
        this.grading = grading;
        this.clocks = clocks;
        this.policies = policies;
        this.roster = roster;
        this.users = users;
        this.switches = switches;
        this.configs = configs;
    }

    public record Preview(PatrolGrade grade, PatrolTiming timing, PatrolAssessment.Route route) {}

    public Preview preview(String line, String env, Instant detected, Instant now, PatrolGradingService.Input input) {
        if (detected == null || detected.isAfter(now)) throw new IllegalArgumentException("发现时间不能晚于评估时间");
        var grade = grading.grade(input, now);
        String priority = highest(grade.currentSeverity(), grade.alertSeverity());
        var policy = policies.resolve(line, env, priority);
        var timing = clocks.targets(priority, detected, grade.latestStartAt(), null, policy, null);
        return new Preview(grade, timing, route(line, env, priority, policy, timing, input.trustedFacts(), null));
    }

    public PatrolSeverityStandard currentStandard() {
        return grading.current();
    }

    PatrolGrade grade(PatrolGradingService.Input input, Instant now, PatrolSeverityStandard standard) {
        return grading.grade(input, now, standard);
    }

    public PatrolGrade grade(PatrolGradingService.Input input, Instant now) {
        return grading.grade(input, now);
    }

    public void refresh(PatrolAssessment a) {
        String priority = a.priority();
        var policy = policies.resolve(a.businessLineCode, a.environmentCode, priority);
        var start = a.grade == null ? null : a.grade.latestStartAt();
        var timing = clocks.targets(priority, a.detectedAt, start, a.lastProgressAt, policy, a.timing);
        if (a.extendedUntil != null) {
            timing = timing.withRemediation(a.extendedUntil, a.extensionForSubmit);
        }
        a.timing = timing;
        a.route = route(a.businessLineCode, a.environmentCode, priority, policy, timing, a.trustedFacts, a.owner);
    }

    public Instant reviewDue(Instant controlledAt, String calendar) {
        Instant due = clocks.workday(controlledAt, 2, calendar);
        return due == null ? controlledAt.plusSeconds(172800) : due;
    }

    private PatrolAssessment.Route route(String line, String env, String level, NotifyPolicyEntity policy,
                                         PatrolTiming timing, Set<PatrolRisk.Fact> facts, String owner) {
        var gaps = new ArrayList<String>();
        var recipients = new LinkedHashSet<String>();
        var backups = new LinkedHashSet<String>();
        var active = users.findActiveUsers().stream().map(u -> u.userName()).collect(Collectors.toSet());
        if (owner != null && active.contains(owner)) recipients.add(owner);
        if (policy == null) gaps.add("未匹配通报策略，仅使用站内兜底");
        if (timing.calendarMissing()) gaps.add("工作日历缺失或跨年，响应时间仅供提醒");
        if (urgent(level) || level == null) {
            addRole(recipients, line, env, OncallRole.PRIMARY, active, gaps);
            if ("P0".equals(level)) addRole(recipients, line, env, OncallRole.DUTY_LEAD, active, gaps);
        } else if (recipients.isEmpty()) {
            addRole(recipients, line, env, OncallRole.DEV_OWNER, active, gaps);
        }
        if (facts.stream().anyMatch(f -> switch (f) {
            case FUND_LOSS, ACCOUNTING_ERROR, REPEATED_DEBIT_ONGOING -> true;
            default -> false;
        })) addRole(recipients, line, env, OncallRole.FUND_OWNER, active, gaps);
        if (facts.stream().anyMatch(f -> switch (f) {
            case LARGE_LEAK_ONGOING, IRREVERSIBLE_DATA_LOSS, SENSITIVE_LEAK, RECOVERY_POINT_EXCEEDED -> true;
            default -> false;
        })) addRole(recipients, line, env, OncallRole.DATA_OWNER, active, gaps);
        for (var role : List.of(OncallRole.BACKUP, OncallRole.BIZ_OWNER)) {
            roster.resolve(line, env, role).stream().filter(active::contains).forEach(backups::add);
        }
        if (urgent(level) && backups.isEmpty()) gaps.add("缺少备值班或业务负责人");
        if (recipients.isEmpty() || gaps.contains("缺少主值班")) recipients.addAll(backups);
        if (active.contains(switches.platformOwner())) {
            backups.add(switches.platformOwner());
            if (recipients.isEmpty() || policy == null) recipients.add(switches.platformOwner());
        }
        if (recipients.isEmpty()) gaps.add("无可用站内收件人，请配置负责人");
        var channels = new LinkedHashSet<String>();
        if (policy == null || policy.getChannels() == null || policy.getChannels().isBlank()) {
            channels.add("INBOX");
            if (policy != null) gaps.add("未配置通报渠道");
        } else {
            channels.addAll(NotifyPolicyService.channels(policy));
            if (channels.contains("WECOM") && configs.list(WecomRobotMessageSender.CONFIG_GROUP, null).stream()
                    .noneMatch(c -> WecomRobotMessageSender.CONFIG_KEY.equals(c.configKey()) && Boolean.TRUE.equals(c.enabled()))) {
                channels.remove("WECOM");
                gaps.add("企微机器人未启用");
            }
        }
        if ("P3".equals(level) || level == null) channels.remove("WECOM");
        if (channels.isEmpty()) gaps.add("无已授权的可用渠道");
        String policyVersion = policy == null ? "DEFAULT-1.17" : policy.getId() + "-" + Objects.requireNonNullElse(policy.getPolicyVersion(), 1L);
        return new PatrolAssessment.Route(policyVersion, policy == null ? null : policy.getBusinessLineCode() + "/"
                + (policy.getEnvironmentCode() == null || policy.getEnvironmentCode().isBlank() ? "*" : policy.getEnvironmentCode()),
                List.copyOf(channels), List.copyOf(recipients), List.copyOf(backups),
                policy == null || policy.getSuppressHours() == null ? switches.defaultSuppressHours() : policy.getSuppressHours(),
                List.copyOf(gaps), timing.calendarVersion(), policy == null ? null : policy.getTargetType(),
                policy == null ? null : policy.getRespondMinutes(), policy == null ? null : policy.getResolveMinutes(),
                timing.progressMinutes(), "P0".equals(level) ? PatrolNotifications.intervalMinutes(policy) : null);
    }

    private void addRole(Set<String> recipients, String line, String env, OncallRole role, Set<String> active, List<String> gaps) {
        var names = roster.resolve(line, env, role).stream().filter(active::contains).toList();
        if (names.isEmpty()) gaps.add("缺少" + role.label());
        recipients.addAll(names);
    }
}
