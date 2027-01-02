package cn.aslight.workhub.model.ops;

import java.time.LocalDateTime;

/** 通报策略行（REQ-8537152e）。environmentCode 为空串表示全部环境；channels 为逗号分隔的 INBOX、WECOM。 */
public class NotifyPolicyEntity {
    private Long id;
    private String businessLineCode;
    private String environmentCode;
    private String severity;
    private String channels;
    private Integer respondMinutes;
    private Integer resolveMinutes;
    private Integer suppressHours;
    private String targetType;
    private Integer progressMinutes;
    private Integer overdueReminderMinutes;
    private String calendarVersion;
    private Long policyVersion;
    private String createdBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getBusinessLineCode() { return businessLineCode; }
    public void setBusinessLineCode(String businessLineCode) { this.businessLineCode = businessLineCode; }
    public String getEnvironmentCode() { return environmentCode; }
    public void setEnvironmentCode(String environmentCode) { this.environmentCode = environmentCode; }
    public String getSeverity() { return severity; }
    public void setSeverity(String severity) { this.severity = severity; }
    public String getChannels() { return channels; }
    public void setChannels(String channels) { this.channels = channels; }
    public Integer getRespondMinutes() { return respondMinutes; }
    public void setRespondMinutes(Integer respondMinutes) { this.respondMinutes = respondMinutes; }
    public Integer getResolveMinutes() { return resolveMinutes; }
    public void setResolveMinutes(Integer resolveMinutes) { this.resolveMinutes = resolveMinutes; }
    public Integer getSuppressHours() { return suppressHours; }
    public void setSuppressHours(Integer suppressHours) { this.suppressHours = suppressHours; }
    public String getTargetType() { return targetType; }
    public void setTargetType(String targetType) { this.targetType = targetType; }
    public Integer getProgressMinutes() { return progressMinutes; }
    public void setProgressMinutes(Integer progressMinutes) { this.progressMinutes = progressMinutes; }
    public Integer getOverdueReminderMinutes() { return overdueReminderMinutes; }
    public void setOverdueReminderMinutes(Integer overdueReminderMinutes) { this.overdueReminderMinutes = overdueReminderMinutes; }
    public String getCalendarVersion() { return calendarVersion; }
    public void setCalendarVersion(String calendarVersion) { this.calendarVersion = calendarVersion; }
    public Long getPolicyVersion() { return policyVersion; }
    public void setPolicyVersion(Long policyVersion) { this.policyVersion = policyVersion; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
