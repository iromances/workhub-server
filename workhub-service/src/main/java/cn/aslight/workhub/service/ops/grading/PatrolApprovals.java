package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.model.ops.grading.PatrolAssessment;
import cn.aslight.workhub.model.ops.grading.PatrolAssessment.Change;
import org.springframework.stereotype.Service;

import java.time.Instant;

import static cn.aslight.workhub.model.ops.grading.PatrolGrade.*;
import static cn.aslight.workhub.service.ops.grading.PatrolAction.Code.APPROVE_BUSINESS;
import static cn.aslight.workhub.service.ops.grading.PatrolException.conflict;

/** 强制规则仍有效时不可降级。延期只变更指定整改目标，不修改已发生的超窗事实。 */
@Service
public class PatrolApprovals {
    private final PatrolProof proof;
    private final PatrolEvaluation evaluation;

    public PatrolApprovals(PatrolProof proof, PatrolEvaluation evaluation) {
        this.proof = proof;
        this.evaluation = evaluation;
    }

    public void requestDowngrade(PatrolAssessment a, PatrolAction cmd, String actor) {
        String severity = cmd.text("severity", 2);
        if (!ranked(severity) || !higher(a.currentSeverity, severity)) throw new IllegalArgumentException("目标级别必须低于当前级别");
        if (!a.trustedFacts.isEmpty()) throw conflict("强制规则仍然生效");
        if (a.grade == null || a.grade.currentSeverity() == null || higher(a.grade.currentSeverity(), severity)) {
            throw conflict("请先补充支持降级的剩余风险证据");
        }
        proof.validate(a, cmd.refs());
        a.pendingChange = new Change("DOWNGRADE", actor, cmd.text("reason", 500), severity, null, cmd.refs(), null, null);
    }

    public void approveDowngrade(PatrolAssessment a, PatrolAction cmd, String actor) {
        var request = a.pendingChange;
        if (actor.equals(request.requester()) || !a.trustedFacts.isEmpty() || a.grade == null
                || a.grade.currentSeverity() == null || higher(a.grade.currentSeverity(), request.severity())) {
            throw conflict("证据已变化或仍有强制升级依据");
        }
        proof.validate(a, request.evidenceRefs());
        proof.validate(a, cmd.refs());
        a.currentSeverity = request.severity();
        a.pendingChange = null;
        a.alertSeverity = null;
        a.needsVerification = false;
        a.verifyDueAt = null;
        evaluation.refresh(a);
    }

    public void requestExtension(PatrolAssessment a, PatrolAction cmd, String actor, Instant now) {
        String type = cmd.text("targetType", 10);
        boolean submit = "SUBMIT".equals(type);
        if (!submit && !"FIX".equals(type)) throw new IllegalArgumentException("仅整改或提交复查目标可延期");
        var deadline = submit ? a.timing.submitDueAt() : a.timing.fixDueAt();
        Instant next = cmd.future("targetDate", now);
        if (deadline == null || !deadline.isAfter(now) || !next.isAfter(deadline) || a.remediationOverdue) {
            throw conflict("目标不存在、已经到期或延期时刻无效");
        }
        proof.validate(a, cmd.refs());
        a.extensionRequestedForSubmit = submit;
        a.pendingChange = new Change("EXTENSION", actor, cmd.text("reason", 500), null, next, cmd.refs(), null, null);
    }

    public void approveExtension(PatrolAssessment a, PatrolAction cmd, String actor, Instant now) {
        var request = a.pendingChange;
        boolean submit = a.extensionRequestedForSubmit;
        Instant deadline = submit ? a.timing.submitDueAt() : a.timing.fixDueAt();
        if (deadline == null || !deadline.isAfter(now) || a.remediationOverdue) throw conflict("已到期，不可延期");
        String business = cmd.action() == APPROVE_BUSINESS ? actor : request.businessApprover();
        String system = cmd.action() == APPROVE_BUSINESS ? request.systemApprover() : actor;
        if (actor.equals(request.requester()) || actor.equals(business) && actor.equals(system)) {
            throw conflict("须由申请人之外的业务和系统负责人分别确认");
        }
        proof.validate(a, request.evidenceRefs());
        if (business == null || system == null) {
            a.pendingChange = new Change(request.type(), request.requester(), request.reason(), null,
                    request.targetDate(), request.evidenceRefs(), business, system);
        } else {
            a.timing = a.timing.withRemediation(request.targetDate(), submit);
            a.extendedUntil = request.targetDate();
            a.extensionForSubmit = submit;
            a.pendingChange = null;
        }
    }
}
