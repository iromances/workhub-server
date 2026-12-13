package cn.aslight.workhub.model.mcp;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 全局 MCP 开放治理与风控配置响应。
 */
public record McpGovernanceConfigResponse(
        boolean externalMcpEnabled,
        boolean externalWriteEnabled,
        boolean patEnabled,
        String identityProvider,
        List<String> availableIdentityProviders,
        String approvalChannel,
        List<String> availableApprovalChannels,
        String publicBaseUrl,
        List<String> externalAllowedTools,
        List<String> cloudAiAllowedTools,
        boolean forceMaskExternal,
        List<String> extraMaskPatterns,
        boolean aiRiskReviewEnabled,
        int aiRiskReviewTimeoutSeconds,
        String aiRiskReviewFallback,
        String aiRiskReviewPolicy,
        boolean aiRiskReviewUseCaseConfigured,
        int approvalWaitSeconds,
        int approvalTtlSeconds,
        String approvalMode,
        List<String> approverRoleCodes,
        String updatedBy,
        LocalDateTime updatedAt
) {
}
