package cn.aslight.workhub.model.mcp;

import java.time.LocalDateTime;

/**
 * 已签发 OAuth 授权会话响应。
 */
public record McpOAuthSessionResponse(
        Long id,
        String clientId,
        String clientName,
        String clientTier,
        Long userId,
        String userName,
        String scope,
        LocalDateTime accessExpiresAt,
        LocalDateTime refreshExpiresAt,
        LocalDateTime revokedAt,
        LocalDateTime lastUsedAt,
        String createdIp,
        LocalDateTime createdAt,
        boolean active
) {
}
