package cn.aslight.workhub.model.ops.signal;

import java.time.LocalDateTime;

/** 信号事件行（REQ-8537152e）。signalType 取 LOG、STATE；status 取 ACTIVE、STOPPED；reason 取 NEW、SPIKE、RECURRENT、HARD_SIGNAL、KNOWN、STEADY、NONE。activeKey 为 0 时占住“同范围同指纹只有一个未结束事件”的位置。 */
public class SignalIncidentEntity {
    private String activity = "NORMAL";
    private Integer spikeCount = 0;
    private LocalDateTime spikedAt;
    private LocalDateTime belowSince;
    private LocalDateTime fellAt;
    private Integer recurrenceCount = 0;
    private LocalDateTime stoppedAt;
    private String disposition;
    private String stopReason;
    private String stoppedBy;
    private LocalDateTime lastObservedAt;
    private LocalDateTime recoveredThrough;
    private Integer normalCount = 0;
    private Long id;
    private String signalType;
    private String sourceCode;
    private String monitorType;
    private String objectKey;
    private String fingerprint;
    private String businessLineCode;
    private String environmentCode;
    private String serviceName;
    private String status;
    private String reason;
    private Long activeKey;
    private LocalDateTime firstSeenAt;
    private LocalDateTime lastSeenAt;
    private Long signalCount;
    private Integer peakPerMinute;
    private String windowCounts;
    private Long representativeSignalId;
    private String representativeMessage;
    private String exceptionClass;
    private String appFrame;
    private String loggerName;
    private String messageTemplate;
    private Long previousIncidentId;
    private Long relatedTicketId;
    private Long currentBatchId;
    private Long lastBatchId;
    private LocalDateTime lastDispatchedAt;
    private LocalDateTime nextDispatchAt;
    private Boolean pendingDispatch;
    private LocalDateTime pendingSince;
    private Integer dispatchCount;
    private LocalDateTime directNotifiedAt;
    private String verificationResult;
    private String verificationSummary;
    private LocalDateTime verifiedAt;
    private String dismissedBy;
    private LocalDateTime dismissedAt;
    private String dismissReason;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    /** 展示阶段与原有的派发原因、核实结论相互独立。 */
    public String getPhase() {
        if (!"ACTIVE".equals(status)) return status;
        if ("SPIKE".equals(activity) || "FALLING".equals(activity)) return activity;
        if (signalCount != null && signalCount > 1) return "ACTIVE";
        return recurrenceCount > 0 ? "RECURRENT" : "DISCOVERED";
    }

