package cn.aslight.workhub.model.mcp;

import java.time.LocalDateTime;
import java.util.List;

/**
 * OAuth 客户端管理响应。
 */
public record McpOAuthClientResponse(
        Long id,
        String clientId,
        String clientName,
        List<String> redirectUris,
        List<String> grantTypes,
        String tokenEndpointAuthMethod,
        String clientTier,
        String registrationSource,
        boolean enabled,
        LocalDateTime createdAt,
        LocalDateTime updatedAt
) {
}
