package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.dao.ops.grading.PatrolAssessmentMapper;
import cn.aslight.workhub.dao.ops.signal.SignalIncidentMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.ops.PatrolSeverityStandard;
import cn.aslight.workhub.model.ops.grading.*;
import cn.aslight.workhub.model.ops.signal.SignalIncidentEntity;
import cn.aslight.workhub.service.agent.FindingDecision;
import cn.aslight.workhub.service.ticket.PatrolTicketProjection;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;

import static cn.aslight.workhub.model.ops.grading.PatrolAssessment.Status.*;
import static cn.aslight.workhub.model.ops.grading.PatrolGrade.*;
import static cn.aslight.workhub.service.ops.grading.PatrolJournal.*;

/** 平台已校验一次来源与范围。所有新事实和时钟变化都落在同一轮次，同一事务只有一份对外决定。 */
@Service
public class PatrolDecisionService {
    private final PatrolAssessmentMapper store;
    private final PatrolJournal journal;
    private final PatrolEvaluation evaluation;
    private final PatrolTicketProjection projection;
    private final BusinessLineMapper lines;
    private final SignalIncidentMapper incidents;
    private final PatrolGradingSettings settings;

    public PatrolDecisionService(PatrolAssessmentMapper store, PatrolJournal journal, PatrolEvaluation evaluation,
                                 PatrolTicketProjection projection, BusinessLineMapper lines, SignalIncidentMapper incidents,
                                 PatrolGradingSettings settings) {
        this.store = store;
        this.journal = journal;
        this.evaluation = evaluation;
        this.projection = projection;
        this.lines = lines;
        this.incidents = incidents;
        this.settings = settings;
    }

    public record Finding(String key, AgentRunEntity run, String reportId, String findingKey, String title, String domain,
                          AgentScope scope, String signature, Long incidentId, Instant detectedAt, Instant observedAt,
                          FindingDecision.Outcome outcome, String verificationStatus, PatrolGradingService.Input input,
                          boolean ticket, boolean alert) {}

