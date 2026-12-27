package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.dao.ops.signal.SignalIncidentMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketLogMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketMapper;
import cn.aslight.workhub.model.ops.signal.SignalIncidentEntity;
import cn.aslight.workhub.model.ticket.IterationTicketEntity;
import cn.aslight.workhub.model.ticket.IterationTicketLogEntity;
import cn.aslight.workhub.service.ops.grading.PatrolDecisionService;
import cn.aslight.workhub.service.ticket.IterationTicketStateRules;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.Set;
import java.util.Objects;

/** 停止一轮事件。调用方只提供已经核实的事实，禁止用检查失败或查不到记录推导恢复。 */
@Service
public class SignalLifecycleService {
    private final SignalIncidentMapper incidents;
    private final IterationTicketMapper tickets;
    private final IterationTicketLogMapper logs;
    private final PatrolDecisionService decisions;
    private final SignalNotifier notifier;

    public SignalLifecycleService(SignalIncidentMapper incidents, IterationTicketMapper tickets, IterationTicketLogMapper logs,
                                  PatrolDecisionService decisions, SignalNotifier notifier) {
        this.incidents = incidents;
        this.tickets = tickets;
        this.logs = logs;
        this.decisions = decisions;
        this.notifier = notifier;
    }

    static boolean elk(SignalIncidentEntity event) {
        return SignalSourceService.ELK.equals(event.getSourceCode()) || SignalSourceService.ELK_SLOW_SQL.equals(event.getSourceCode());
    }

    /** 持有事件行锁时调用。事件页只解决这一轮，不改变字典或猜测工单的处置结论。 */
    void resolve(SignalIncidentEntity event, String operator, String reason, LocalDateTime now) {
        if (!elk(event)) throw new IllegalArgumentException("只有 ELK 异常可以在此确认已解决");
        if (!SignalSupport.ACTIVE.equals(event.getStatus())) throw new IllegalArgumentException("事件已结束");
        stop(event, operator, reason, now, now, "MANUAL");
    }

    /** 手工确认解决或上线复查通过。只接受当前关联且覆盖最后一次异常的结果。 */
    @Transactional
    public void ticketResolved(IterationTicketEntity ticket, String operator, String reason, LocalDateTime through, LocalDateTime now) {
        if (ticket == null || ticket.getId() == null || through == null) return;
        for (Long id : incidents.activeForTicket(ticket.getId())) {
            var event = incidents.lockById(id);
            if (event == null || !elk(event) || !related(event, ticket) || !SignalSupport.ACTIVE.equals(event.getStatus())) continue;
            if (event.getLastObservedAt() != null && event.getLastObservedAt().isAfter(through)
                    || event.getLastSeenAt().isAfter(through)) continue;
            stop(event, operator, "工单 " + ticket.getTicketNo() + " " + reason, now, through, "TICKET");
        }
    }

    /** 外部查询在事务外执行，写回时再次核对当前代表信号，期间有新失败则下一轮重查。 */
    @Transactional
    public void taskRecovered(SignalIncidentMapper.TaskWatch watch, String reason, LocalDateTime now, LocalDateTime through) {
        var event = incidents.lockById(watch.id());
        if (event == null || !SignalSupport.XXL_JOB_TASK.equals(event.getSourceCode()) || SignalSupport.isTaskChannelIncident(event)
                || !Objects.equals(watch.signalId(), event.getRepresentativeSignalId()) || through == null || through.isAfter(now)) return;
        recovered(event, reason, now, through);
    }

