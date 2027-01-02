package cn.aslight.workhub.service.ticket;

import cn.aslight.workhub.dao.ticket.IterationTicketLogMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketMapper;
import cn.aslight.workhub.model.ops.NotifyPolicyEntity;
import cn.aslight.workhub.model.ops.OncallRole;
import cn.aslight.workhub.model.ticket.IterationTicketEntity;
import cn.aslight.workhub.model.ticket.IterationTicketLogEntity;
import cn.aslight.workhub.service.ops.ClosedLoopSwitches;
import cn.aslight.workhub.service.ops.NotifyPolicyService;
import cn.aslight.workhub.service.ops.OncallRosterService;
import cn.aslight.workhub.service.ops.PatrolNoticeSender;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * REQ-8537152e 按策略设置工单的响应与解决时限，看门狗每分钟检查一次。
 * 普通工单响应超时通知备值班与业务负责人，解决超时通知平台负责人。
 * 巡检工单保留升级记录，由巡检通知流程统一判断 P0 超时提醒。
 */
@Service
public class TicketSlaService {
    private static final Logger log = LoggerFactory.getLogger(TicketSlaService.class);
    /** 工单轨迹里的动作类型。 */
    static final String ACTION_ACKNOWLEDGE = "ACKNOWLEDGE";
    static final String ACTION_ESCALATE = "ESCALATE";
    /** 升级级别：1 响应超时，2 解决超时。 */
    static final int LEVEL_RESPOND_OVERDUE = 1;
    static final int LEVEL_RESOLVE_OVERDUE = 2;
    /** 看门狗单次最多处理的工单数，避免积压时一次跑太久。 */
    static final int BATCH_LIMIT = 500;
    private static final String SYSTEM_OPERATOR = "system";

    private final IterationTicketMapper tickets;
    private final IterationTicketLogMapper logs;
    private final NotifyPolicyService policies;
    private final OncallRosterService roster;
    private final PatrolNoticeSender sender;
    private final ClosedLoopSwitches switches;
    private final TransactionTemplate transactions;
    private final Clock clock;

    @Autowired
    public TicketSlaService(IterationTicketMapper tickets, IterationTicketLogMapper logs, NotifyPolicyService policies,
                            OncallRosterService roster, PatrolNoticeSender sender, ClosedLoopSwitches switches,
                            PlatformTransactionManager transactionManager) {
        this(tickets, logs, policies, roster, sender, switches, transactionManager, Clock.systemUTC());
    }