    @Transactional
    public PatrolAssessment accept(Finding source, Instant now, PatrolSeverityStandard standard) {
        var known = store.event(source.key());
        if (known != null) return journal.read(known.stateJson());
        boolean restricted = source.scope() == null || source.signature() == null || source.signature().isBlank();
        String line = source.scope() == null ? "" : source.scope().businessLineCode();
        String env = source.scope() == null ? "" : source.scope().environmentCode();
        String signature = restricted ? "pending-" + digest(source.key()) : source.signature();
        if (!restricted && !settings.managed(line, env)) throw PatrolException.conflict("当前范围未启用分级受理");
        if (source.incidentId() != null && !restricted) {
            var incident = incidents.lockById(source.incidentId());
            if (incident == null || !"ACTIVE".equals(incident.getStatus()) || !Objects.equals(incident.getActiveKey(), 0L)
                    || !signature.equals(incident.getFingerprint()) || !line.equals(incident.getBusinessLineCode())
                    || !env.equals(incident.getEnvironmentCode())) {
                // 单个批次目标失效，交回调用方记录受限审计。其余合法发现仍能在本事务中受理。
                return null;
            }
        }
        if (!restricted) lines.lockIdByCode(line);
        var latest = store.lockLatest(line, env, signature);
        var a = latest == null ? null : journal.read(latest);
        var duplicate = store.lockEvent(source.key());
        if (duplicate != null) return journal.read(duplicate.stateJson());
        boolean restore = source.outcome() == FindingDecision.Outcome.RESOLVED;
        boolean stale = a != null && a.lastObservedAt != null && source.observedAt().isBefore(a.lastObservedAt);
        if (a != null && !a.active() && (restore || !source.observedAt().isAfter(
                a.closedAt == null ? a.updatedAt : a.closedAt))) stale = true;
        if (stale) return historyOnly(a, source, now, "更旧的观测只留历史");
        boolean paused = settings.mode() == PatrolGradingSettings.Mode.PAUSED;
        boolean newRound = a == null || !a.active();
        if (newRound) {
            a = create(line, env, signature, restricted ? digest(source.key()) : null,
                    source.title(), source.detectedAt(), now, a, source.incidentId() == null ? "REPORT" : "SIGNAL");
            a.ticketAllowed = source.ticket();
            a.alertAllowed = source.alert();
        }
        if (!newRound && a.ticketId != null && !source.ticket()) {
            return historyOnly(a, source, now, "来源无权改变当前整改，不覆盖已受理决定");
        }
        var grade = restore ? null : evaluation.grade(source.input(), now, standard);
        // 报告来源已核实不等于本次条款仍然有效。待核实项不能接管旧工单或恢复 P0 提醒。
        boolean confirmed = grade != null && ranked(grade.currentSeverity());
        if (!paused && confirmed && source.ticket() && !restricted
                && a.ticketId == null && a.currentSeverity == null && a.handlingStatus != RECURRENCE) {
            a.ticketAllowed = true;
            projection.adopt(a);
        }
        String before = a.version == 0 ? null : journal.snapshot(a);
        if (a.version > 0) PatrolDeadline.recordOverdue(a, now);
        if (!restore && a.lastAnomalyAt != null && source.observedAt().isBefore(a.lastAnomalyAt)) {
            return historyOnly(a, source, now, "观测早于最近异常，保持原决定");
        }
        if (source.detectedAt().isBefore(a.detectedAt)) {
            a.detectedAt = source.detectedAt();
            a.detectedSource = source.incidentId() == null ? "REPORT" : "SIGNAL";
        }
        if (paused && !newRound) {
            a.needsVerification = true;
            a.verifyDueAt = earlier(a.verifyDueAt, now.plusSeconds(1800));
            return historyOnly(a, source, now, "自动处置暂停，待人工核实");
        }
        a.updatedAt = now;
        a.runId = source.run().id();
        a.reportId = source.reportId();
        a.findingKey = source.findingKey();
        a.domain = source.domain();
        if (source.incidentId() != null) a.incidentId = source.incidentId();
        a.verificationCount++;
        a.lastObservedAt = source.observedAt();
        String notice;
        if (restore) {
            boolean covered = !restricted && source.input().verified() && a.handlingStatus != RECURRENCE
                    && (a.lastAnomalyAt == null || !source.observedAt().isBefore(a.lastAnomalyAt));
            if (!covered) return historyOnly(a, source, now, "恢复证据不覆盖当前问题");
            a.resolvedAt = source.observedAt();
            a.nextEvaluateAt = null;
            a.scheduledRisk = null;
            a.needsVerification = false;
            a.verificationStatus = "VERIFIED";
            a.verifyDueAt = null;
            a.evidenceRefs = source.input().evidenceRefs();
            a.alertSeverity = null;
            if (a.currentSeverity == null) finish(a, OBSERVED, now);
            notice = source.alert() ? "RECOVERY" : null;
        } else {
            if (confirmed && source.outcome() == FindingDecision.Outcome.OPEN) {
                if (a.handlingStatus == AWAITING_CONFIRMATION || a.handlingStatus == RECHECKING) {
                    invalidateReview(a);
                    a.handlingStatus = PROCESSING;
                    a.nextAction = "有新的异常证据，请重新核实修复结果";
                }
                a.lastAnomalyAt = source.observedAt();
                a.resolvedAt = null;
            }
            if (a.handlingStatus == RECURRENCE) {
                a.grade = grade;
                a.risk = source.input().risk();
                a.suggestedSeverity = grade.suggestedSeverity();
                a.evidenceRefs = grade.evidenceRefs();
                a.alertSeverity = highest(a.alertSeverity, highest(grade.currentSeverity(), grade.alertSeverity()));
                a.verifyDueAt = earlier(a.verifyDueAt, now.plusSeconds(urgent(a.alertSeverity) ? 300 : 1800));
                notice = urgent(a.alertSeverity) ? "WARNING" : null;
            } else {
                var previousFacts = a.trustedFacts;
                notice = apply(a, source.input(), grade, now);
                // 自动来源不能撤销人工核实过的强制事实。
                if (!previousFacts.isEmpty()) a.trustedFacts = previousFacts;
            }
        }
        if (!source.input().verified() && "INFERRED".equals(source.verificationStatus())) a.verificationStatus = "INFERRED";
        if (restricted) notice = "SCOPE_REVIEW";
        else if (!restore || a.route == null) evaluation.refresh(a);
        if (!restore && source.input().verified() && !restricted) {
            a.alertAllowed = source.alert();
            a.ticketAllowed = source.ticket();
        }
        boolean canProject = !paused && !restricted && source.ticket() && confirmed && a.active();
        if (canProject) {
            projection.write(a, "system", "REPORT", source.run(), !"P3".equals(a.currentSeverity),
                    source.incidentId() == null);
            if (source.incidentId() != null && a.ticketId != null) incidents.updateTicket(source.incidentId(), a.ticketId, utc(now));
        }
        var entry = new Entry(source.key(), restore ? "RESTORE_SIGNAL" : "REPORT", "agent-runtime", null, null,
                restore ? "同范围、签名及时间的恢复证据，整改仍需独立验收" : a.grade.reason(),
                a.runId, a.findingKey, source.incidentId());
        journal.save(a, before, entry, !paused && source.alert() ? notice : null);
        return a;
    }

