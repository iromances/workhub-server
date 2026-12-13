package cn.aslight.workhub.model.mcp;

import java.time.LocalDateTime;

/**
 * 全局 MCP 开放治理与风控配置实体（单行表，id=1）。
 */
public class McpGovernanceConfigEntity {

    private Long id;
    private Boolean externalMcpEnabled;
    private Boolean externalWriteEnabled;
    private Boolean patEnabled;
    private String identityProvider;
    private String approvalChannel;
    private String publicBaseUrl;
    private String externalAllowedToolsJson;
    private String cloudAiAllowedToolsJson;
    private Boolean forceMaskExternal;
    private String extraMaskPatternsJson;
    private Boolean aiRiskReviewEnabled;
    private Integer aiRiskReviewTimeoutSeconds;
    private String aiRiskReviewFallback;
    private String aiRiskReviewPolicy;
    private Integer approvalWaitSeconds;
    private Integer approvalTtlSeconds;
    private String approvalMode;
    private String approverRoleCodesJson;
    private String updatedBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Boolean getExternalMcpEnabled() { return externalMcpEnabled; }
    public void setExternalMcpEnabled(Boolean externalMcpEnabled) { this.externalMcpEnabled = externalMcpEnabled; }
    public Boolean getExternalWriteEnabled() { return externalWriteEnabled; }
    public void setExternalWriteEnabled(Boolean externalWriteEnabled) { this.externalWriteEnabled = externalWriteEnabled; }
    public Boolean getPatEnabled() { return patEnabled; }
    public void setPatEnabled(Boolean patEnabled) { this.patEnabled = patEnabled; }
    public String getIdentityProvider() { return identityProvider; }
    public void setIdentityProvider(String identityProvider) { this.identityProvider = identityProvider; }
    public String getApprovalChannel() { return approvalChannel; }
    public void setApprovalChannel(String approvalChannel) { this.approvalChannel = approvalChannel; }
    public String getPublicBaseUrl() { return publicBaseUrl; }
    public void setPublicBaseUrl(String publicBaseUrl) { this.publicBaseUrl = publicBaseUrl; }
    public String getExternalAllowedToolsJson() { return externalAllowedToolsJson; }
    public void setExternalAllowedToolsJson(String externalAllowedToolsJson) { this.externalAllowedToolsJson = externalAllowedToolsJson; }
    public String getCloudAiAllowedToolsJson() { return cloudAiAllowedToolsJson; }
    public void setCloudAiAllowedToolsJson(String cloudAiAllowedToolsJson) { this.cloudAiAllowedToolsJson = cloudAiAllowedToolsJson; }
    public Boolean getForceMaskExternal() { return forceMaskExternal; }
    public void setForceMaskExternal(Boolean forceMaskExternal) { this.forceMaskExternal = forceMaskExternal; }
    public String getExtraMaskPatternsJson() { return extraMaskPatternsJson; }
    public void setExtraMaskPatternsJson(String extraMaskPatternsJson) { this.extraMaskPatternsJson = extraMaskPatternsJson; }
    public Boolean getAiRiskReviewEnabled() { return aiRiskReviewEnabled; }
    public void setAiRiskReviewEnabled(Boolean aiRiskReviewEnabled) { this.aiRiskReviewEnabled = aiRiskReviewEnabled; }
    public Integer getAiRiskReviewTimeoutSeconds() { return aiRiskReviewTimeoutSeconds; }
    public void setAiRiskReviewTimeoutSeconds(Integer aiRiskReviewTimeoutSeconds) { this.aiRiskReviewTimeoutSeconds = aiRiskReviewTimeoutSeconds; }
    public String getAiRiskReviewFallback() { return aiRiskReviewFallback; }
    public void setAiRiskReviewFallback(String aiRiskReviewFallback) { this.aiRiskReviewFallback = aiRiskReviewFallback; }
    public String getAiRiskReviewPolicy() { return aiRiskReviewPolicy; }
    public void setAiRiskReviewPolicy(String aiRiskReviewPolicy) { this.aiRiskReviewPolicy = aiRiskReviewPolicy; }
    public Integer getApprovalWaitSeconds() { return approvalWaitSeconds; }
    public void setApprovalWaitSeconds(Integer approvalWaitSeconds) { this.approvalWaitSeconds = approvalWaitSeconds; }
    public Integer getApprovalTtlSeconds() { return approvalTtlSeconds; }
    public void setApprovalTtlSeconds(Integer approvalTtlSeconds) { this.approvalTtlSeconds = approvalTtlSeconds; }
    public String getApprovalMode() { return approvalMode; }
    public void setApprovalMode(String approvalMode) { this.approvalMode = approvalMode; }
    public String getApproverRoleCodesJson() { return approverRoleCodesJson; }
    public void setApproverRoleCodesJson(String approverRoleCodesJson) { this.approverRoleCodesJson = approverRoleCodesJson; }
    public String getUpdatedBy() { return updatedBy; }
    public void setUpdatedBy(String updatedBy) { this.updatedBy = updatedBy; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
