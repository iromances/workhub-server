package cn.aslight.workhub.model.mcp;

import java.time.LocalDateTime;

/**
 * 角色级 MCP 能力授权策略实体。
 */
public class McpRolePolicyEntity {

    private Long id;
    private Long roleId;
    private Boolean enabled;
    private String capabilityGroupsJson;
    private String allowedToolsOverrideJson;
    private String deniedToolsJson;
    private String businessLineScope;
    private String businessLineCodesJson;
    private Boolean allowProdEnv;
    private Boolean allowWriteTools;
    private String clientTiersJson;
    private String remark;
    private String updatedBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getRoleId() { return roleId; }
    public void setRoleId(Long roleId) { this.roleId = roleId; }
    public Boolean getEnabled() { return enabled; }
    public void setEnabled(Boolean enabled) { this.enabled = enabled; }
    public String getCapabilityGroupsJson() { return capabilityGroupsJson; }
    public void setCapabilityGroupsJson(String capabilityGroupsJson) { this.capabilityGroupsJson = capabilityGroupsJson; }
    public String getAllowedToolsOverrideJson() { return allowedToolsOverrideJson; }
    public void setAllowedToolsOverrideJson(String allowedToolsOverrideJson) { this.allowedToolsOverrideJson = allowedToolsOverrideJson; }
    public String getDeniedToolsJson() { return deniedToolsJson; }
    public void setDeniedToolsJson(String deniedToolsJson) { this.deniedToolsJson = deniedToolsJson; }
    public String getBusinessLineScope() { return businessLineScope; }
    public void setBusinessLineScope(String businessLineScope) { this.businessLineScope = businessLineScope; }
    public String getBusinessLineCodesJson() { return businessLineCodesJson; }
    public void setBusinessLineCodesJson(String businessLineCodesJson) { this.businessLineCodesJson = businessLineCodesJson; }
    public Boolean getAllowProdEnv() { return allowProdEnv; }
    public void setAllowProdEnv(Boolean allowProdEnv) { this.allowProdEnv = allowProdEnv; }
    public Boolean getAllowWriteTools() { return allowWriteTools; }
    public void setAllowWriteTools(Boolean allowWriteTools) { this.allowWriteTools = allowWriteTools; }
    public String getClientTiersJson() { return clientTiersJson; }
    public void setClientTiersJson(String clientTiersJson) { this.clientTiersJson = clientTiersJson; }
    public String getRemark() { return remark; }
    public void setRemark(String remark) { this.remark = remark; }
    public String getUpdatedBy() { return updatedBy; }
    public void setUpdatedBy(String updatedBy) { this.updatedBy = updatedBy; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
