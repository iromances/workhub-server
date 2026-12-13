package cn.aslight.workhub.model.mcp;

import java.time.LocalDateTime;

/**
 * 个人访问令牌（PAT）列表响应（不含明文）。
 */
public record McpPersonalTokenResponse(
        Long id,
        String userName,
        String label,
        String tokenPrefix,
        String clientTier,
        LocalDateTime expiresAt,
        LocalDateTime revokedAt,
        LocalDateTime lastUsedAt,
        LocalDateTime createdAt,
        boolean active
) {
}