    public String getActivity() { return activity; }
    public void setActivity(String activity) { this.activity = activity; }
    public Integer getSpikeCount() { return spikeCount; }
    public void setSpikeCount(Integer spikeCount) { this.spikeCount = spikeCount; }
    public LocalDateTime getSpikedAt() { return spikedAt; }
    public void setSpikedAt(LocalDateTime spikedAt) { this.spikedAt = spikedAt; }
    public LocalDateTime getBelowSince() { return belowSince; }
    public void setBelowSince(LocalDateTime belowSince) { this.belowSince = belowSince; }
    public LocalDateTime getFellAt() { return fellAt; }
    public void setFellAt(LocalDateTime fellAt) { this.fellAt = fellAt; }
    public Integer getRecurrenceCount() { return recurrenceCount; }
    public void setRecurrenceCount(Integer recurrenceCount) { this.recurrenceCount = recurrenceCount; }
    public LocalDateTime getStoppedAt() { return stoppedAt; }
    public void setStoppedAt(LocalDateTime stoppedAt) { this.stoppedAt = stoppedAt; }
    public String getDisposition() { return disposition; }
    public void setDisposition(String disposition) { this.disposition = disposition; }
    public String getStopReason() { return stopReason; }
    public void setStopReason(String stopReason) { this.stopReason = stopReason; }
    public String getStoppedBy() { return stoppedBy; }
    public void setStoppedBy(String stoppedBy) { this.stoppedBy = stoppedBy; }
    public LocalDateTime getLastObservedAt() { return lastObservedAt; }
    public void setLastObservedAt(LocalDateTime lastObservedAt) { this.lastObservedAt = lastObservedAt; }
    public LocalDateTime getRecoveredThrough() { return recoveredThrough; }
    public void setRecoveredThrough(LocalDateTime recoveredThrough) { this.recoveredThrough = recoveredThrough; }
    public Integer getNormalCount() { return normalCount; }
    public void setNormalCount(Integer normalCount) { this.normalCount = normalCount; }
    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getSignalType() { return signalType; }
    public void setSignalType(String signalType) { this.signalType = signalType; }
    public String getSourceCode() { return sourceCode; }
    public void setSourceCode(String sourceCode) { this.sourceCode = sourceCode; }
    public String getMonitorType() { return monitorType; }
    public void setMonitorType(String monitorType) { this.monitorType = monitorType; }
    public String getObjectKey() { return objectKey; }
    public void setObjectKey(String objectKey) { this.objectKey = objectKey; }
    public String getFingerprint() { return fingerprint; }
    public void setFingerprint(String fingerprint) { this.fingerprint = fingerprint; }
    public String getBusinessLineCode() { return businessLineCode; }
    public void setBusinessLineCode(String businessLineCode) { this.businessLineCode = businessLineCode; }
    public String getEnvironmentCode() { return environmentCode; }
    public void setEnvironmentCode(String environmentCode) { this.environmentCode = environmentCode; }
    public String getServiceName() { return serviceName; }
    public void setServiceName(String serviceName) { this.serviceName = serviceName; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getReason() { return reason; }
    public void setReason(String reason) { this.reason = reason; }
    public Long getActiveKey() { return activeKey; }
    public void setActiveKey(Long activeKey) { this.activeKey = activeKey; }
    public LocalDateTime getFirstSeenAt() { return firstSeenAt; }
    public void setFirstSeenAt(LocalDateTime firstSeenAt) { this.firstSeenAt = firstSeenAt; }
    public LocalDateTime getLastSeenAt() { return lastSeenAt; }
    public void setLastSeenAt(LocalDateTime lastSeenAt) { this.lastSeenAt = lastSeenAt; }
    public Long getSignalCount() { return signalCount; }
    public void setSignalCount(Long signalCount) { this.signalCount = signalCount; }
    public Integer getPeakPerMinute() { return peakPerMinute; }
    public void setPeakPerMinute(Integer peakPerMinute) { this.peakPerMinute = peakPerMinute; }
    public String getWindowCounts() { return windowCounts; }
    public void setWindowCounts(String windowCounts) { this.windowCounts = windowCounts; }
    public Long getRepresentativeSignalId() { return representativeSignalId; }
    public void setRepresentativeSignalId(Long representativeSignalId) { this.representativeSignalId = representativeSignalId; }
    public String getRepresentativeMessage() { return representativeMessage; }
    public void setRepresentativeMessage(String representativeMessage) { this.representativeMessage = representativeMessage; }
    public String getExceptionClass() { return exceptionClass; }
    public void setExceptionClass(String exceptionClass) { this.exceptionClass = exceptionClass; }
    public String getAppFrame() { return appFrame; }
    public void setAppFrame(String appFrame) { this.appFrame = appFrame; }
    public String getLoggerName() { return loggerName; }
    public void setLoggerName(String loggerName) { this.loggerName = loggerName; }
    public String getMessageTemplate() { return messageTemplate; }
    public void setMessageTemplate(String messageTemplate) { this.messageTemplate = messageTemplate; }
    public Long getPreviousIncidentId() { return previousIncidentId; }
    public void setPreviousIncidentId(Long previousIncidentId) { this.previousIncidentId = previousIncidentId; }
    public Long getRelatedTicketId() { return relatedTicketId; }
    public void setRelatedTicketId(Long relatedTicketId) { this.relatedTicketId = relatedTicketId; }
    public Long getCurrentBatchId() { return currentBatchId; }
    public void setCurrentBatchId(Long currentBatchId) { this.currentBatchId = currentBatchId; }
    public Long getLastBatchId() { return lastBatchId; }
    public void setLastBatchId(Long lastBatchId) { this.lastBatchId = lastBatchId; }
    public LocalDateTime getLastDispatchedAt() { return lastDispatchedAt; }
    public void setLastDispatchedAt(LocalDateTime lastDispatchedAt) { this.lastDispatchedAt = lastDispatchedAt; }
    public LocalDateTime getNextDispatchAt() { return nextDispatchAt; }
    public void setNextDispatchAt(LocalDateTime nextDispatchAt) { this.nextDispatchAt = nextDispatchAt; }
    public Boolean getPendingDispatch() { return pendingDispatch; }
    public void setPendingDispatch(Boolean pendingDispatch) { this.pendingDispatch = pendingDispatch; }
    public LocalDateTime getPendingSince() { return pendingSince; }
    public void setPendingSince(LocalDateTime pendingSince) { this.pendingSince = pendingSince; }
    public Integer getDispatchCount() { return dispatchCount; }
    public void setDispatchCount(Integer dispatchCount) { this.dispatchCount = dispatchCount; }
    public LocalDateTime getDirectNotifiedAt() { return directNotifiedAt; }
    public void setDirectNotifiedAt(LocalDateTime directNotifiedAt) { this.directNotifiedAt = directNotifiedAt; }
    public String getVerificationResult() { return verificationResult; }
    public void setVerificationResult(String verificationResult) { this.verificationResult = verificationResult; }
    public String getVerificationSummary() { return verificationSummary; }
    public void setVerificationSummary(String verificationSummary) { this.verificationSummary = verificationSummary; }
    public LocalDateTime getVerifiedAt() { return verifiedAt; }
    public void setVerifiedAt(LocalDateTime verifiedAt) { this.verifiedAt = verifiedAt; }
    public String getDismissedBy() { return dismissedBy; }
    public void setDismissedBy(String dismissedBy) { this.dismissedBy = dismissedBy; }
    public LocalDateTime getDismissedAt() { return dismissedAt; }
    public void setDismissedAt(LocalDateTime dismissedAt) { this.dismissedAt = dismissedAt; }
    public String getDismissReason() { return dismissReason; }
    public void setDismissReason(String dismissReason) { this.dismissReason = dismissReason; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
