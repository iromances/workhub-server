package cn.aslight.workhub.model.mcp;

/**
 * 创建个人访问令牌（PAT）请求。
 */
public record McpPersonalTokenCreateRequest(
        String label,
        Integer expireDays,
        String clientTier
) {
}
