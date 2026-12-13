package cn.aslight.workhub.model.mcp;

import java.time.LocalDateTime;

/**
 * MCP 硬性风控拦截规则实体。
 */
public class McpRiskRuleEntity {

    private Long id;
    private String ruleCode;
    private String ruleName;
    private Boolean enabled;
    private Integer priority;
    private String toolPattern;
    private String environmentPattern;
    private String clientTier;
    private String argumentRegex;
    private String action;
    private String approvalMode;
    private String reasonTemplate;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getRuleCode() { return ruleCode; }
    public void setRuleCode(String ruleCode) { this.ruleCode = ruleCode; }
    public String getRuleName() { return ruleName; }
    public void setRuleName(String ruleName) { this.ruleName = ruleName; }
    public Boolean getEnabled() { return enabled; }
    public void setEnabled(Boolean enabled) { this.enabled = enabled; }
    public Integer getPriority() { return priority; }
    public void setPriority(Integer priority) { this.priority = priority; }
    public String getToolPattern() { return toolPattern; }
    public void setToolPattern(String toolPattern) { this.toolPattern = toolPattern; }
    public String getEnvironmentPattern() { return environmentPattern; }
    public void setEnvironmentPattern(String environmentPattern) { this.environmentPattern = environmentPattern; }
    public String getClientTier() { return clientTier; }
    public void setClientTier(String clientTier) { this.clientTier = clientTier; }
    public String getArgumentRegex() { return argumentRegex; }
    public void setArgumentRegex(String argumentRegex) { this.argumentRegex = argumentRegex; }
    public String getAction() { return action; }
    public void setAction(String action) { this.action = action; }
    public String getApprovalMode() { return approvalMode; }
    public void setApprovalMode(String approvalMode) { this.approvalMode = approvalMode; }
    public String getReasonTemplate() { return reasonTemplate; }
    public void setReasonTemplate(String reasonTemplate) { this.reasonTemplate = reasonTemplate; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
