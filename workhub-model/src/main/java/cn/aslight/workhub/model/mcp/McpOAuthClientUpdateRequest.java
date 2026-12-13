package cn.aslight.workhub.model.mcp;

/**
 * OAuth 客户端更新请求（管理员可调整客户端等级与启停）。
 */
public record McpOAuthClientUpdateRequest(
        String clientName,
        String clientTier,
        Boolean enabled
) {
}
