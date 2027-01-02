package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.dao.ops.grading.PatrolAssessmentMapper;
import cn.aslight.workhub.dao.ops.grading.PatrolDeliveryMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketMapper;
import cn.aslight.workhub.model.ops.grading.PatrolAssessment;
import cn.aslight.workhub.model.ops.grading.PatrolRisk;
import cn.aslight.workhub.service.ticket.PatrolTicketProjection;
import cn.aslight.workhub.service.ops.signal.SignalLifecycleService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.util.*;

import static cn.aslight.workhub.model.ops.grading.PatrolAssessment.Status.*;
import static cn.aslight.workhub.model.ops.grading.PatrolGrade.*;
import static cn.aslight.workhub.service.ops.grading.PatrolAction.Code.*;
import static cn.aslight.workhub.service.ops.grading.PatrolException.conflict;
import static cn.aslight.workhub.service.ops.grading.PatrolJournal.*;

/** 写入口。幂等查找先于版本检查，授权基于当前登录人和当前有效值班表。 */
@Service
public class PatrolHandlingService {
    @Autowired
    private SignalLifecycleService signalLifecycle;
    private final PatrolAssessmentMapper store;
    private final PatrolDeliveryMapper deliveries;
    private final IterationTicketMapper tickets;
    private final PatrolJournal journal;
    private final PatrolDecisionService decisions;
    private final PatrolEvaluation evaluation;
    private final PatrolTicketProjection projection;
    private final PatrolProof proof;
    private final PatrolAccess access;
    private final PatrolSecurityAudit audit;
    private final PatrolActionPolicy policy;
    private final PatrolApprovals approvals;
    private final PatrolRechecks rechecks;
    private final ObjectMapper json;
    private Clock clock = Clock.systemUTC();

    @Autowired
    public PatrolHandlingService(PatrolAssessmentMapper store, PatrolDeliveryMapper deliveries, IterationTicketMapper tickets,
                                 PatrolJournal journal, PatrolDecisionService decisions, PatrolEvaluation evaluation,
                                 PatrolTicketProjection projection, PatrolProof proof, PatrolAccess access,
                                 PatrolSecurityAudit audit, PatrolActionPolicy policy, PatrolApprovals approvals,
                                 PatrolRechecks rechecks, ObjectMapper json) {
        this.store = store;
        this.deliveries = deliveries;
        this.tickets = tickets;
        this.journal = journal;
        this.decisions = decisions;
        this.evaluation = evaluation;
        this.projection = projection;
        this.proof = proof;
        this.access = access;
        this.audit = audit;
        this.policy = policy;
        this.approvals = approvals;
        this.rechecks = rechecks;
        this.json = json;
    }

    @Transactional
    public PatrolAssessment execute(long id, PatrolAction command, String user) {
        return executeLocked(id, null, command, user);
    }

    /** 旧工单入口必须仍指向该处置的当前单，防止历史链接操作到后继工单。 */
    @Transactional
    public PatrolAssessment executeForTicket(long id, long ticketId, PatrolAction command, String user) {
        return executeLocked(id, ticketId, command, user);
    }

