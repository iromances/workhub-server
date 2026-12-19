package cn.aslight.workhub.model.ops.signal;

import java.time.LocalDateTime;

/** 指纹字典行（REQ-8537152e）：业务线、环境、服务、指纹联合唯一；category 取 UNKNOWN、NOISE、KNOWN_ISSUE；recentDayCounts 是最近几天的每日次数 JSON。 */
public class SignalFingerprintEntity {
    private Long id;
    private String businessLineCode;
    private String environmentCode;
    private String serviceName;
    private String fingerprint;
    private String signalType;
    private String category;
    private String handlingNote;
    private Long relatedTicketId;
    private Boolean degraded;
    private String exceptionClass;
    private String appFrame;
    private String loggerName;
    private String messageTemplate;
    private String representativeMessage;
    private LocalDateTime firstSeenAt;
    private LocalDateTime lastSeenAt;
    private Long totalCount;
    private Integer seenDays;
    private String recentDayCounts;
    private Long lastIncidentId;
    private Integer verifiedCount;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getBusinessLineCode() { return businessLineCode; }
    public void setBusinessLineCode(String businessLineCode) { this.businessLineCode = businessLineCode; }
    public String getEnvironmentCode() { return environmentCode; }
    public void setEnvironmentCode(String environmentCode) { this.environmentCode = environmentCode; }
    public String getServiceName() { return serviceName; }
    public void setServiceName(String serviceName) { this.serviceName = serviceName; }
    public String getFingerprint() { return fingerprint; }
    public void setFingerprint(String fingerprint) { this.fingerprint = fingerprint; }
    public String getSignalType() { return signalType; }
    public void setSignalType(String signalType) { this.signalType = signalType; }
    public String getCategory() { return category; }
    public void setCategory(String category) { this.category = category; }
    public String getHandlingNote() { return handlingNote; }
    public void setHandlingNote(String handlingNote) { this.handlingNote = handlingNote; }
    public Long getRelatedTicketId() { return relatedTicketId; }
    public void setRelatedTicketId(Long relatedTicketId) { this.relatedTicketId = relatedTicketId; }
    public Boolean getDegraded() { return degraded; }
    public void setDegraded(Boolean degraded) { this.degraded = degraded; }
    public String getExceptionClass() { return exceptionClass; }
    public void setExceptionClass(String exceptionClass) { this.exceptionClass = exceptionClass; }
    public String getAppFrame() { return appFrame; }
    public void setAppFrame(String appFrame) { this.appFrame = appFrame; }
    public String getLoggerName() { return loggerName; }
    public void setLoggerName(String loggerName) { this.loggerName = loggerName; }
    public String getMessageTemplate() { return messageTemplate; }
    public void setMessageTemplate(String messageTemplate) { this.messageTemplate = messageTemplate; }
    public String getRepresentativeMessage() { return representativeMessage; }
    public void setRepresentativeMessage(String representativeMessage) { this.representativeMessage = representativeMessage; }
    public LocalDateTime getFirstSeenAt() { return firstSeenAt; }
    public void setFirstSeenAt(LocalDateTime firstSeenAt) { this.firstSeenAt = firstSeenAt; }
    public LocalDateTime getLastSeenAt() { return lastSeenAt; }
    public void setLastSeenAt(LocalDateTime lastSeenAt) { this.lastSeenAt = lastSeenAt; }
    public Long getTotalCount() { return totalCount; }
    public void setTotalCount(Long totalCount) { this.totalCount = totalCount; }
    public Integer getSeenDays() { return seenDays; }
    public void setSeenDays(Integer seenDays) { this.seenDays = seenDays; }
    public String getRecentDayCounts() { return recentDayCounts; }
    public void setRecentDayCounts(String recentDayCounts) { this.recentDayCounts = recentDayCounts; }
    public Long getLastIncidentId() { return lastIncidentId; }
    public void setLastIncidentId(Long lastIncidentId) { this.lastIncidentId = lastIncidentId; }
    public Integer getVerifiedCount() { return verifiedCount; }
    public void setVerifiedCount(Integer verifiedCount) { this.verifiedCount = verifiedCount; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
