package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.model.ops.OncallRole;
import cn.aslight.workhub.model.ops.grading.PatrolAssessment;
import cn.aslight.workhub.service.ops.ClosedLoopSwitches;
import org.springframework.stereotype.Service;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

import static cn.aslight.workhub.model.ops.grading.PatrolAssessment.Status.*;
import static cn.aslight.workhub.service.ops.grading.PatrolAction.Code.*;

/** 详情、列表和提交使用同一组动作权限。提交前仍需锁定当前版本并校验证据。 */
@Service
public class PatrolActionPolicy {
    private final PatrolGradingSettings settings;
    private final ClosedLoopSwitches switches;

    public PatrolActionPolicy(PatrolGradingSettings settings, ClosedLoopSwitches switches) {
        this.settings = settings;
        this.switches = switches;
    }

    boolean automatic(PatrolAssessment a) {
        return settings.live(a.businessLineCode, a.environmentCode);
    }

    public List<PatrolAction.Code> allowed(PatrolAssessment a, PatrolAccess.Viewer viewer) {
        return allowed(a, viewer, false);
    }

    public List<PatrolAction.Code> allowed(PatrolAssessment a, PatrolAccess.Viewer viewer, boolean delivered) {
        var actions = EnumSet.noneOf(PatrolAction.Code.class);
        if (!viewer.visible(a) || !viewer.operate(a)) return List.of();
        if (a.restricted()) {
            return viewer.restricted() && settings.mode() == PatrolGradingSettings.Mode.LIVE && a.active()
                    ? List.of(VERIFY, TERMINATE) : List.of();
        }
        var mode = settings.mode(a.businessLineCode, a.environmentCode);
        if (mode != PatrolGradingSettings.Mode.LIVE && mode != PatrolGradingSettings.Mode.PAUSED) return List.of();
        String name = viewer.name();
        boolean lead = viewer.role(a, OncallRole.DUTY_LEAD);
        boolean onCall = viewer.role(a, OncallRole.PRIMARY) || viewer.role(a, OncallRole.BACKUP);
        boolean developer = viewer.role(a, OncallRole.DEV_OWNER);
        boolean business = viewer.role(a, OncallRole.BIZ_OWNER);
        boolean owner = name.equals(a.owner);
        boolean handler = onCall || lead || developer || owner;
        boolean independent = !owner && !name.equals(a.acknowledgedBy) && !a.handlers.contains(name);
        if (mode == PatrolGradingSettings.Mode.PAUSED) {
            if (!a.active()) return List.of();
            if (a.acknowledgedAt == null && handler && (a.owner == null || owner || lead)) actions.add(ACK);
            if (owner || lead) actions.add(ASSIGN);
            if (owner && a.acknowledgedAt != null) actions.add(PROGRESS);
            return List.copyOf(actions);
        }
        if (lead && viewer.signals()) actions.add(CONFIRM_DELIVERY);
        if (a.reviewDueAt != null && (lead || owner)) actions.add(POSTMORTEM);
        if (!a.active()) {
            if (lead && independent && a.handlingStatus == CLOSED) actions.add(REOPEN);
            return List.copyOf(actions);
        }
        if (a.handlingStatus == RECURRENCE) {
            if (lead && independent) {
                actions.add(NEW_ROUND);
                if (a.previousTicketId == null && a.previousId != null || a.previousTicketId != null
                        && viewer.has("demand:ticket:operate") && viewer.allowed(a.businessLineCode, a.environmentCode, false)) {
                    actions.add(RESTORE_ROUND);
                }
            }
            return List.copyOf(actions);
        }
        if (a.acknowledgedAt == null && handler && (a.owner == null || owner || lead)) actions.add(ACK);
        if (owner || lead) actions.add(ASSIGN);
        if (owner && a.acknowledgedAt != null && a.handlingStatus != AWAITING_CONFIRMATION) {
            if (a.startedAt == null) actions.add(START);
            actions.add(PROGRESS);
        }
        if ((handler || business) && a.handlingStatus != RECHECKING && a.handlingStatus != AWAITING_CONFIRMATION) actions.add(VERIFY);
        if (lead && independent) actions.add(TERMINATE);
        if (a.handlingStatus == UNVERIFIED || a.currentSeverity == null) return List.copyOf(actions);
        if (a.handlingStatus == AWAITING_CONFIRMATION) {
            if (independent && (lead || onCall || business || developer)) {
                actions.add(RETURN);
                if (a.reviewer == null) actions.add(REVIEW);
                else if (lead && !name.equals(a.reviewer)) actions.add(CONFIRM);
            }
            return List.copyOf(actions);
        }
        if (a.handlingStatus == RECHECKING) return List.copyOf(actions);
        boolean processing = Set.of(PROCESSING, CONTROLLED, IMPROVEMENT, SCHEDULED).contains(a.handlingStatus);
        if (processing && owner && a.acknowledgedAt != null) {
            if (!"P3".equals(a.currentSeverity)) actions.add(CONTROL);
            if ("P3".equals(a.currentSeverity) && a.plan == null) actions.add(SCHEDULE);
            if (a.ticketId == null && a.ticketAllowed && viewer.has("demand:ticket:operate")
                    && viewer.allowed(a.businessLineCode, a.environmentCode, false)) actions.add(CONVERT);
            if (delivered && a.ticketId != null && a.ticketAllowed) actions.add(FOLLOW_UP);
            if (switches.recheck()) {
                actions.add(RECHECK);
                if (a.attemptId != null && a.retryable) actions.add(RETRY_RECHECK);
            }
            if (a.pendingChange == null) {
                if (!"P3".equals(a.currentSeverity) && a.trustedFacts.isEmpty()) actions.add(REQUEST_DOWNGRADE);
                if (!a.remediationOverdue && (a.timing.fixDueAt() != null || a.timing.submitDueAt() != null)) actions.add(REQUEST_EXTENSION);
            }
        }
        var change = a.pendingChange;
        if (change != null && !name.equals(change.requester()) && independent) {
            if ("DOWNGRADE".equals(change.type()) && lead && a.trustedFacts.isEmpty()) actions.add(APPROVE_DOWNGRADE);
            if ("EXTENSION".equals(change.type()) && !a.remediationOverdue) {
                if (business && change.businessApprover() == null && !name.equals(change.systemApprover())) actions.add(APPROVE_BUSINESS);
                if (developer && change.systemApprover() == null && !name.equals(change.businessApprover())) actions.add(APPROVE_SYSTEM);
            }
            if (lead || business || developer) actions.add(REJECT_CHANGE);
        }
        return List.copyOf(actions);
    }
}
