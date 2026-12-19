package cn.aslight.workhub.model.ops.signal;

import java.time.LocalDateTime;

/** 每条业务线的信号配置行（REQ-8537152e）：数值为空表示取 application*.yml 的全局默认；hardSignalTypes 为空表示取全局默认。 */
public class SignalConfigEntity {
    private Long id;
    private String businessLineCode;
    private String environmentCode;
    private Boolean enabled;
    private String agentId;
    private Boolean directNotifyEnabled;
    private String hardSignalTypes;
    private Integer newWindowHours;
    private Integer spikeWindowMinutes;
    private Integer spikeThreshold;
    private Integer recurrentQuietDays;
    private Integer chronicDays;
    private Integer chronicStableRatio;
    private Integer stopMinutes;
    private Integer batchWindowSeconds;
    private Integer batchSize;
    private Integer lineSlots;
    private Integer redispatchMinutes;
    private Integer shiftHours;
    private Integer shiftMaxBatches;
    private Integer backlogThreshold;
    private Integer fallbackMinutes;
    private String remark;
    private String createdBy;
    private String updatedBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getBusinessLineCode() { return businessLineCode; }
    public void setBusinessLineCode(String businessLineCode) { this.businessLineCode = businessLineCode; }
    public String getEnvironmentCode() { return environmentCode; }
    public void setEnvironmentCode(String environmentCode) { this.environmentCode = environmentCode; }
    public Boolean getEnabled() { return enabled; }
    public void setEnabled(Boolean enabled) { this.enabled = enabled; }
    public String getAgentId() { return agentId; }
    public void setAgentId(String agentId) { this.agentId = agentId; }
    public Boolean getDirectNotifyEnabled() { return directNotifyEnabled; }
    public void setDirectNotifyEnabled(Boolean directNotifyEnabled) { this.directNotifyEnabled = directNotifyEnabled; }
    public String getHardSignalTypes() { return hardSignalTypes; }
    public void setHardSignalTypes(String hardSignalTypes) { this.hardSignalTypes = hardSignalTypes; }
    public Integer getNewWindowHours() { return newWindowHours; }
    public void setNewWindowHours(Integer newWindowHours) { this.newWindowHours = newWindowHours; }
    public Integer getSpikeWindowMinutes() { return spikeWindowMinutes; }
    public void setSpikeWindowMinutes(Integer spikeWindowMinutes) { this.spikeWindowMinutes = spikeWindowMinutes; }
    public Integer getSpikeThreshold() { return spikeThreshold; }
    public void setSpikeThreshold(Integer spikeThreshold) { this.spikeThreshold = spikeThreshold; }
    public Integer getRecurrentQuietDays() { return recurrentQuietDays; }
    public void setRecurrentQuietDays(Integer recurrentQuietDays) { this.recurrentQuietDays = recurrentQuietDays; }
    public Integer getChronicDays() { return chronicDays; }
    public void setChronicDays(Integer chronicDays) { this.chronicDays = chronicDays; }
    public Integer getChronicStableRatio() { return chronicStableRatio; }
    public void setChronicStableRatio(Integer chronicStableRatio) { this.chronicStableRatio = chronicStableRatio; }
    public Integer getStopMinutes() { return stopMinutes; }
    public void setStopMinutes(Integer stopMinutes) { this.stopMinutes = stopMinutes; }
    public Integer getBatchWindowSeconds() { return batchWindowSeconds; }
    public void setBatchWindowSeconds(Integer batchWindowSeconds) { this.batchWindowSeconds = batchWindowSeconds; }
    public Integer getBatchSize() { return batchSize; }
    public void setBatchSize(Integer batchSize) { this.batchSize = batchSize; }
    public Integer getLineSlots() { return lineSlots; }
    public void setLineSlots(Integer lineSlots) { this.lineSlots = lineSlots; }
    public Integer getRedispatchMinutes() { return redispatchMinutes; }
    public void setRedispatchMinutes(Integer redispatchMinutes) { this.redispatchMinutes = redispatchMinutes; }
    public Integer getShiftHours() { return shiftHours; }
    public void setShiftHours(Integer shiftHours) { this.shiftHours = shiftHours; }
    public Integer getShiftMaxBatches() { return shiftMaxBatches; }
    public void setShiftMaxBatches(Integer shiftMaxBatches) { this.shiftMaxBatches = shiftMaxBatches; }
    public Integer getBacklogThreshold() { return backlogThreshold; }
    public void setBacklogThreshold(Integer backlogThreshold) { this.backlogThreshold = backlogThreshold; }
    public Integer getFallbackMinutes() { return fallbackMinutes; }
    public void setFallbackMinutes(Integer fallbackMinutes) { this.fallbackMinutes = fallbackMinutes; }
    public String getRemark() { return remark; }
    public void setRemark(String remark) { this.remark = remark; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public String getUpdatedBy() { return updatedBy; }
    public void setUpdatedBy(String updatedBy) { this.updatedBy = updatedBy; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
