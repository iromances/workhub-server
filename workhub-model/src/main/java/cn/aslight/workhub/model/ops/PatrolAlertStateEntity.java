package cn.aslight.workhub.model.ops;

import java.time.LocalDateTime;

/** 巡检通报状态行（REQ-8537152e）：同一业务线、环境、签名最近一次通报的记录。 */
public class PatrolAlertStateEntity {
    private Long id;
    private String businessLineCode;
    private String environmentCode;
    private String signature;
    private String severity;
    private Integer alertCount;
    private LocalDateTime firstAlertedAt;
    private LocalDateTime lastAlertedAt;
    private LocalDateTime resolvedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getBusinessLineCode() { return businessLineCode; }
    public void setBusinessLineCode(String businessLineCode) { this.businessLineCode = businessLineCode; }
    public String getEnvironmentCode() { return environmentCode; }
    public void setEnvironmentCode(String environmentCode) { this.environmentCode = environmentCode; }
    public String getSignature() { return signature; }
    public void setSignature(String signature) { this.signature = signature; }
    public String getSeverity() { return severity; }
    public void setSeverity(String severity) { this.severity = severity; }
    public Integer getAlertCount() { return alertCount; }
    public void setAlertCount(Integer alertCount) { this.alertCount = alertCount; }
    public LocalDateTime getFirstAlertedAt() { return firstAlertedAt; }
    public void setFirstAlertedAt(LocalDateTime firstAlertedAt) { this.firstAlertedAt = firstAlertedAt; }
    public LocalDateTime getLastAlertedAt() { return lastAlertedAt; }
    public void setLastAlertedAt(LocalDateTime lastAlertedAt) { this.lastAlertedAt = lastAlertedAt; }
    public LocalDateTime getResolvedAt() { return resolvedAt; }
    public void setResolvedAt(LocalDateTime resolvedAt) { this.resolvedAt = resolvedAt; }
}
