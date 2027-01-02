package cn.aslight.workhub.service.ticket;

import cn.aslight.workhub.dao.ops.PatrolAlertStateMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketLogMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketMapper;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.ops.grading.PatrolAssessment;
import cn.aslight.workhub.model.ops.grading.PatrolTiming;
import cn.aslight.workhub.model.ticket.IterationTicketEntity;
import cn.aslight.workhub.model.ticket.IterationTicketLogEntity;
import cn.aslight.workhub.service.collaboration.TicketBaselineGuard;
import cn.aslight.workhub.service.ops.grading.PatrolException;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Objects;

import static cn.aslight.workhub.model.ops.grading.PatrolGrade.*;

/** 工单只投影已确认处置，不把预警当作工单等级。调用前须已锁定处置。 */
@Service
public class PatrolTicketProjection {
    private final IterationTicketMapper tickets;
    private final IterationTicketLogMapper logs;
    private final TicketBaselineGuard guard;
    private final PatrolTicketAttribution attribution;
    private final PatrolAlertStateMapper alerts;

    public PatrolTicketProjection(IterationTicketMapper tickets, IterationTicketLogMapper logs, TicketBaselineGuard guard,
                                  PatrolTicketAttribution attribution, PatrolAlertStateMapper alerts) {
        this.alerts = alerts;
        this.attribution = attribution;
        this.tickets = tickets;
        this.logs = logs;
        this.guard = guard;
    }

    /** 首次接管继承历史时限、等级及实际接手。保留关闭结论，上线单可继续挂处置。 */
    public void adopt(PatrolAssessment a) {
        if (a.ticketId != null || a.restricted() || !a.ticketAllowed || a.previousId != null) return;
        var old = tickets.lockPatrolBySignature(a.businessLineCode, a.environmentCode, a.signature);
        if (old == null || !Objects.equals(a.signature, old.getSignature())) return;
        if (IterationTicketStateRules.CLOSED.equals(old.getStatus()) || old.getAssessmentId() != null) {
            a.previousTicketId = old.getId();
            a.handlingStatus = PatrolAssessment.Status.RECURRENCE;
            return;
        }
        inherit(a, old);
        if ("P0".equals(old.getSeverity())) {
            var state = alerts.lock(a.businessLineCode, a.environmentCode, a.signature);
            if (state != null && state.coversTicket(old.getId(), old.getCreatedAt())) {
                a.lastP0NoticeAt = instant(state.lastNoticeAt());
                a.p0NoticeVersion = 0L;
            }
        }
    }

    public void restoreHistorical(PatrolAssessment a) {
        var old = tickets.lockById(a.previousTicketId);
        if (old == null || old.getAssessmentId() != null || !IterationTicketStateRules.CLOSED.equals(old.getStatus())
                || !a.businessLineCode.equals(old.getBusinessLineCode()) || !a.environmentCode.equals(old.getEnvironmentCode())
                || !a.signature.equals(old.getSignature())) throw new IllegalArgumentException("原工单状态或范围已变化");
        inherit(a, old);
    }

    /** 仅限明确提出新开发工作。锁内再次确认原单终态且没有其他活动巡检单。 */
    public void prepareSuccessor(PatrolAssessment a) {
        var prior = tickets.lockById(a.ticketId);
        if (prior == null || !a.id.equals(prior.getAssessmentId()) || !a.signature.equals(prior.getSignature())
                || !a.businessLineCode.equals(prior.getBusinessLineCode()) || !a.environmentCode.equals(prior.getEnvironmentCode())
                || !IterationTicketStateRules.RELEASED.equals(prior.getStatus()) && !IterationTicketStateRules.CLOSED.equals(prior.getStatus())) {
            throw PatrolException.conflict("当前工单尚未结束或已发生变化");
        }
        var current = tickets.lockPatrolBySignature(a.businessLineCode, a.environmentCode, a.signature);
        if (current == null || !prior.getId().equals(current.getId())) throw PatrolException.conflict("该问题已有其他整改工单");
        a.predecessorTicketId = a.ticketId;
        a.ticketId = null;
    }

    private void inherit(PatrolAssessment a, IterationTicketEntity old) {
        a.ticketId = old.getId();
        a.initialSeverity = old.getInitialSeverity() == null ? old.getSeverity() : old.getInitialSeverity();
        a.currentSeverity = old.getSeverity();
        a.peakSeverity = highest(old.getPeakSeverity(), old.getSeverity());
        a.acknowledgedAt = instant(old.getAcknowledgedAt());
        a.acknowledgedBy = old.getAcknowledgedBy();
        a.owner = old.getAcknowledgedBy();
        var detected = instant(old.getFirstSeenAt() == null ? old.getCreatedAt() : old.getFirstSeenAt());
        if (detected != null && detected.isBefore(a.detectedAt)) {
            a.detectedAt = detected;
            a.detectedSource = old.getFirstSeenSource() == null ? "CREATED_AT" : old.getFirstSeenSource();
        }
        a.lastAnomalyAt = instant(old.getLastSeenAt());
        a.timing = new PatrolTiming(instant(old.getRespondDueAt()), null, null, null, instant(old.getResolveDueAt()),
                null, null, false, null, null);
        a.handlingStatus = a.acknowledgedAt == null ? PatrolAssessment.Status.AWAITING_ACK : PatrolAssessment.Status.PROCESSING;
    }

