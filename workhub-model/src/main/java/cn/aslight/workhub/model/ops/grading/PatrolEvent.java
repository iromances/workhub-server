package cn.aslight.workhub.model.ops.grading;

import java.time.LocalDateTime;

/** 事件来源唯一，历史重放使用原快照。 */
public record PatrolEvent(Long id, String sourceKey, Long assessmentId, long version, String action, String actor,
                          String requestId, String requestHash, String reason, String ruleVersion, String policyVersion,
                          String runId, String findingKey, Long incidentId, Long ticketId, String currentSeverity,
                          String handlingStatus, String beforeJson, String stateJson, LocalDateTime createdAt) {}