    /** 每个环境一轮只计一次，失败即打断。暂停、移除配置或只查通一个库均不构成恢复。 */
    @Transactional
    public void channelRound(String environment, Set<Long> succeeded, Set<Long> failed, LocalDateTime now) {
        for (var id : failed) incidents.rememberFailure(environment, id, now);
        var ids = incidents.channelIncidents(environment);
        if (ids.isEmpty()) return;
        boolean ok = !succeeded.isEmpty() && failed.isEmpty() && succeeded.containsAll(incidents.failedMonitors(environment));
        boolean stopped = false;
        for (Long id : ids) {
            var event = incidents.lockById(id);
            if (event == null || !SignalSupport.ACTIVE.equals(event.getStatus())) continue;
            if (!ok) {
                incidents.normalCount(id, 0);
            } else if (incidents.recordNormal(id, now.withSecond(0).withNano(0)) == 1 && event.getNormalCount() > 0) {
                stopped |= recovered(event, "同环境全部采集目标连续两轮成功", now, now);
            }
        }
        if (stopped) incidents.clearFailures(environment, now);
    }

    /** 已持有本轮行锁。正常采样须在最新异常之后，并且与该异常对应。 */
    boolean recovered(SignalIncidentEntity event, String reason, LocalDateTime now, LocalDateTime through) {
        if (elk(event) || through == null || !SignalSupport.ACTIVE.equals(event.getStatus())
                || event.getLastObservedAt() != null && through.isBefore(event.getLastObservedAt())) return false;
        return stop(event, "system", reason, now, through, "AUTO");
    }

    private boolean stop(SignalIncidentEntity event, String operator, String reason, LocalDateTime now,
                         LocalDateTime through, String disposition) {
        boolean automatic = "AUTO".equals(disposition);
        String detail = SignalSupport.abbreviate(reason, 1000);
        if (incidents.stop(event.getId(), now, operator, detail, through, disposition) != 1) return false;
        decisions.recover(event, detail, now.toInstant(ZoneOffset.UTC));
        if (automatic && event.getRelatedTicketId() != null) closePatrolTicket(event, detail, now);
        notifier.audit("SIGNAL_STOP", "SIGNAL_INCIDENT", event.getId().toString(), Map.of(
                "reason", detail, "through", through.toString(), "operator", operator, "automatic", automatic));
        return true;
    }

    private static boolean related(SignalIncidentEntity event, IterationTicketEntity ticket) {
        return Objects.equals(event.getRelatedTicketId(), ticket.getId())
                && Objects.equals(event.getBusinessLineCode(), ticket.getBusinessLineCode())
                && Objects.equals(event.getEnvironmentCode(), ticket.getEnvironmentCode())
                && Objects.equals(event.getFingerprint(), ticket.getSignature());
    }

    private void closePatrolTicket(SignalIncidentEntity event, String reason, LocalDateTime now) {
        var ticket = tickets.lockById(event.getRelatedTicketId());
        if (ticket == null || !related(event, ticket) || !"AGENT_PATROL".equals(ticket.getSourceType())) return;
        String from = ticket.getStatus();
        if (IterationTicketStateRules.CLOSED.equals(from) || IterationTicketStateRules.RELEASED.equals(from)) return;
        String note = "事件 #" + event.getId() + " 已自动恢复，" + reason;
        String keep = null;
        if (!incidents.activeForTicket(ticket.getId()).isEmpty()) keep = "还有未恢复事件";
        else if (ticket.getAssessmentId() != null) keep = "分级处置需独立复核";
        else if (!IterationTicketStateRules.PENDING_DEV.equals(from) || ticket.getDevConversationId() != null
                || ticket.getCommitSha() != null || ticket.getMrUrl() != null || ticket.getDevCompletedAt() != null) keep = "已有研发工作";
        if (keep == null) {
            ticket.setStatus(IterationTicketStateRules.CLOSED);
            ticket.setClosedReason(SignalSupport.abbreviate(note, 500));
            ticket.setClosedAt(now);
            ticket.setUpdatedAt(now);
            if (tickets.updateWithVersion(ticket) != 1) throw new IllegalStateException("恢复时工单版本已变化");
        } else {
            note += "，保留工单，" + keep;
        }
        logs.insert(new IterationTicketLogEntity(null, ticket.getId(), keep == null ? "CLOSE" : "SIGNAL_RECOVERED",
                from, ticket.getStatus(), "system", note, now));
    }
}
