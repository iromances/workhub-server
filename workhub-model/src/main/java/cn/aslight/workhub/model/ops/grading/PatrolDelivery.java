package cn.aslight.workhub.model.ops.grading;

import java.time.LocalDateTime;

public record PatrolDelivery(Long id, Long eventId, Long assessmentId, String channel, String target, String kind,
                             String severity, String status, int attemptCount, LocalDateTime nextAttemptAt,
                             String leaseToken, LocalDateTime leaseUntil, String receipt, LocalDateTime sentAt,
                             LocalDateTime createdAt, LocalDateTime updatedAt) {}