    private PatrolAssessment historyOnly(PatrolAssessment a, Finding s, Instant now, String reason) {
        String before = journal.snapshot(a);
        a.updatedAt = now;
        journal.save(a, before, new Entry(s.key(), "HISTORICAL", "agent-runtime", null, null, reason,
                s.run().id(), s.findingKey(), s.incidentId()), null);
        return a;
    }

    private PatrolAssessment create(String line, String env, String signature, String restrictedKey, String title,
                                    Instant detected, Instant now, PatrolAssessment old, String source) {
        var a = new PatrolAssessment();
        a.businessLineCode = line;
        a.environmentCode = env;
        a.signature = signature;
        a.restrictedKey = restrictedKey;
        a.title = limit(title, 255);
        a.detectedSource = source;
        a.detectedAt = detected;
        a.createdAt = now;
        a.updatedAt = now;
        if (old != null) {
            a.previousId = old.id;
            a.previousTicketId = old.ticketId;
            a.roundNo = old.roundNo + 1;
            a.recurrenceCount = old.recurrenceCount + 1;
            if (old.handlingStatus != OBSERVED) a.handlingStatus = RECURRENCE;
        }
        try {
            store.insert(a, new PatrolAssessmentMapper.Times(a));
        } catch (DuplicateKeyException race) {
            return journal.read(store.lockLatest(line, env, signature));
        }
        return a;
    }

    /** 补证提交和只读试算共用。只变更入参快照，保留原责任人、已有时限和历史最高级别。 */
    String applyVerified(PatrolAssessment a, PatrolGradingService.Input input, PatrolGrade grade, Instant now) {
        if (a.handlingStatus == RECURRENCE) {
            a.grade = grade;
            a.alertSeverity = highest(grade.currentSeverity(), grade.alertSeverity());
            a.verifyDueAt = earlier(a.verifyDueAt, now.plusSeconds(urgent(a.priority()) ? 300 : 1800));
            evaluation.refresh(a);
            return urgent(a.priority()) ? "WARNING" : null;
        }
        a.verificationCount++;
        var notice = apply(a, input, grade, now);
        if (grade.currentSeverity() == null && !grade.observation()) evaluation.refresh(a);
        return notice;
    }

