package cn.aslight.workhub.model.im;

import java.time.LocalDateTime;

/**
 * 每一笔 IM 任务（REQ-f28567e3）。imTaskId 唯一，一个任务只处理一次。
 * 状态流转：RECEIVED 收到；REJECTED 发起人没对应上或没权限（已向 IM 报失败）；ACCEPTED 已接单；QUEUED 已发起轮次；
 * COMPLETED、FAILED、EXPIRED 轮次已结束（EXPIRED 是过了平台给的时限）；REPORTED 已交回；REPORT_FAILED 交回失败待重试；
 * REPORT_ABANDONED 交回失败超过 24 小时、已放弃；DUPLICATE 别的实例已处理。
 * imAcceptBefore、imDeadlineAt 是平台给的截止时间；triggerText 是群消息原文，不要写日志。
 */
public class AgentImTaskEntity {

    public static final String STATUS_RECEIVED = "RECEIVED";
    public static final String STATUS_REJECTED = "REJECTED";
    public static final String STATUS_ACCEPTED = "ACCEPTED";
    public static final String STATUS_QUEUED = "QUEUED";
    public static final String STATUS_COMPLETED = "COMPLETED";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_EXPIRED = "EXPIRED";
    public static final String STATUS_REPORTED = "REPORTED";
    public static final String STATUS_REPORT_FAILED = "REPORT_FAILED";
    /** 交回失败超过 24 小时，不再重试（T-09）。到此为止，对账不再碰它。 */
    public static final String STATUS_REPORT_ABANDONED = "REPORT_ABANDONED";
    public static final String STATUS_DUPLICATE = "DUPLICATE";

    private Long id;
    private Long bindingId;
    private String imTaskId;
    private String imGroupId;
    private String imGroupName;
    private String triggerMessageId;
    private Long triggerSeq;
    private String triggerText;
    private String senderType;
    private String senderId;
    private String senderDisplayName;
    private String senderEmail;
    private String requesterUsername;
    private String conversationId;
    private String runId;
    private String modelUsed;
    private String status;
    private LocalDateTime imAcceptBefore;
    private LocalDateTime imDeadlineAt;
    private LocalDateTime acceptedAt;
    private LocalDateTime completedAt;
    private String failureCode;
    private String failureMessage;
    private Integer reportAttempts;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getBindingId() {
        return bindingId;
    }

    public void setBindingId(Long bindingId) {
        this.bindingId = bindingId;
    }

    public String getImTaskId() {
        return imTaskId;
    }

    public void setImTaskId(String imTaskId) {
        this.imTaskId = imTaskId;
    }

    public String getImGroupId() {
        return imGroupId;
    }

    public void setImGroupId(String imGroupId) {
        this.imGroupId = imGroupId;
    }

    public String getImGroupName() {
        return imGroupName;
    }

    public void setImGroupName(String imGroupName) {
        this.imGroupName = imGroupName;
    }

    public String getTriggerMessageId() {
        return triggerMessageId;
    }

    public void setTriggerMessageId(String triggerMessageId) {
        this.triggerMessageId = triggerMessageId;
    }

    public Long getTriggerSeq() {
        return triggerSeq;
    }

    public void setTriggerSeq(Long triggerSeq) {
        this.triggerSeq = triggerSeq;
    }

    public String getTriggerText() {
        return triggerText;
    }

    public void setTriggerText(String triggerText) {
        this.triggerText = triggerText;
    }

    public String getSenderType() {
        return senderType;
    }

    public void setSenderType(String senderType) {
        this.senderType = senderType;
    }

    public String getSenderId() {
        return senderId;
    }

    public void setSenderId(String senderId) {
        this.senderId = senderId;
    }

    public String getSenderDisplayName() {
        return senderDisplayName;
    }

    public void setSenderDisplayName(String senderDisplayName) {
        this.senderDisplayName = senderDisplayName;
    }

    public String getSenderEmail() {
        return senderEmail;
    }

    public void setSenderEmail(String senderEmail) {
        this.senderEmail = senderEmail;
    }

    public String getRequesterUsername() {
        return requesterUsername;
    }

    public void setRequesterUsername(String requesterUsername) {
        this.requesterUsername = requesterUsername;
    }

    public String getConversationId() {
        return conversationId;
    }

    public void setConversationId(String conversationId) {
        this.conversationId = conversationId;
    }

    public String getRunId() {
        return runId;
    }

    public void setRunId(String runId) {
        this.runId = runId;
    }

    public String getModelUsed() {
        return modelUsed;
    }

    public void setModelUsed(String modelUsed) {
        this.modelUsed = modelUsed;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public LocalDateTime getImAcceptBefore() {
        return imAcceptBefore;
    }

    public void setImAcceptBefore(LocalDateTime imAcceptBefore) {
        this.imAcceptBefore = imAcceptBefore;
    }

    public LocalDateTime getImDeadlineAt() {
        return imDeadlineAt;
    }

    public void setImDeadlineAt(LocalDateTime imDeadlineAt) {
        this.imDeadlineAt = imDeadlineAt;
    }

    public LocalDateTime getAcceptedAt() {
        return acceptedAt;
    }

    public void setAcceptedAt(LocalDateTime acceptedAt) {
        this.acceptedAt = acceptedAt;
    }

    public LocalDateTime getCompletedAt() {
        return completedAt;
    }

    public void setCompletedAt(LocalDateTime completedAt) {
        this.completedAt = completedAt;
    }

    public String getFailureCode() {
        return failureCode;
    }

    public void setFailureCode(String failureCode) {
        this.failureCode = failureCode;
    }

    public String getFailureMessage() {
        return failureMessage;
    }

    public void setFailureMessage(String failureMessage) {
        this.failureMessage = failureMessage;
    }

    public Integer getReportAttempts() {
        return reportAttempts;
    }

    public void setReportAttempts(Integer reportAttempts) {
        this.reportAttempts = reportAttempts;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}
