package cn.aslight.workhub.model.ops;

import java.time.LocalDateTime;
import java.util.List;

/** 通报策略视图（REQ-8537152e）。 */
public record NotifyPolicyResponse(
        Long id,
        String businessLineCode,
        String businessLineName,
        String environmentCode,
        String severity,
        List<String> channels,
        Integer respondMinutes,
        Integer resolveMinutes,
        Integer suppressHours,
        String createdBy,
        LocalDateTime createdAt,
        LocalDateTime updatedAt,
        String targetType, Integer progressMinutes, String calendarVersion, Long policyVersion,
        Integer overdueReminderMinutes) {
}