    /** 已有确认结果只自动升档。更新后由调用方刷新策略、时限与投影。 */
    public String apply(PatrolAssessment a, PatrolGradingService.Input input, PatrolGrade grade, Instant now) {
        String prior = a.currentSeverity;
        a.suggestedSeverity = grade.suggestedSeverity();
        a.grade = grade;
        a.evidenceRefs = grade.evidenceRefs();
        a.verificationStatus = input.verified() && (ranked(grade.currentSeverity()) || grade.observation())
                ? "VERIFIED" : "UNVERIFIED";
        if (grade.observation()) {
            if (prior == null) {
                a.needsVerification = false;
                a.alertSeverity = null;
                finish(a, OBSERVED, now);
            } else a.needsVerification = true;
            return null;
        }
        if (grade.currentSeverity() == null) {
            a.needsVerification = true;
            a.alertSeverity = highest(grade.alertSeverity(), a.alertSeverity);
            a.verifyDueAt = earlier(a.verifyDueAt, now.plusSeconds(urgent(a.alertSeverity) ? 300 : 1800));
            return urgent(a.alertSeverity) ? "WARNING" : null;
        }
        a.risk = input.risk();
        a.schemaVersion = input.schemaVersion();
        a.trustedFacts = input.trustedFacts();
        a.nature = grade.nature() == null ? a.nature : grade.nature();
        // 后来的低等级建议或待核实样本不能抹去更早到时的时间窗，保留独立可重算的证据。
        if (grade.nextEvaluateAt() != null && (a.nextEvaluateAt == null || !grade.nextEvaluateAt().isAfter(a.nextEvaluateAt))) {
            a.scheduledRisk = input.risk();
            a.nextEvaluateAt = grade.nextEvaluateAt();
        }
        a.firstImpactAt = earlier(a.firstImpactAt, a.risk == null ? null : a.risk.firstImpactAt());
        a.currentSeverity = highest(prior, grade.currentSeverity());
        a.peakSeverity = highest(a.currentSeverity, a.peakSeverity);
        if (a.initialSeverity == null) a.initialSeverity = a.currentSeverity;
        a.alertSeverity = higher(grade.alertSeverity(), a.currentSeverity) ? grade.alertSeverity() : null;
        a.needsVerification = !grade.missingFacts().isEmpty();
        a.verifyDueAt = a.needsVerification ? earlier(a.verifyDueAt, now.plusSeconds(1800)) : null;
        boolean upgrade = prior != null && higher(a.currentSeverity, prior);
        if (upgrade) {
            a.pendingChange = null;
            a.extendedUntil = null;
            a.reminderAt = null;
            a.control = null;
            a.controlledAt = null;
            invalidateReview(a);
        }
        if (prior == null || upgrade || a.handlingStatus == UNVERIFIED) {
            a.handlingStatus = "P3".equals(a.currentSeverity) ? IMPROVEMENT : a.acknowledgedAt == null ? AWAITING_ACK : PROCESSING;
        }
        evaluation.refresh(a);
        if (upgrade) a.overdueOnUpgrade |= !PatrolDeadline.elapsed(a, now).isEmpty();
        return upgrade ? "UPGRADE" : a.alertSeverity == null ? "ALERT" : "WARNING";
    }

    static void invalidateReview(PatrolAssessment a) {
        a.attemptId = null;
        a.retryable = false;
        a.reviewer = null;
        a.reviewerEvidence = null;
        a.confirmer = null;
        a.submittedAt = null;
    }

    public static void finish(PatrolAssessment a, PatrolAssessment.Status status, Instant now) {
        a.handlingStatus = status;
        a.activeKey = a.id;
        a.closedAt = now;
        a.nextDueAt = null;
        a.nextEvaluateAt = null;
    }

    /** 直通失败与重派耗尽可能同时到达，同批同事件只生成一次人工核实任务。 */
    @Transactional
    public void requestVerification(SignalIncidentEntity incident, long batchId, Instant now) {
        if (!settings.managed(incident.getBusinessLineCode(), incident.getEnvironmentCode())) return;
        String key = "batch:" + batchId + ":" + incident.getId();
        if (store.event(key) != null) return;
        var found = store.lockLatest(incident.getBusinessLineCode(), incident.getEnvironmentCode(), incident.getFingerprint());
        if (found == null || store.lockEvent(key) != null) return;
        var a = journal.read(found);
        if (!a.active() || !Objects.equals(a.incidentId, incident.getId())) return;
        a.updatedAt = now;
        a.needsVerification = true;
        a.verifyDueAt = earlier(a.verifyDueAt, now.plusSeconds(300));
        a.nextAction = "批次核实未完成，请值班人员接手";
        evaluation.refresh(a);
        journal.save(a, found.stateJson(), new Entry(key, "HANDOVER", "system", null, null, a.nextAction,
                null, null, incident.getId()), settings.live(a.businessLineCode, a.environmentCode) ? "BACKUP" : null);
    }