    private PatrolAssessment executeLocked(long id, Long ticketId, PatrolAction command, String user) {
        var viewer = access.viewer(user);
        var row = store.lock(id);
        var a = journal.read(row);
        viewer.requireVisible(a);
        String actor = viewer.name();
        String key = "request:" + digest(actor + "/" + id + "/" + command.action() + "/" + command.requestId());
        String hash = command.hash(json);
        var original = store.lockEvent(key);
        if (original != null) {
            if (!hash.equals(original.requestHash())) throw conflict("同一请求号已提交不同内容");
            var result = journal.read(original.stateJson());
            if (ticketId != null && !ticketId.equals(result.ticketId)) throw conflict("请求不属于该工单");
            return result;
        }
        if (ticketId != null && !ticketId.equals(a.ticketId)) throw conflict("当前整改工单已变化，请刷新处置");
        if (command.expectedVersion() != a.version) throw conflict("处置版本已变化，请刷新后重试");
        try {
            boolean delivered = command.action() == FOLLOW_UP && a.ticketId != null && !store.delivered(List.of(a.id)).isEmpty();
            if (!policy.allowed(a, viewer, delivered).contains(command.action())) {
                throw new AccessDeniedException("当前身份或处置状态不允许该动作");
            }
            Instant now = clock.instant();
            a.updatedAt = now;
            PatrolDeadline.recordOverdue(a, now);
            var notice = handle(a, command, viewer, now);
            switch (command.action()) {
                case ACK, START, PROGRESS, CONTROL, SCHEDULE, CONVERT, FOLLOW_UP, RECHECK, RETRY_RECHECK,
                     REQUEST_DOWNGRADE, REQUEST_EXTENSION -> a.handlers.add(actor);
                default -> { }
            }
            if (!policy.automatic(a)) notice = null;
            var reason = command.optional("reason", 500);
            if (switch (command.action()) {
                case VERIFY, ASSIGN, CONVERT, FOLLOW_UP, APPROVE_BUSINESS, APPROVE_SYSTEM, APPROVE_DOWNGRADE, REJECT_CHANGE,
                     RETRY_RECHECK, RETURN, CONFIRM, TERMINATE, REOPEN, NEW_ROUND, RESTORE_ROUND, CONFIRM_DELIVERY -> true;
                default -> false;
            } && reason == null) throw new IllegalArgumentException("请填写操作理由");
            boolean create = command.action() == CONVERT || command.action() == FOLLOW_UP
                    || command.action() == VERIFY && a.ticketAllowed && a.grade != null && ranked(a.grade.currentSeverity())
                    && a.active() && ranked(a.currentSeverity) && !"P3".equals(a.currentSeverity);
            if (create && (!viewer.has("demand:ticket:operate") || !viewer.allowed(a.businessLineCode, a.environmentCode, false))) {
                throw new AccessDeniedException("自动关联工单需要对应的工单操作权限");
            }
            if (command.action() != CONFIRM_DELIVERY && command.action() != POSTMORTEM) {
                projection.write(a, actor, command.action().name(), null, create, false);
            }
            journal.save(a, row.stateJson(), new Entry(key, command.action().name(), actor, command.requestId(), hash,
                    reason, null, null, a.incidentId), notice);
            if (a.handlingStatus == CLOSED && (command.action() == REVIEW || command.action() == CONFIRM)) {
                if (a.ticketId != null && a.incidentId != null) {
                    var time = java.time.LocalDateTime.ofInstant(now, java.time.ZoneOffset.UTC);
                    signalLifecycle.ticketResolved(tickets.findById(a.ticketId), actor, "分级处置验收结案", time, time);
                }
                rechecks.propose(a, actor);
            }
            return a;
        } catch (AccessDeniedException ex) {
            audit.denied(actor, command.action().name(), id, a.ticketId == null ? "ops:system-alert:update" : "demand:ticket:operate");
            throw ex;
        }
    }

