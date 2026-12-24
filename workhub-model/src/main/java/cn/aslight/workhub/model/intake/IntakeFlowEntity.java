package cn.aslight.workhub.model.intake;

import java.time.LocalDateTime;

/**
 * 立项审批流程定义（REQ-d4ba7da5）。每种需求类型多个版本，至多一个启用；每次保存节点链产生新版本，
 * 在途的需求单用它提交那一轮时记下的 flow_id，不受之后改配置的影响。
 */
public class IntakeFlowEntity {
    /** 研发需求 / 数据提取/运维 */
    public static final String TYPE_DEVELOPMENT = "研发需求";
    public static final String TYPE_OPERATIONS = "数据提取/运维";

    private Long id;
    private String requirementType;
    private Integer version;
    private Boolean enabled;
    private String updatedBy;
    private LocalDateTime updatedAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getRequirementType() {
        return requirementType;
    }

    public void setRequirementType(String requirementType) {
        this.requirementType = requirementType;
    }

    public Integer getVersion() {
        return version;
    }

    public void setVersion(Integer version) {
        this.version = version;
    }

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }

    public String getUpdatedBy() {
        return updatedBy;
    }

    public void setUpdatedBy(String updatedBy) {
        this.updatedBy = updatedBy;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}
