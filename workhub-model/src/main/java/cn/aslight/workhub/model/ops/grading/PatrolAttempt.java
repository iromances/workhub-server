package cn.aslight.workhub.model.ops.grading;

import java.time.LocalDateTime;

public record PatrolAttempt(Long id, Long assessmentId, Long ticketId, String triggerPoint, String fixVersion,
                            int attemptNo, String targetEnv, String runId, String requestedBy, String status,
                            String evidenceRefs, String resultSummary, LocalDateTime createdAt, LocalDateTime completedAt) {}
