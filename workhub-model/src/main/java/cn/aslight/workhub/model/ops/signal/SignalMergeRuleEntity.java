package cn.aslight.workhub.model.ops.signal;

import java.time.LocalDateTime;

/** 归并特例行（REQ-8537152e）：matchType 取 LOGGER、EXCEPTION；extraReplacements 是 [[正则, 替换], ...] 的 JSON；fixedTemplate 非空时直接当模板。 */
public class SignalMergeRuleEntity {
    private Long id;
    private String matchType;
    private String matchValue;
    private String extraReplacements;
    private String fixedTemplate;
    private Boolean enabled;
    private String origin;
    private String remark;
    private String createdBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getMatchType() { return matchType; }
    public void setMatchType(String matchType) { this.matchType = matchType; }
    public String getMatchValue() { return matchValue; }
    public void setMatchValue(String matchValue) { this.matchValue = matchValue; }
    public String getExtraReplacements() { return extraReplacements; }
    public void setExtraReplacements(String extraReplacements) { this.extraReplacements = extraReplacements; }
    public String getFixedTemplate() { return fixedTemplate; }
    public void setFixedTemplate(String fixedTemplate) { this.fixedTemplate = fixedTemplate; }
    public Boolean getEnabled() { return enabled; }
    public void setEnabled(Boolean enabled) { this.enabled = enabled; }
    public String getOrigin() { return origin; }
    public void setOrigin(String origin) { this.origin = origin; }
    public String getRemark() { return remark; }
    public void setRemark(String remark) { this.remark = remark; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