    TicketSlaService(IterationTicketMapper tickets, IterationTicketLogMapper logs, NotifyPolicyService policies,
                     OncallRosterService roster, PatrolNoticeSender sender, ClosedLoopSwitches switches,
                     PlatformTransactionManager transactionManager, Clock clock) {
        this.tickets = tickets;
        this.logs = logs;
        this.policies = policies;
        this.roster = roster;
        this.sender = sender;
        this.switches = switches;
        this.transactions = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    public boolean enabled() {
        return switches.ticketSla();
    }

    /** 同次巡检只收紧时限。存量缺首见时间时用原建单时间，不能因编辑、重开或策略缺失清除逾期。 */
    public void applyDueTimes(IterationTicketEntity ticket, LocalDateTime from) {
        if (ticket.getAssessmentId() != null) return;
        boolean patrol = ticket.trackedPatrol();
        if (patrol) {
            if (ticket.getFirstSeenAt() != null) from = ticket.getFirstSeenAt();
            else if (ticket.getCreatedAt() != null) from = ticket.getCreatedAt();
        } else {
            ticket.setRespondDueAt(null);
            ticket.setResolveDueAt(null);
        }
        if (!enabled()) return;
        NotifyPolicyEntity policy = policies.resolve(ticket.getBusinessLineCode(), ticket.getEnvironmentCode(), ticket.getSeverity());
        if (policy == null) return;
        ticket.setRespondDueAt(earlier(ticket.getRespondDueAt(), from, policy.getRespondMinutes()));
        ticket.setResolveDueAt(earlier(ticket.getResolveDueAt(), from, policy.getResolveMinutes()));
    }

    private static LocalDateTime earlier(LocalDateTime previous, LocalDateTime from, Integer minutes) {
        if (minutes == null) return previous;
        LocalDateTime candidate = from.plusMinutes(minutes);
        return previous == null || candidate.isBefore(previous) ? candidate : previous;
    }

    /** 工单流转的站内信之外，通报策略含企微时把同一条提醒补发到企微机器人。 */
    public void sendTicketWecom(IterationTicketEntity ticket, String title, String content) {
        if (!enabled() || ticket.patrolOrigin()) return;
        NotifyPolicyEntity policy = policies.resolve(ticket.getBusinessLineCode(), ticket.getEnvironmentCode(), ticket.getSeverity());
        if (policy == null || !NotifyPolicyService.channels(policy).contains("WECOM")) return;
        sender.sendWecom(null, title, ticket.getTitle() + "：" + content);
    }

    /** 看门狗入口：检查所有到期的未完结工单。@return 本次升级的工单数。 */
    public int escalateOverdue() {
        if (!enabled()) return 0;
        LocalDateTime now = now();
        int escalated = 0;
        for (Long id : tickets.listEscalationCandidates(now, BATCH_LIMIT)) {
            try {
                if (escalate(id, now)) escalated++;
            } catch (RuntimeException ex) {
                log.warn("Ticket escalation failed. ticketId={}, reason={}", id, ex.getMessage());
            }
        }
        return escalated;
    }

    /** 单张工单的升级：锁行后重新判断，避免与页面流转、下一轮看门狗并发时重复升级或重复通知。 */
    private boolean escalate(Long id, LocalDateTime now) {
        Boolean escalated = transactions.execute(transaction -> {
            IterationTicketEntity ticket = tickets.lockById(id);
            if (ticket == null || ticket.getAssessmentId() != null || inactive(ticket) || ticket.getEscalationLevel() >= LEVEL_RESOLVE_OVERDUE) return false;
            boolean respondOverdue = ticket.getAcknowledgedAt() == null
                    && ticket.getRespondDueAt() != null && !ticket.getRespondDueAt().isAfter(now);
            boolean resolveOverdue = ticket.getResolveDueAt() != null && !ticket.getResolveDueAt().isAfter(now);
            int level;
            boolean respond;
            if (ticket.getEscalationLevel() < LEVEL_RESPOND_OVERDUE && respondOverdue) {
                level = LEVEL_RESPOND_OVERDUE;
                respond = true;
            } else if (resolveOverdue) {
                level = LEVEL_RESOLVE_OVERDUE;
                respond = false;
            } else {
                return false;
            }
            // 巡检的超时升级保留原记录。与等级无关的工单升级消息不能绕过 P0 提醒间隔。
            PatrolNoticeSender.Outcome outcome = ticket.patrolOrigin() ? null : notify(ticket, level, respond, now);
            if (tickets.markEscalated(id, level, now) != 1) return false;
            logs.insert(new IterationTicketLogEntity(null, id, ACTION_ESCALATE, ticket.getStatus(), ticket.getStatus(),
                    SYSTEM_OPERATOR, escalationNote(ticket, respond, now, outcome), now));
            return true;
        });
        return Boolean.TRUE.equals(escalated);
    }

    private PatrolNoticeSender.Outcome notify(IterationTicketEntity ticket, int level, boolean respond, LocalDateTime now) {
        NotifyPolicyEntity policy = policies.resolve(ticket.getBusinessLineCode(), ticket.getEnvironmentCode(), ticket.getSeverity());
        List<String> backups = roster.resolve(ticket.getBusinessLineCode(), ticket.getEnvironmentCode(), OncallRole.BACKUP);
        List<String> businessOwners = roster.resolve(ticket.getBusinessLineCode(), ticket.getEnvironmentCode(), OncallRole.BIZ_OWNER);
        LinkedHashSet<String> names = new LinkedHashSet<>();
        if (respond) {
            names.addAll(backups);
            names.addAll(businessOwners);
        } else {
            names.add(switches.platformOwner());
            names.addAll(businessOwners);
        }
        // 没有配置值班的业务线只发站内信，不打扰企微群；配置了值班的按策略的渠道发
        boolean noOncall = backups.isEmpty() && businessOwners.isEmpty();
        List<String> channels = noOncall || policy == null
                ? List.of("INBOX") : NotifyPolicyService.channels(policy);
        names.remove(null);
        if (names.isEmpty()) {
            String fallback = notBlank(ticket.getDevOwner()) ? ticket.getDevOwner() : ticket.getCreatedBy();
            names.add(notBlank(fallback) ? fallback.strip() : switches.platformOwner());
        }
        String title = "[工单超时] " + ticket.getTicketNo() + "【" + ticket.getSeverity() + "】" + abbreviate(ticket.getTitle(), 40);
        String content = respond
                ? "工单「" + ticket.getTitle() + "」已超过响应时限（" + ticket.getRespondDueAt() + " UTC）仍未确认，"
                    + "已升级到备值班与业务负责人。请尽快确认并处理。"
                : "工单「" + ticket.getTitle() + "」已超过解决时限（" + ticket.getResolveDueAt() + " UTC）仍未解决，"
                    + "已升级到平台负责人。当前阶段：" + IterationTicketStateRules.label(ticket.getStatus()) + "。";
        return sender.send(title, content, List.copyOf(names), channels, ticket.getBusinessLineCode(),
                ticket.getEnvironmentCode(), "TICKET_SLA:" + ticket.getId() + ":" + level);
    }

    private static String escalationNote(IterationTicketEntity ticket, boolean respond, LocalDateTime now,
                                         PatrolNoticeSender.Outcome outcome) {
        if (ticket.patrolOrigin()) {
            String cause = respond ? "响应超时：超过响应时限（" + ticket.getRespondDueAt() + " UTC）仍未确认"
                    : "解决超时：超过解决时限（" + ticket.getResolveDueAt() + " UTC）仍未解决";
            return cause + "，已记录升级，巡检工单不单独发送升级通知";
        }
        String note = respond
                ? "响应超时：超过响应时限（" + ticket.getRespondDueAt() + " UTC）仍未确认，已通知备值班与业务负责人"
                : "解决超时：超过解决时限（" + ticket.getResolveDueAt() + " UTC）仍未解决，已通知平台负责人";
        return note + "（站内信 " + outcome.inboxRecipients() + " 人，企微 " + outcome.wecom() + "）";
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }

    private static boolean inactive(IterationTicketEntity ticket) {
        return IterationTicketStateRules.RELEASED.equals(ticket.getStatus())
                || IterationTicketStateRules.CLOSED.equals(ticket.getStatus());
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private static String abbreviate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