    private String handle(PatrolAssessment a, PatrolAction cmd, PatrolAccess.Viewer viewer, Instant now) {
        String actor = viewer.name();
        switch (cmd.action()) {
            case VERIFY -> {
                var input = proof.verify(a, cmd, viewer, now);
                var standard = evaluation.currentStandard();
                // 手工补证可保留草稿重新核对，旧版条款不能写入本轮工单。
                Integer revision = input.risk().standardRevision();
                if (revision != null && revision != standard.revision()) {
                    throw conflict("分级标准已更新至 " + standard.version() + "，请按当前版本重新核实条款");
                }
                var grade = evaluation.grade(input, now, standard);
                if (a.ticketId == null && a.previousId == null && ranked(grade.currentSeverity())) projection.adopt(a);
                return decisions.applyVerified(a, input, grade, now);
            }
            case ACK -> {
                if (cmd.body().has("ticketVersion")) {
                    var ticket = a.ticketId == null ? null : tickets.lockById(a.ticketId);
                    var version = cmd.body().get("ticketVersion");
                    if (ticket == null || !version.isIntegralNumber() || ticket.getVersion() != version.asLong()) {
                        throw conflict("工单版本已变化，请刷新后重试");
                    }
                }
                a.nextAction = cmd.text("nextAction", 500);
                a.nextUpdateAt = cmd.future("nextUpdateAt", now);
                a.acknowledgedAt = now;
                a.acknowledgedBy = actor;
                a.owner = actor;
                if (a.handlingStatus == AWAITING_ACK) a.handlingStatus = PROCESSING;
                evaluation.refresh(a);
            }
            case START, PROGRESS -> {
                if (cmd.action() == START) a.startedAt = now;
                a.lastProgress = cmd.text("progress", 1000);
                a.lastProgressAt = now;
                a.nextUpdateAt = cmd.future("nextUpdateAt", now);
                a.timing = a.timing.progress(now, a.nextUpdateAt);
            }
            case ASSIGN -> {
                String owner = cmd.text("owner", 64);
                if (owner.equals(a.reviewer)) throw conflict("不能将待确认处置转派给本次复核人");
                access.requireOwner(a, owner);
                a.owner = owner;
                evaluation.refresh(a);
                return "ASSIGNED";
            }
            case CONTROL -> {
                String owner = cmd.text("permanentOwner", 64);
                access.requireOwner(a, owner);
                a.controlWarned = false;
                a.control = new PatrolAssessment.Control(cmd.text("evidence", 1000), cmd.text("remainingRisk", 500),
                        cmd.future("until", now), cmd.text("expiryAlert", 500), owner, cmd.future("permanentDueAt", now));
                if (a.startedAt == null) a.startedAt = now;
                a.controlledAt = now;
                a.handlingStatus = CONTROLLED;
                a.nextUpdateAt = null;
                a.nextAction = "落实永久整改并提交复查";
                if (urgent(a.peakSeverity) && a.reviewDueAt == null && a.postmortem == null) {
                    a.reviewDueAt = evaluation.reviewDue(now, a.timing.calendarVersion());
                }
            }
            case SCHEDULE -> {
                String owner = cmd.text("owner", 64);
                access.requireOwner(a, owner);
                a.plan = new PatrolAssessment.Plan(cmd.text("iteration", 100), owner, cmd.future("acceptanceAt", now));
                a.owner = owner;
                a.handlingStatus = SCHEDULED;
                a.nextUpdateAt = a.plan.acceptanceAt();
                a.nextAction = "按迭代计划完成整改并提交验收";
                evaluation.refresh(a);
            }
            case CONVERT -> {
                if (a.ticketId != null || !a.ticketAllowed) throw conflict("已有关联工单或来源未授权建单");
                if (a.previousId == null) projection.adopt(a);
            }
            case FOLLOW_UP -> {
                projection.prepareSuccessor(a);
                a.fixVersion = null;
                a.fixEvidence = null;
                a.acceptanceCriteria = null;
                a.attemptId = null;
                a.retryable = false;
                a.submittedAt = null;
                a.nextAction = cmd.text("reason", 500);
            }
            case REQUEST_DOWNGRADE -> approvals.requestDowngrade(a, cmd, actor);
            case REQUEST_EXTENSION -> approvals.requestExtension(a, cmd, actor, now);
            case APPROVE_DOWNGRADE -> approvals.approveDowngrade(a, cmd, actor);
            case APPROVE_BUSINESS, APPROVE_SYSTEM -> approvals.approveExtension(a, cmd, actor, now);
            case REJECT_CHANGE -> a.pendingChange = null;
            case RECHECK -> rechecks.request(a, cmd, actor, now);
            case RETRY_RECHECK -> rechecks.retry(a, actor, now);
            case REVIEW -> {
                rechecks.requirePassed(a);
                a.reviewer = actor;
                a.reviewerEvidence = cmd.text("evidence", 1000) + "\n" + cmd.text("businessMetrics", 500);
                if ("ACCOUNTING".equals(a.domain) || a.trustedFacts.stream().anyMatch(f -> switch (f) {
                    case FUND_LOSS, ACCOUNTING_ERROR, REPEATED_DEBIT_ONGOING -> true;
                    default -> false;
                })) a.reviewerEvidence += "\n对账 " + cmd.text("reconciliation", 500);
                if (a.trustedFacts.contains(PatrolRisk.Fact.RECOVERY_POINT_EXCEEDED)) {
                    a.reviewerEvidence += "\n隔离恢复 " + cmd.text("restoreTest", 500);
                }
                if (!urgent(a.peakSeverity)) PatrolDecisionService.finish(a, CLOSED, now);
                else {
                    if (a.reviewDueAt == null && a.postmortem == null) {
                        a.reviewDueAt = evaluation.reviewDue(a.resolvedAt == null ? now : a.resolvedAt, a.timing.calendarVersion());
                    }
                    a.nextAction = "等待独立值班负责人确认";
                }
            }
            case CONFIRM -> {
                rechecks.requirePassed(a);
                a.confirmer = actor;
                PatrolDecisionService.finish(a, CLOSED, now);
            }
            case RETURN -> {
                String owner = cmd.text("owner", 64);
                access.requireOwner(a, owner);
                a.owner = owner;
                a.nextAction = cmd.text("reason", 500);
                a.handlingStatus = PROCESSING;
                a.submittedAt = null;
                a.resolvedAt = null;
                a.reviewer = null;
                a.nextUpdateAt = now.plusSeconds(3600);
                evaluation.refresh(a);
                return "RETURN";
            }
            case REOPEN -> {
                Long active = store.active(a.businessLineCode, a.environmentCode, a.signature);
                if (active != null) throw conflict("已有活动处置，请从复发记录选择恢复原处置");
                reopen(a);
                return "REOPEN";
            }
            case TERMINATE -> {
                String type = cmd.text("terminationType", 32);
                if (!Set.of("CANCELLED", "FALSE_POSITIVE", "DUPLICATE").contains(type)) throw new IllegalArgumentException("终止类型无效");
                if ("DUPLICATE".equals(type)) {
                    long target = cmd.id("duplicateId");
                    var duplicate = journal.read(store.find(target));
                    viewer.requireVisible(duplicate);
                    if (target == a.id || !duplicate.active() || !duplicate.businessLineCode.equals(a.businessLineCode)
                            || !duplicate.environmentCode.equals(a.environmentCode)) throw conflict("重复单须关联同一范围内其他活动处置");
                    a.duplicateId = target;
                }
                a.terminationType = type;
                PatrolDecisionService.finish(a, TERMINATED, now);
            }
            case NEW_ROUND -> {
                a.handlingStatus = UNVERIFIED;
                a.verifyDueAt = now;
                a.needsVerification = true;
                return "WARNING";
            }
            case RESTORE_ROUND -> {
                restoreRound(a, viewer, now);
                return null;
            }
            case CONFIRM_DELIVERY -> {
                var delivery = deliveries.lock(cmd.id("deliveryId"));
                if (delivery == null || !a.id.equals(delivery.assessmentId())) throw PatrolException.missing();
                if (!cmd.body().path("received").isBoolean()) throw new IllegalArgumentException("请核对真实收件回执");
                boolean sent = cmd.body().path("received").asBoolean();
                if (!sent) {
                    var event = store.eventById(delivery.eventId());
                    if (!PatrolJournal.eligible(a) || !"P0".equals(delivery.severity())
                            || !Set.of("ALERT", "UPGRADE", "REMINDER").contains(delivery.kind())
                            || event == null || !java.util.Objects.equals(a.p0NoticeVersion, event.version())
                            || "REMINDER".equals(delivery.kind()) && !PatrolDeadline.overdueForNotice(a, now)) {
                        throw conflict("此消息已不符合当前巡检通知条件，不能重发");
                    }
                }
                if (deliveries.confirm(delivery.id(), sent ? "SENT" : "PENDING", "由 " + actor + " 核对回执",
                        sent ? null : utc(now), sent ? utc(now) : null, utc(now)) != 1) throw conflict("回执已经处理");
            }
            case POSTMORTEM -> {
                a.postmortem = cmd.text("evidence", 1000);
                a.reviewDueAt = null;
            }
        }
        return null;
    }

