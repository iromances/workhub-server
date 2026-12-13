package cn.aslight.workhub.model.mcp;

/**
 * 创建个人访问令牌（PAT）响应（token 明文仅返回这一次）。
 */
public record McpPersonalTokenCreateResponse(
        McpPersonalTokenResponse meta,
        String token
) {
}
