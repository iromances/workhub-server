package cn.aslight.workhub.model.mcp;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 人工二次授权审批单响应。
 */
public record McpApprovalResponse(
        Long id,
        String approvalNo,
        String status,
        Long requesterUserId,
        String requesterUserName,
        String clientId,
        String clientName,
        String clientTier,
        String toolName,
        String capabilityGroup,
        String businessLineCode,
        String environmentCode,
        String argumentsJson,
        String argumentsSha256,
        String riskSource,
        String riskLevel,
        String riskReason,
        String approvalMode,
        List<String> approverRoleCodes,
        String decisionBy,
        String decisionComment,
        LocalDateTime decisionAt,
        String resultJson,
        String errorMessage,
        LocalDateTime expiresAt,
        LocalDateTime createdAt,
        boolean canApprove,
        String approvalUrl,
        String businessLineName
) {
}
