package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.model.ops.NotifyPolicyEntity;

import java.time.Duration;
import java.time.Instant;

/** 普通巡检与受管处置共用的通知规则。是否还有未完成的到期目标由各自的处置流程判断。 */
public final class PatrolNotifications {
    public static final int DEFAULT_MINUTES = 60;

    private PatrolNotifications() {}

    public static boolean confirmedP0(String severity, String verification) {
        return "P0".equals(severity) && "VERIFIED".equals(verification);
    }

    public static int intervalMinutes(NotifyPolicyEntity policy) {
        Integer minutes = policy == null ? null : policy.getOverdueReminderMinutes();
        return minutes == null || minutes < 1 || minutes > 1440 ? DEFAULT_MINUTES : minutes;
    }

    public static Instant nextReminder(Instant previous, int minutes) {
        return previous.plus(Duration.ofMinutes(minutes));
    }
}
