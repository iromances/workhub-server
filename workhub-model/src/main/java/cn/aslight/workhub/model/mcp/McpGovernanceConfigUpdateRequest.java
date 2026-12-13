package cn.aslight.workhub.model.mcp;

import java.util.List;

/**
 * 更新全局 MCP 开放治理与风控配置请求。
 */
public record McpGovernanceConfigUpdateRequest(
        Boolean externalMcpEnabled,
        Boolean externalWriteEnabled,
        Boolean patEnabled,
        String identityProvider,
        String approvalChannel,
        String publicBaseUrl,
        List<String> externalAllowedTools,
        List<String> cloudAiAllowedTools,
        Boolean forceMaskExternal,
        List<String> extraMaskPatterns,
        Boolean aiRiskReviewEnabled,
        Integer aiRiskReviewTimeoutSeconds,
        String aiRiskReviewFallback,
        String aiRiskReviewPolicy,
        Integer approvalWaitSeconds,
        Integer approvalTtlSeconds,
        String approvalMode,
        List<String> approverRoleCodes
) {
}
