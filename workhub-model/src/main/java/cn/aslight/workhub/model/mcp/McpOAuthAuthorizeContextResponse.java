package cn.aslight.workhub.model.mcp;

import java.util.List;

/**
 * 前端 OAuth 授权确认页上下文响应。
 */
public record McpOAuthAuthorizeContextResponse(
        boolean externalMcpEnabled,
        String identityProvider,
        String clientId,
        String clientName,
        String clientTier,
        String redirectUri,
        String scope,
        String state,
        String userName,
        String displayName,
        boolean userAuthorizedForMcp,
        String unauthorizedReason,
        List<String> effectiveRoles,
        List<String> effectiveCapabilityGroups,
        List<String> effectiveTools,
        boolean allowProdEnv,
        boolean forceMaskExternal
) {
}
