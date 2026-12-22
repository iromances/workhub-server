package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.dao.ops.grading.PatrolAssessmentMapper;
import cn.aslight.workhub.model.ops.grading.PatrolAssessment;
import cn.aslight.workhub.service.ops.ClosedLoopSwitches;
import cn.aslight.workhub.service.ticket.IterationTicketService;
import cn.aslight.workhub.service.ticket.PatrolTicketProjection;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;

import static cn.aslight.workhub.model.ops.grading.PatrolAssessment.Status.*;
import static cn.aslight.workhub.model.ops.grading.PatrolGrade.*;
import static cn.aslight.workhub.service.ops.grading.PatrolJournal.utc;

/** 复用旧看门狗的调度。每条单独提交，按时间与 ID 游标向前扫，坏行不遮住后续待办。 */
@Service
public class PatrolWatchdog {
    private static final Logger log = LoggerFactory.getLogger(PatrolWatchdog.class);
    private final PatrolGradingSettings settings;
    private final ClosedLoopSwitches switches;
    private final PatrolAssessmentMapper store;
    private final PatrolJournal journal;
    private final PatrolEvaluation evaluation;
    private final PatrolDecisionService decisions;
    private final PatrolTicketProjection projection;
    private final PatrolDeliveryService delivery;
    private final PatrolRechecks rechecks;
    private final IterationTicketService tickets;
    private final TransactionTemplate tx;
    private Clock clock = Clock.systemUTC();

    public PatrolWatchdog(PatrolGradingSettings settings, ClosedLoopSwitches switches, PatrolAssessmentMapper store,
                          PatrolJournal journal, PatrolEvaluation evaluation, PatrolDecisionService decisions,
                          PatrolTicketProjection projection, PatrolDeliveryService delivery, PatrolRechecks rechecks,
                          IterationTicketService tickets, PlatformTransactionManager manager) {
        this.settings = settings;
        this.switches = switches;
        this.store = store;
        this.journal = journal;
        this.evaluation = evaluation;
        this.decisions = decisions;
        this.projection = projection;
        this.delivery = delivery;
        this.rechecks = rechecks;
        this.tickets = tickets;
        this.tx = new TransactionTemplate(manager);
    }

    public void scan() {
        if (settings.mode() != PatrolGradingSettings.Mode.LIVE) return;
        step("REPORT", this::compensate);
        if (switches.ticketSla()) step("CLOCK", this::clocks);
        step("RECHECK", rechecks::scan);
        step("DELIVERY", delivery::scan);
    }

    private void step(String stage, Runnable work) {
        try { work.run(); }
        catch (RuntimeException ex) {
            log.warn("Patrol watchdog failed. stage={}, type={}", stage, ex.getClass().getSimpleName());
        }
    }

    void compensate() {
        var now = LocalDateTime.now(clock);
        for (String run : store.pending(now, 100)) {
            try {
                tickets.ingestReport(run);
                // 已存在受理事件时，补偿仍需收口原登记。
                store.finish(run);
            } catch (RuntimeException ex) {
                store.postpone(run, now.plusMinutes(1));
                log.warn("Patrol report compensation failed. run={}, type={}", run, ex.getClass().getSimpleName());
            }
        }
    }

    void clocks() {
        Instant at = clock.instant();
        LocalDateTime cursor = LocalDateTime.of(1970, 1, 1, 0, 0);
        long id = 0;
        while (true) {
            var page = store.due(utc(at), cursor, id, 200);
            for (var row : page) {
                cursor = row.nextDueAt();
                id = row.id();
                step("CLOCK-" + id, () -> tx.executeWithoutResult(status -> tick(row.id(), at)));
            }
            if (page.size() < 200) return;
        }
    }

    private void tick(long id, Instant now) {
        var row = store.lock(id);
        var a = journal.read(row);
        if (!settings.live(a.businessLineCode, a.environmentCode) || a.nextDueAt == null || a.nextDueAt.isAfter(now)) return;
        if (!a.active()) {
            if (a.handlingStatus == PatrolAssessment.Status.CLOSED && a.reviewDueAt != null && a.postmortem == null) {
                a.updatedAt = now;
                a.reminderAt = now.plusSeconds(86400);
                journal.save(a, row.stateJson(), PatrolJournal.Entry.system("watch:" + id + ":" + a.version,
                        "POSTMORTEM_DUE", "处置已结案，请补充复盘记录"), "POSTMORTEM_DUE");
            }
            return;
        }
        String reason = "";
        String notice = null;
        String prior = a.currentSeverity;
        a.updatedAt = now;
        boolean expired = a.control != null && !a.control.until().isAfter(now);
        if (expired) {
            reason = "临时措施已经失效，重新处理。";
            a.handlingStatus = PROCESSING;
            a.control = null;
            a.controlledAt = null;
            PatrolDecisionService.invalidateReview(a);
            a.nextAction = "措施到期，重新核实保护及剩余风险";
            a.needsVerification = true;
            a.verifyDueAt = now;
            notice = "EXPIRED";
        } else if (a.control != null && !a.controlWarned && !a.control.until().minusSeconds(900).isAfter(now)) {
            a.controlWarned = true;
            reason = "临时措施将在 15 分钟内失效。";
            notice = "REMINDER";
        }
        if (expired || a.nextEvaluateAt != null && !a.nextEvaluateAt.isAfter(now)) {
            var risk = a.scheduledRisk == null ? a.risk : a.scheduledRisk;
            boolean pending = a.needsVerification;
            a.nextEvaluateAt = null;
            a.scheduledRisk = null;
            if (risk != null && !risk.evidenceKeys().isEmpty()) {
                var input = new PatrolGradingService.Input(3, a.suggestedSeverity, true, risk, risk.evidenceKeys(), a.trustedFacts, null);
                var grade = evaluation.grade(input, now);
                String outcome = decisions.apply(a, input, grade, now);
                reason += grade.reason();
                if ("UPGRADE".equals(outcome)) notice = "UPGRADE";
                if (pending || expired || risk.validUntil() != null && !risk.validUntil().isAfter(now)) {
                    a.needsVerification = true;
                    a.verifyDueAt = now;
                }
            } else {
                a.needsVerification = true;
                a.verifyDueAt = now;
                reason += "原证据不足，请重新采样";
            }
            if (notice == null) notice = "REMINDER";
        }
        evaluation.refresh(a);
        PatrolDeadline.recordOverdue(a, now);
        List<String> elapsed = PatrolDeadline.elapsed(a, now);
        if (!elapsed.isEmpty()) {
            if (notice == null) notice = "REMINDER";
            reason += "到期目标 " + String.join("、", elapsed)
                    + (a.timing.calendarMissing() ? "。工作日历未确定，响应仅提醒" : "");
            long interval = urgent(a.priority()) ? "P0".equals(a.priority()) ? 900 : 3600 : 86400;
            a.reminderAt = now.plusSeconds(interval);
        }
        if (higher(a.currentSeverity, prior)) projection.write(a, "system", "REASSESS", null, true, false);
        journal.save(a, row.stateJson(), PatrolJournal.Entry.system("watch:" + id + ":" + a.version,
                expired ? "CONTROL_EXPIRED" : "REASSESS", reason), notice);
    }
}
