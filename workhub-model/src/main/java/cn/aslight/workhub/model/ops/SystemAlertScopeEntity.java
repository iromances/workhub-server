package cn.aslight.workhub.model.ops;

import java.time.LocalDateTime;
import java.util.List;

public class SystemAlertScopeEntity {

    private Long id;
    private String businessLineCode;
    private String environmentCode;
    private String watchMode;
    /** 日志来源，取值见 {@link SystemAlertLogSourceType}；存量范围都是 ELK（REQ-ac608c0d）。 */
    private String sourceType = SystemAlertLogSourceType.ELK.name();
    private Boolean enabled;
    private String remark;
    private List<SystemAlertScopeServiceEntity> services = List.of();
    private List<String> indexPatterns = List.of();
    /** LTS 来源的读取目标。ELK 来源下为空列表；两套配置互不覆盖，改回来源即可回滚。 */
    private List<SystemAlertScopeStreamEntity> logStreams = List.of();
    private String indexPatternExpression;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getBusinessLineCode() { return businessLineCode; }
    public void setBusinessLineCode(String businessLineCode) { this.businessLineCode = businessLineCode; }
    public String getEnvironmentCode() { return environmentCode; }
    public void setEnvironmentCode(String environmentCode) { this.environmentCode = environmentCode; }
    public String getWatchMode() { return watchMode; }
    public void setWatchMode(String watchMode) { this.watchMode = watchMode; }
    public String getSourceType() { return sourceType; }
    public void setSourceType(String sourceType) { this.sourceType = sourceType; }
    /** 不参与 JSON 序列化（不是 getter），只供读取方按枚举判断。 */
    public SystemAlertLogSourceType source() { return SystemAlertLogSourceType.parse(sourceType); }
    /**
     * 读取目标的表达式，交给日志来源实现去解析：ES 是逗号分隔的索引模式，LTS 是逗号分隔的「日志组ID/日志流ID」。
     * 不参与 JSON 序列化。
     */
    public String targetExpression() {
        if (source() == SystemAlertLogSourceType.LTS) {
            return logStreams.stream().map(SystemAlertScopeStreamEntity::target).collect(java.util.stream.Collectors.joining(","));
        }
        return indexPatternExpression;
    }
    public Boolean getEnabled() { return enabled; }
    public void setEnabled(Boolean enabled) { this.enabled = enabled; }
    public String getRemark() { return remark; }
    public void setRemark(String remark) { this.remark = remark; }
    public List<SystemAlertScopeServiceEntity> getServices() { return services; }
    public void setServices(List<SystemAlertScopeServiceEntity> services) {
        this.services = services == null ? List.of() : List.copyOf(services);
    }
    public List<String> getIndexPatterns() { return indexPatterns; }
    public void setIndexPatterns(List<String> indexPatterns) {
        this.indexPatterns = indexPatterns == null ? List.of() : List.copyOf(indexPatterns);
    }
    public List<SystemAlertScopeStreamEntity> getLogStreams() { return logStreams; }
    public void setLogStreams(List<SystemAlertScopeStreamEntity> logStreams) {
        this.logStreams = logStreams == null ? List.of() : List.copyOf(logStreams);
    }
    public String getIndexPatternExpression() { return indexPatternExpression; }
    public void setIndexPatternExpression(String indexPatternExpression) { this.indexPatternExpression = indexPatternExpression; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
