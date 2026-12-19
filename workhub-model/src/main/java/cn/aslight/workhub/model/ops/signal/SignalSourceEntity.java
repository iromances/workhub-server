package cn.aslight.workhub.model.ops.signal;

import java.time.LocalDateTime;

/** 信号源登记行（REQ-8537152e）。signalType 取 LOG、STATE；collectMode 取 SCHEDULED、ON_DEMAND、PUSH。 */
public class SignalSourceEntity {
    private String sourceCode;
    private String sourceName;
    private String signalType;
    private String collectMode;
    private Integer defaultIntervalSeconds;
    private Boolean enabled;
    private String description;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public String getSourceCode() { return sourceCode; }
    public void setSourceCode(String sourceCode) { this.sourceCode = sourceCode; }
    public String getSourceName() { return sourceName; }
    public void setSourceName(String sourceName) { this.sourceName = sourceName; }
    public String getSignalType() { return signalType; }
    public void setSignalType(String signalType) { this.signalType = signalType; }
    public String getCollectMode() { return collectMode; }
    public void setCollectMode(String collectMode) { this.collectMode = collectMode; }
    public Integer getDefaultIntervalSeconds() { return defaultIntervalSeconds; }
    public void setDefaultIntervalSeconds(Integer defaultIntervalSeconds) { this.defaultIntervalSeconds = defaultIntervalSeconds; }
    public Boolean getEnabled() { return enabled; }
    public void setEnabled(Boolean enabled) { this.enabled = enabled; }
    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
