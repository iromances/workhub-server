package cn.aslight.workhub.model.ops.signal;

import java.time.LocalDateTime;

/** 巡检任务行（REQ-8537152e）：triggerType 取 SCHEDULE、SIGNAL、MANUAL；status 取 QUEUED、RUNNING、REPORTED、MISSED、FAILED、CANCELLED。 */
public class PatrolTaskEntity {
    private Long id;
    private String taskNo;
    private String triggerType;
    private String businessLineCode;
    private String environmentCode;
    private String serviceName;
    private LocalDateTime windowStart;
    private LocalDateTime windowEnd;
    private String requiredChecksJson;
    private LocalDateTime dueAt;
    private String agentId;
    private Long batchId;
    private String status;
    private String missingJson;
    private String runId;
    private String reportId;
    private LocalDateTime createdAt;
    private LocalDateTime startedAt;
    private LocalDateTime endedAt;
    /** P0、轮次失败这类例外真的回报给巡检负责人的时间（即时回报或汇总回报）；每个任务只回报一次。 */
    private LocalDateTime exceptionReportedAt;
    /** 例外的检查做完了的时间：回报了、确认无需回报，或者没有可用的负责人、汇报到了上限而发不出。之后的对账轮次不再看这个任务。 */
    private LocalDateTime exceptionCheckedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getTaskNo() { return taskNo; }
    public void setTaskNo(String taskNo) { this.taskNo = taskNo; }
    public String getTriggerType() { return triggerType; }
    public void setTriggerType(String triggerType) { this.triggerType = triggerType; }
    public String getBusinessLineCode() { return businessLineCode; }
    public void setBusinessLineCode(String businessLineCode) { this.businessLineCode = businessLineCode; }
    public String getEnvironmentCode() { return environmentCode; }
    public void setEnvironmentCode(String environmentCode) { this.environmentCode = environmentCode; }
    public String getServiceName() { return serviceName; }
    public void setServiceName(String serviceName) { this.serviceName = serviceName; }
    public LocalDateTime getWindowStart() { return windowStart; }
    public void setWindowStart(LocalDateTime windowStart) { this.windowStart = windowStart; }
    public LocalDateTime getWindowEnd() { return windowEnd; }
    public void setWindowEnd(LocalDateTime windowEnd) { this.windowEnd = windowEnd; }
    public String getRequiredChecksJson() { return requiredChecksJson; }
    public void setRequiredChecksJson(String requiredChecksJson) { this.requiredChecksJson = requiredChecksJson; }
    public LocalDateTime getDueAt() { return dueAt; }
    public void setDueAt(LocalDateTime dueAt) { this.dueAt = dueAt; }
    public String getAgentId() { return agentId; }
    public void setAgentId(String agentId) { this.agentId = agentId; }
    public Long getBatchId() { return batchId; }
    public void setBatchId(Long batchId) { this.batchId = batchId; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getMissingJson() { return missingJson; }
    public void setMissingJson(String missingJson) { this.missingJson = missingJson; }
    public String getRunId() { return runId; }
    public void setRunId(String runId) { this.runId = runId; }
    public String getReportId() { return reportId; }
    public void setReportId(String reportId) { this.reportId = reportId; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getStartedAt() { return startedAt; }
    public void setStartedAt(LocalDateTime startedAt) { this.startedAt = startedAt; }
    public LocalDateTime getEndedAt() { return endedAt; }
    public void setEndedAt(LocalDateTime endedAt) { this.endedAt = endedAt; }
    public LocalDateTime getExceptionReportedAt() { return exceptionReportedAt; }
    public void setExceptionReportedAt(LocalDateTime exceptionReportedAt) { this.exceptionReportedAt = exceptionReportedAt; }
    public LocalDateTime getExceptionCheckedAt() { return exceptionCheckedAt; }
    public void setExceptionCheckedAt(LocalDateTime exceptionCheckedAt) { this.exceptionCheckedAt = exceptionCheckedAt; }
}
