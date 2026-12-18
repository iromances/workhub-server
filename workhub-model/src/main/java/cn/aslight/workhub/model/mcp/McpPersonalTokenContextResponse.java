package cn.aslight.workhub.model.mcp;

import java.util.List;

/** 当前登录用户的个人访问令牌自助状态，客户端授权与全局开关分别返回。 */
public record McpPersonalTokenContextResponse(
        List<String> clientTiers,
        boolean hasTokens,
        boolean externalMcpEnabled,
        boolean patEnabled,
        String mcpEndpoint
) {
}
