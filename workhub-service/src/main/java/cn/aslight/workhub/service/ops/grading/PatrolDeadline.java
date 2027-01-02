package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.model.ops.grading.PatrolAssessment;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import static cn.aslight.workhub.model.ops.grading.PatrolAssessment.Status.*;
import static cn.aslight.workhub.model.ops.grading.PatrolGrade.earlier;

/** 计算待扫时刻。已逾期的事实只能累积，提醒节流不影响到点重评、措施到期和其他尚未到期的目标。 */
final class PatrolDeadline {
    private PatrolDeadline() {}

    record Target(String label, Instant at) {}

    static List<Target> targets(PatrolAssessment a) {
        var targets = new ArrayList<Target>();
        if (!a.active()) return targets;
        var t = a.timing;
        if (a.acknowledgedAt == null) targets.add(new Target("响应", t.respondDueAt()));
        if (a.startedAt == null) targets.add(new Target("启动", t.startDueAt()));
        if (!a.controlled()) {
            targets.add(new Target("进度", t.progressDueAt()));
            targets.add(new Target("受控", t.controlDueAt()));
        }
        targets.add(new Target("承诺更新", a.nextUpdateAt));
        if (a.submittedAt == null) {
            targets.add(new Target("提交复查", t.submitDueAt()));
            targets.add(new Target("永久整改", t.fixDueAt()));
            if (a.control != null) targets.add(new Target("永久措施", a.control.permanentDueAt()));
            if (a.plan != null) targets.add(new Target("排期验收", a.plan.acceptanceAt()));
            else targets.add(new Target("排期", t.planDueAt()));
        }
        if (a.handlingStatus == UNVERIFIED || a.handlingStatus == RECURRENCE || a.needsVerification) {
            targets.add(new Target("核实", a.verifyDueAt));
        }
        if (a.reviewDueAt != null) targets.add(new Target("复盘", a.reviewDueAt));
        return targets;
    }

    static List<String> elapsed(PatrolAssessment a, Instant now) {
        List<String> elapsed = new ArrayList<>();
        for (var target : targets(a)) {
            if (target.at() != null && !target.at().isAfter(now)) elapsed.add(target.label());
        }
        return elapsed;
    }

    /** 核实和复盘有各自的留痕，不能单独触发处置超时通知。 */
    static boolean overdueForNotice(PatrolAssessment a, Instant now) {
        return elapsed(a, now).stream().anyMatch(label -> !"核实".equals(label) && !"复盘".equals(label));
    }

    static void recordOverdue(PatrolAssessment a, Instant now) {
        for (var target : targets(a)) {
            if (target.at() == null || target.at().isAfter(now)) continue;
            switch (target.label()) {
                case "响应" -> a.responseOverdue |= !a.timing.calendarMissing();
                case "启动" -> a.actionOverdue = true;
                case "永久整改", "永久措施", "提交复查", "排期", "排期验收" -> a.remediationOverdue = true;
            }
        }
    }

    static void schedule(PatrolAssessment a, Instant now) {
        if (!a.active()) {
            // 复盘独立于处置结案，保留到期记录，其他时限停止。
            a.nextDueAt = a.handlingStatus == CLOSED && a.postmortem == null ? a.reviewDueAt : null;
            if (a.nextDueAt != null && !a.nextDueAt.isAfter(now) && a.reminderAt != null && a.reminderAt.isAfter(now)) {
                a.nextDueAt = a.reminderAt;
            }
            a.nextEvaluateAt = null;
            return;
        }
        Instant due = a.nextEvaluateAt;
        if (a.control != null) {
            Instant expiry = a.control.until();
            due = earlier(due, a.controlWarned ? expiry : expiry.minusSeconds(900));
        }
        for (var target : targets(a)) {
            var at = target.at();
            if (at == null) continue;
            if (!at.isAfter(now) && a.reminderAt != null && a.reminderAt.isAfter(now)) at = a.reminderAt;
            due = earlier(due, at);
        }
        a.nextDueAt = due;
    }
}
