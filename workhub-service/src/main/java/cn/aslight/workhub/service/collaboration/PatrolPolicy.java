package cn.aslight.workhub.service.collaboration;

import java.time.Instant;
import java.util.*;

/** 纯规则，所有时间、身份和核验事实由调用方从平台取得。 */
public final class PatrolPolicy {
    private PatrolPolicy() {}

    public static List<String> gaps(List<String> required, Set<String> completed, Instant from,
                                    Instant to, Instant actualFrom, Instant actualTo) {
        var result = new ArrayList<String>();
        for (String key : required) if (!completed.contains(key)) result.add(key);
        if (!from.equals(actualFrom) || !to.equals(actualTo)) result.add("WINDOW");
        return List.copyOf(result);
    }

    public static String decide(String decision, int returns, boolean complete, boolean self) {
        if (self) throw new SecurityException("不可自审");
        return switch (decision) {
            case "ACCEPT" -> {
                if (!complete) throw new IllegalArgumentException("证据不足");
                yield "ACCEPTED";
            }
            case "RETURN" -> returns >= 2 ? "ESCALATED" : "RETURNED";
            case "ESCALATE" -> "ESCALATED";
            default -> throw new IllegalArgumentException("决定无效");
        };
    }

    public static Set<String> effects(boolean verified, boolean open, boolean monitor, boolean signed,
                                      boolean manuallyClosed, int severity, int threshold) {
        if (!verified || !open || manuallyClosed || severity < 0 || severity > 2) return Set.of();
        var actions = new LinkedHashSet<String>();
        if (severity <= threshold) actions.add("ALERT");
        if (monitor && signed) actions.add("TICKET");
        return Set.copyOf(actions);
    }

    public record Due(String id, Instant deadline, Instant delivery, Instant accepted, Instant canceled) {}
    public record Summary(int due, int delivered, int accepted, int late, List<String> missing) {}
    public static Summary summarize(List<Due> items, Instant cutoff) {
        int total = 0, delivered = 0, accepted = 0, late = 0;
        var missing = new ArrayList<String>();
        for (var row : items) {
            if (row.deadline.isAfter(cutoff) || row.canceled != null && row.canceled.isBefore(row.deadline)) continue;
            total++;
            if (row.delivery == null || row.delivery.isAfter(cutoff)) {
                missing.add(row.id);
                continue;
            }
            delivered++;
            if (row.delivery.isAfter(row.deadline)) late++;
            if (row.accepted != null && !row.accepted.isAfter(cutoff)) accepted++;
        }
        return new Summary(total, delivered, accepted, late, List.copyOf(missing));
    }
}
