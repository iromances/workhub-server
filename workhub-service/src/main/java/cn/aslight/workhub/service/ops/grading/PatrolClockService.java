package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.model.ops.NotifyPolicyEntity;
import cn.aslight.workhub.model.ops.grading.PatrolTiming;
import cn.aslight.workhub.service.intake.ChinaWorkdayCalendar;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;

import static cn.aslight.workhub.model.ops.grading.PatrolGrade.*;

/** 连续时间使用 UTC，自然日、工作日均按业务时区同一时刻计算。 */
@Service
public final class PatrolClockService {
    public static final String CALENDAR = "CN-2026";
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private final ChinaWorkdayCalendar calendar;

    public PatrolClockService(ChinaWorkdayCalendar calendar) {
        this.calendar = calendar;
    }

    public PatrolTiming targets(String level, Instant detected, Instant latestStart, Instant lastProgress,
                                NotifyPolicyEntity policy, PatrolTiming previous) {
        if (!ranked(level)) return previous == null ? PatrolTiming.NONE : previous;
        int days = "P2".equals(level) ? 1 : "P3".equals(level) ? 3 : 0;
        String version = policy == null ? null : policy.getCalendarVersion();
        Instant response = days > 0 ? workday(detected, days, version)
                : detected.plusSeconds("P0".equals(level) ? 300 : 1800);
        boolean missing = response == null;
        if (missing) response = detected.plus(days, ChronoUnit.DAYS);
        response = earlier(response, latestStart);
        Integer cycle = urgent(level) ? Integer.valueOf("P0".equals(level) ? 15 : 60) : null;
        Instant control = "P1".equals(level) ? detected.plus(1, ChronoUnit.DAYS) : null;
        Instant fix = null;
        Instant submit = "P2".equals(level) ? natural(detected, 7) : null;
        Instant plan = "P3".equals(level) ? natural(detected, 30) : null;
        if (policy != null) {
            response = earlier(response, plus(detected, policy.getRespondMinutes()));
            if (cycle != null && policy.getProgressMinutes() != null) cycle = Math.min(cycle, policy.getProgressMinutes());
            Instant target = plus(detected, policy.getResolveMinutes());
            switch (policy.getTargetType() == null ? "FIX" : policy.getTargetType()) {
                case "CONTROL" -> control = earlier(control, target);
                case "SUBMIT" -> submit = earlier(submit, target);
                case "PLAN" -> plan = earlier(plan, target);
                default -> fix = target;
            }
        }
        Instant progress = plus(lastProgress == null ? detected : lastProgress, cycle);
        return new PatrolTiming(response, latestStart, progress, control, fix, submit, plan, missing, version, cycle)
                .tighten(previous);
    }

    public Instant workday(Instant start, int days, String version) {
        if (!CALENDAR.equals(version)) return null;
        var cursor = start.atZone(ZONE);
        while (days > 0) {
            cursor = cursor.plusDays(1);
            if (cursor.getYear() != 2026) return null;
            if (calendar.isWorkday(cursor.toLocalDate())) days--;
        }
        return cursor.toInstant();
    }

    private static Instant natural(Instant start, int days) {
        return start.atZone(ZONE).plusDays(days).toInstant();
    }
    private static Instant plus(Instant start, Integer minutes) {
        return minutes == null ? null : start.plusSeconds(60L * minutes);
    }
}
