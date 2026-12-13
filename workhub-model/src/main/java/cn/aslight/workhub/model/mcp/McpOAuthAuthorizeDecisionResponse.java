package cn.aslight.workhub.model.mcp;

/**
 * 前端 OAuth 授权决定响应（返回带 code 或 error 的回调地址）。
 */
public record McpOAuthAuthorizeDecisionResponse(
        String redirectUrl
) {
}