    /** 恢复只结束同一轮未分级的核实。已确认整改的独立验收仍由处置流程完成。 */
    @Transactional
    public void recover(SignalIncidentEntity incident, String reason, Instant now) {
        String line = incident.getBusinessLineCode();
        String env = incident.getEnvironmentCode();
        if (!settings.managed(line, env)) return;
        String key = "recovery:" + incident.getId();
        var row = store.lockLatest(line, env, incident.getFingerprint());
        if (row == null || store.lockEvent(key) != null) return;
        var a = journal.read(row);
        if (!a.active() || !Objects.equals(a.incidentId, incident.getId()) || a.restricted()) return;
        a.resolvedAt = now;
        a.updatedAt = now;
        a.needsVerification = false;
        a.verifyDueAt = null;
        a.alertSeverity = null;
        a.nextEvaluateAt = null;
        a.scheduledRisk = null;
        a.nextAction = "监测已恢复，整改仍需独立复核";
        if (a.currentSeverity == null && a.ticketId == null) {
            finish(a, OBSERVED, now);
            a.nextAction = "信号已停止";
        }
        journal.save(a, row.stateJson(), new Entry(key, "RESTORE_SIGNAL", "system", null, null, reason,
                null, null, incident.getId()), settings.live(line, env) && a.alertAllowed ? "RECOVERY" : null);
    }

    /** 人工核实前仅保留信号事实。 */
    @Transactional
    public void signal(SignalIncidentEntity incident, String sourceKey, boolean direct, Instant now) {
        String line = incident.getBusinessLineCode();
        String env = incident.getEnvironmentCode();
        if (!settings.managed(line, env) || store.event(sourceKey) != null) return;
        boolean live = settings.live(line, env);
        String signature = incident.getFingerprint();
        lines.lockIdByCode(line);
        var row = store.lockLatest(line, env, signature);
        if (store.lockEvent(sourceKey) != null) return;
        var a = row == null ? null : journal.read(row);
        Instant detected = incident.getFirstSeenAt().toInstant(ZoneOffset.UTC);
        Instant observed = incident.getLastSeenAt() == null ? now : incident.getLastSeenAt().toInstant(ZoneOffset.UTC);
        if (a != null && (a.lastObservedAt != null && observed.isBefore(a.lastObservedAt)
                || !a.active() && !observed.isAfter(a.closedAt == null ? a.updatedAt : a.closedAt))) {
            String before = journal.snapshot(a);
            a.updatedAt = now;
            journal.save(a, before, Entry.system(sourceKey, "HISTORICAL", "更旧信号只记历史，不覆盖当前事件或触发复发"), null);
            return;
        }
        if (a == null || !a.active()) {
            a = create(line, env, signature, null, "监测信号 " + Objects.toString(incident.getMonitorType(),
                    Objects.toString(incident.getServiceName(), "待核实")), detected, now, a, "SIGNAL");
            a.ticketAllowed = true;
            a.alertAllowed = true;
        }
        String before = a.version == 0 ? null : journal.snapshot(a);
        // 同一事件可先走普通核实，再满足硬信号直通条件。第一次进入紧急预警时也要建立投递意图。
        boolean warn = direct && (!Objects.equals(a.incidentId, incident.getId()) || !urgent(a.alertSeverity));
        if (detected.isBefore(a.detectedAt)) {
            a.detectedAt = detected;
            a.detectedSource = "SIGNAL";
        }
        a.incidentId = incident.getId();
        a.domain = "SYSTEM_ALERT";
        a.updatedAt = now;
        a.signalCount = Math.toIntExact(Math.min(Integer.MAX_VALUE, Math.max(a.signalCount + 1L,
                Objects.requireNonNullElse(incident.getSignalCount(), 1L))));
        a.lastAnomalyAt = observed;
        a.lastObservedAt = observed;
        a.resolvedAt = null;
        if (a.handlingStatus == AWAITING_CONFIRMATION || a.handlingStatus == RECHECKING) {
            invalidateReview(a);
            a.handlingStatus = PROCESSING;
            a.needsVerification = true;
            a.verifyDueAt = now;
        }
        if (a.currentSeverity == null || direct) {
            a.needsVerification = true;
            a.verifyDueAt = earlier(a.verifyDueAt, now.plusSeconds(direct ? 300 : 1800));
            if (a.evidenceRefs.isEmpty()) a.evidenceRefs = List.of("incident-" + incident.getId());
        }
        if (direct) a.alertSeverity = highest(a.alertSeverity, "P1");
        evaluation.refresh(a);
        if (live && a.ticketId != null) projection.write(a, "system", "SIGNAL", null, false, true);
        journal.save(a, before, new Entry(sourceKey, "SIGNAL", "system", null, null, "监测信号待核实",
                null, null, incident.getId()), live && warn ? "WARNING" : null);
    }
}
