package cn.aslight.workhub.model.mcp;

import java.time.LocalDateTime;

/**
 * MCP 高风险调用人工二次授权审批单实体（冻结参数与 SHA-256 防篡改）。
 */
public class McpApprovalRequestEntity {

    private Long id;
    private String approvalNo;
    private String status;
    private Long requesterUserId;
    private String requesterUserName;
    private String clientId;
    private String clientName;
    private String clientTier;
    private String toolName;
    private String capabilityGroup;
    private String businessLineCode;
    private String environmentCode;
    private String argumentsJson;
    private String argumentsSha256;
    private String riskSource;
    private String riskLevel;
    private String riskReason;
    private String approvalMode;
    private String approverRoleCodesJson;
    private String decisionBy;
    private String decisionComment;
    private LocalDateTime decisionAt;
    private String resultJson;
    private String errorMessage;
    private LocalDateTime expiresAt;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getApprovalNo() { return approvalNo; }
    public void setApprovalNo(String approvalNo) { this.approvalNo = approvalNo; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public Long getRequesterUserId() { return requesterUserId; }
    public void setRequesterUserId(Long requesterUserId) { this.requesterUserId = requesterUserId; }
    public String getRequesterUserName() { return requesterUserName; }
    public void setRequesterUserName(String requesterUserName) { this.requesterUserName = requesterUserName; }
    public String getClientId() { return clientId; }
    public void setClientId(String clientId) { this.clientId = clientId; }
    public String getClientName() { return clientName; }
    public void setClientName(String clientName) { this.clientName = clientName; }
    public String getClientTier() { return clientTier; }
    public void setClientTier(String clientTier) { this.clientTier = clientTier; }
    public String getToolName() { return toolName; }
    public void setToolName(String toolName) { this.toolName = toolName; }
    public String getCapabilityGroup() { return capabilityGroup; }
    public void setCapabilityGroup(String capabilityGroup) { this.capabilityGroup = capabilityGroup; }
    public String getBusinessLineCode() { return businessLineCode; }
    public void setBusinessLineCode(String businessLineCode) { this.businessLineCode = businessLineCode; }
    public String getEnvironmentCode() { return environmentCode; }
    public void setEnvironmentCode(String environmentCode) { this.environmentCode = environmentCode; }
    public String getArgumentsJson() { return argumentsJson; }
    public void setArgumentsJson(String argumentsJson) { this.argumentsJson = argumentsJson; }
    public String getArgumentsSha256() { return argumentsSha256; }
    public void setArgumentsSha256(String argumentsSha256) { this.argumentsSha256 = argumentsSha256; }
    public String getRiskSource() { return riskSource; }
    public void setRiskSource(String riskSource) { this.riskSource = riskSource; }
    public String getRiskLevel() { return riskLevel; }
    public void setRiskLevel(String riskLevel) { this.riskLevel = riskLevel; }
    public String getRiskReason() { return riskReason; }
    public void setRiskReason(String riskReason) { this.riskReason = riskReason; }
    public String getApprovalMode() { return approvalMode; }
    public void setApprovalMode(String approvalMode) { this.approvalMode = approvalMode; }
    public String getApproverRoleCodesJson() { return approverRoleCodesJson; }
    public void setApproverRoleCodesJson(String approverRoleCodesJson) { this.approverRoleCodesJson = approverRoleCodesJson; }
    public String getDecisionBy() { return decisionBy; }
    public void setDecisionBy(String decisionBy) { this.decisionBy = decisionBy; }
    public String getDecisionComment() { return decisionComment; }
    public void setDecisionComment(String decisionComment) { this.decisionComment = decisionComment; }
    public LocalDateTime getDecisionAt() { return decisionAt; }
    public void setDecisionAt(LocalDateTime decisionAt) { this.decisionAt = decisionAt; }
    public String getResultJson() { return resultJson; }
    public void setResultJson(String resultJson) { this.resultJson = resultJson; }
    public String getErrorMessage() { return errorMessage; }
    public void setErrorMessage(String errorMessage) { this.errorMessage = errorMessage; }
    public LocalDateTime getExpiresAt() { return expiresAt; }
    public void setExpiresAt(LocalDateTime expiresAt) { this.expiresAt = expiresAt; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