    public void write(PatrolAssessment a, String actor, String action, AgentRunEntity run, boolean create, boolean increment) {
        if (!a.ticketAllowed || !ranked(a.currentSeverity) || a.restricted() || a.handlingStatus == PatrolAssessment.Status.RECURRENCE) return;
        if (a.ticketId == null && !create) return;
        boolean fresh = a.ticketId == null;
        var ticket = fresh ? new IterationTicketEntity() : tickets.lockById(a.ticketId);
        if (ticket == null) throw new IllegalStateException("处置关联的工单不存在");
        var now = utc(a.updatedAt);
        if (fresh) {
            ticket.setBusinessLineCode(a.businessLineCode);
            ticket.setEnvironmentCode(a.environmentCode);
            ticket.setSignature(a.signature);
            ticket.setTitle(a.title);
            ticket.setStatus(IterationTicketStateRules.PENDING_DEV);
            ticket.setSourceType(IterationTicketService.SOURCE_PATROL);
            if (run != null) {
                ticket.setSourceAgentId(run.agentId());
                ticket.setSourceConversationId(run.conversationId());
            }
            ticket.setProblemSummary(a.grade == null ? a.title : a.grade.reason());
            ticket.setCreatedBy(actor);
            ticket.setCreatedAt(now);
            ticket.setOccurrenceCount(Math.max(1, a.signalCount));
            ticket.setVersion(0L);
        } else {
            if (!Objects.equals(ticket.getBusinessLineCode(), a.businessLineCode)
                    || !Objects.equals(ticket.getEnvironmentCode(), a.environmentCode)
                    || !Objects.equals(ticket.getSignature(), a.signature)
                    || ticket.getAssessmentId() != null && !a.id.equals(ticket.getAssessmentId())) {
                throw new IllegalStateException("关联工单范围或处置已变化");
            }
            if (increment) ticket.setOccurrenceCount(ticket.getOccurrenceCount() + 1);
        }
        String priorOwner = ticket.getDevOwner();
        if (fresh || "REPORT".equals(action)) attribution.fromReport(ticket, a);
        String previous = ticket.getSeverity();
        ticket.setAssessmentId(a.id);
        ticket.setSeverity(a.currentSeverity);
        ticket.setInitialSeverity(a.initialSeverity);
        ticket.setPeakSeverity(a.peakSeverity);
        ticket.setFirstSeenAt(utc(a.detectedAt));
        ticket.setFirstSeenSource(a.detectedSource);
        ticket.setLastSeenAt(utc(a.lastAnomalyAt == null ? a.detectedAt : a.lastAnomalyAt));
        if (a.runId != null) ticket.setSourceRunId(a.runId);
        if (a.reportId != null) ticket.setSourceReportId(a.reportId);
        if (a.grade != null) ticket.setEvidenceSummary(a.grade.reason() + "\n证据引用 " + String.join("、", a.evidenceRefs));
        ticket.setAcknowledgedAt(utc(a.acknowledgedAt));
        ticket.setAcknowledgedBy(a.acknowledgedBy);
        ticket.setRespondDueAt(utc(a.timing.respondDueAt()));
        ticket.setResolveDueAt(utc(a.timing.fixDueAt()));
        ticket.setUpdatedAt(now);
        if (fresh) {
            IterationTicketService.insertWithNumber(tickets, ticket, now.toLocalDate());
            a.ticketId = ticket.getId();
        } else {
            if (tickets.projectAssessment(ticket) != 1) throw new IllegalStateException("工单版本变化，请刷新后重试");
            if (!Objects.equals(previous, a.currentSeverity)) guard.invalidate(ticket);
        }
        String change = switch (action) {
            case "FOLLOW_UP" -> "新增开发工作，接续工单 #" + a.predecessorTicketId;
            case "CONVERT" -> "人工转单";
            case "REPORT" -> "巡检报告";
            case "SIGNAL" -> "信号更新";
            case "ACK" -> "确认接手";
            case "ASSIGN" -> "转派";
            case "CONTROL" -> "记录临时措施";
            case "SCHEDULE" -> "安排迭代";
            case "START", "PROGRESS" -> "更新进展";
            case "REVIEW", "CONFIRM" -> "复核与结案";
            default -> action;
        };
        String note = "巡检处置 #" + a.id + " " + change + "，"
                + (fresh ? "" : previous + " → ") + a.currentSeverity + (a.overdueOnUpgrade ? "（升级时已超窗）" : "");
        if (priorOwner == null && ticket.getDevOwner() != null) note += "，已按提交作者指派研发负责人 " + ticket.getDevOwner();
        if (fresh && "FOLLOW_UP".equals(action)) {
            var previousTicket = tickets.findById(a.predecessorTicketId);
            logs.insert(new IterationTicketLogEntity(null, a.predecessorTicketId, "PATROL_ASSESSMENT",
                    previousTicket.getStatus(), previousTicket.getStatus(), actor, "后继整改工单 #" + a.ticketId, now));
        }
        logs.insert(new IterationTicketLogEntity(null, a.ticketId, fresh ? "CREATE" : "PATROL_ASSESSMENT",
                fresh ? null : ticket.getStatus(), ticket.getStatus(), actor, note, now));
    }

    private static LocalDateTime utc(Instant value) {
        return value == null ? null : LocalDateTime.ofInstant(value, ZoneOffset.UTC);
    }
    private static Instant instant(LocalDateTime value) {
        return value == null ? null : value.toInstant(ZoneOffset.UTC);
    }
}