    private void reopen(PatrolAssessment a) {
        a.activeKey = 0;
        a.closedAt = null;
        a.resolvedAt = null;
        a.submittedAt = null;
        a.control = null;
        a.controlledAt = null;
        a.attemptId = null;
        a.reviewer = null;
        a.confirmer = null;
        a.handlingStatus = a.acknowledgedAt == null ? AWAITING_ACK : PROCESSING;
        a.nextAction = "误关重开，请重新处置和复查";
        a.reminderAt = null;
        evaluation.refresh(a);
    }

    private void restoreRound(PatrolAssessment a, PatrolAccess.Viewer viewer, Instant now) {
        String actor = viewer.name();
        if (a.previousId == null) {
            projection.restoreHistorical(a);
            reopen(a);
            return;
        }
        var previous = store.lock(a.previousId);
        var original = journal.read(previous);
        viewer.requireVisible(original);
        if (!viewer.operate(original)) throw new AccessDeniedException("无权恢复原处置");
        if (original.active() || original.handlingStatus != CLOSED || !a.businessLineCode.equals(original.businessLineCode)
                || !a.environmentCode.equals(original.environmentCode) || !a.signature.equals(original.signature)) {
            throw conflict("历史处置不能恢复，请确认新一轮复发");
        }
        a.restoredId = original.id;
        a.terminationType = "RESTORED";
        PatrolDecisionService.finish(a, TERMINATED, now);
        // 同一事务先释放活动唯一键，再恢复原轮次。外层会为复发记录写完整的终止事件。
        if (store.release(a.id, a.version) != 1) throw conflict("复发待办已变化");
        original.updatedAt = now;
        original.recurrenceCount++;
        original.lastAnomalyAt = a.lastAnomalyAt;
        original.alertSeverity = highest(original.alertSeverity, a.alertSeverity);
        original.needsVerification = true;
        original.verifyDueAt = now;
        reopen(original);
        projection.write(original, actor, "RESTORE_ROUND", null, false, false);
        journal.save(original, previous.stateJson(), new Entry("restore:" + a.id, "REOPEN", actor, null, null,
                "恢复原处置，关联复发 #" + a.id, null, null, a.incidentId), "REOPEN");
    }
}
