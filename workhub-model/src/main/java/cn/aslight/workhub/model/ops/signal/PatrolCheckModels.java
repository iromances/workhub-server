package cn.aslight.workhub.model.ops.signal;

import java.time.LocalDateTime;
import java.util.List;

/** 应检清单与巡检对账的请求、响应（REQ-8537152e 阶段 3）。 */
public final class PatrolCheckModels {
    private PatrolCheckModels() {
    }

    /** 应检清单的写入内容。 */
    public record PatrolCheckRequest(String businessLineCode, String environmentCode, String checkCode, String category, String title,
                                     String params, String evidenceRequirement, String defaultSeverity, Boolean enabled, Integer sortOrder,
                                     String remark) {
    }

    /** 巡检任务：列表与对账共用，应检清单快照与缺项已解析成数组（空数组表示没有）。 */
    public record PatrolTaskResponse(Long id, String taskNo, String triggerType, String businessLineCode, String environmentCode,
                                     String serviceName, LocalDateTime windowStart, LocalDateTime windowEnd,
                                     List<RequiredCheck> requiredChecks, LocalDateTime dueAt, String agentId, String agentName,
                                     Long batchId, String status, List<MissingCheck> missing, String runId, String reportId,
                                     LocalDateTime createdAt, LocalDateTime startedAt, LocalDateTime endedAt,
                                     LocalDateTime exceptionReportedAt) {

        public static PatrolTaskResponse of(PatrolTaskEntity task, String agentName, List<RequiredCheck> requiredChecks,
                                            List<MissingCheck> missing) {
            return new PatrolTaskResponse(task.getId(), task.getTaskNo(), task.getTriggerType(), task.getBusinessLineCode(),
                    task.getEnvironmentCode(), task.getServiceName(), task.getWindowStart(), task.getWindowEnd(), requiredChecks,
                    task.getDueAt(), task.getAgentId(), agentName, task.getBatchId(), task.getStatus(), missing, task.getRunId(),
                    task.getReportId(), task.getCreatedAt(), task.getStartedAt(), task.getEndedAt(), task.getExceptionReportedAt());
        }
    }

    /** 有下属的数字员工，即巡检负责人；对账视图按它选择。 */
    public record SuperiorOption(String agentId, String agentName, boolean enabled, int subordinates) {
    }

    /** 对账里的一条业务线：应交、已交、缺项、失败与超时、未结束的事件与工单。 */
    public record LineReconcile(String businessLineCode, String environmentCode, String subordinateAgentId, String subordinateName,
                                List<RequiredCheck> requiredChecks, String schedule, int scheduledTasks, int reportedTasks,
                                List<TaskBrief> missing, List<TaskBrief> failedOrOverdue, long activeIncidents, long pendingIncidents,
                                int unfinishedBatches, long openTickets, boolean backlog) {
    }

    public record RequiredCheck(String code, String title, String severity) {
    }

    public record TaskBrief(Long id, String taskNo, String triggerType, String status, LocalDateTime dueAt, LocalDateTime endedAt,
                            List<MissingCheck> missing, LocalDateTime exceptionReportedAt) {
    }

    /** 缺项：检查项在报告里没有（MISSING）或结论为未验证（NOT_VERIFIED）。 */
    public record MissingCheck(String code, String title, String reason) {
    }

    public record PatrolReconcileView(String superiorAgentId, String superiorName, int windowHours, LocalDateTime since, LocalDateTime asOf,
                                      List<LineReconcile> lines) {
    }
}
