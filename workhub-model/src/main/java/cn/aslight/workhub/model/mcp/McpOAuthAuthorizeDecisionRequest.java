package cn.aslight.workhub.model.mcp;

/**
 * 前端已登录用户的 OAuth 授权同意或拒绝请求。
 */
public record McpOAuthAuthorizeDecisionRequest(
        String clientId,
        String redirectUri,
        String scope,
        String state,
        String codeChallenge,
        String codeChallengeMethod,
        String resource,
        boolean approved
) {
}
