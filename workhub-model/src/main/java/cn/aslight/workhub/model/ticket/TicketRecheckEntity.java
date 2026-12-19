package cn.aslight.workhub.model.ticket;

import java.time.LocalDateTime;

/**
 * 工单的一轮复查（REQ-8537152e）：巡检自动建的工单进入待上线、已上线时各自动起一轮，每个触发点至多一条。
 * status 为 QUEUED、RUNNING、RESOLVED（复查通过）、UNRESOLVED（未解决，已通知责任人）、FAILED。
 */
public class TicketRecheckEntity {
    private Long id;
    private Long ticketId;
    /** 触发点：工单当时进入的状态（PENDING_RELEASE、RELEASED）。 */
    private String triggerStatus;
    private String runId;
    private String agentId;
    private String conversationId;
    private String status;
    /** 复查结论：报告里那条发现的标题与分析。 */
    private String summary;
    private String failureReason;
    private LocalDateTime startedAt;
    private LocalDateTime finishedAt;
    private LocalDateTime notifiedAt;
    private LocalDateTime createdAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getTicketId() { return ticketId; }
    public void setTicketId(Long ticketId) { this.ticketId = ticketId; }
    public String getTriggerStatus() { return triggerStatus; }
    public void setTriggerStatus(String triggerStatus) { this.triggerStatus = triggerStatus; }
    public String getRunId() { return runId; }
    public void setRunId(String runId) { this.runId = runId; }
    public String getAgentId() { return agentId; }
    public void setAgentId(String agentId) { this.agentId = agentId; }
    public String getConversationId() { return conversationId; }
    public void setConversationId(String conversationId) { this.conversationId = conversationId; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getSummary() { return summary; }
    public void setSummary(String summary) { this.summary = summary; }
    public String getFailureReason() { return failureReason; }
    public void setFailureReason(String failureReason) { this.failureReason = failureReason; }
    public LocalDateTime getStartedAt() { return startedAt; }
    public void setStartedAt(LocalDateTime startedAt) { this.startedAt = startedAt; }
    public LocalDateTime getFinishedAt() { return finishedAt; }
    public void setFinishedAt(LocalDateTime finishedAt) { this.finishedAt = finishedAt; }
    public LocalDateTime getNotifiedAt() { return notifiedAt; }
    public void setNotifiedAt(LocalDateTime notifiedAt) { this.notifiedAt = notifiedAt; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
}
