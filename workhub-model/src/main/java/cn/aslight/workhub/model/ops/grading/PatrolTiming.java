package cn.aslight.workhub.model.ops.grading;

import java.time.Instant;

import static cn.aslight.workhub.model.ops.grading.PatrolGrade.earlier;

/** 受控、修复、提审和排期互不代替。应答时限可能因日历未确认而仅用于提醒。 */
public record PatrolTiming(Instant respondDueAt, Instant startDueAt, Instant progressDueAt, Instant controlDueAt,
                           Instant fixDueAt, Instant submitDueAt, Instant planDueAt, boolean calendarMissing,
                           String calendarVersion, Integer progressMinutes) {
    public static final PatrolTiming NONE = new PatrolTiming(null, null, null, null, null, null, null, false, null, null);

    public PatrolTiming tighten(PatrolTiming previous) {
        if (previous == null || previous.respondDueAt == null && previous.fixDueAt == null) return this;
        Instant response = earlier(respondDueAt, previous.respondDueAt);
        boolean keepCalendar = response != null && response.equals(previous.respondDueAt)
                && (!response.equals(respondDueAt) || previous.calendarMissing);
        return new PatrolTiming(response, earlier(startDueAt, previous.startDueAt),
                earlier(progressDueAt, previous.progressDueAt), earlier(controlDueAt, previous.controlDueAt),
                earlier(fixDueAt, previous.fixDueAt), earlier(submitDueAt, previous.submitDueAt),
                earlier(planDueAt, previous.planDueAt), keepCalendar ? previous.calendarMissing : calendarMissing,
                keepCalendar ? previous.calendarVersion : calendarVersion, progressMinutes);
    }

    public PatrolTiming progress(Instant now, Instant promised) {
        Instant due = progressMinutes == null ? null : now.plusSeconds(60L * progressMinutes);
        return new PatrolTiming(respondDueAt, startDueAt, earlier(due, promised), controlDueAt, fixDueAt, submitDueAt,
                planDueAt, calendarMissing, calendarVersion, progressMinutes);
    }

    public PatrolTiming withRemediation(Instant target, boolean submit) {
        return new PatrolTiming(respondDueAt, startDueAt, progressDueAt, controlDueAt, submit ? fixDueAt : target,
                submit ? target : submitDueAt, planDueAt, calendarMissing, calendarVersion, progressMinutes);
    }
}
