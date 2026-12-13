package cn.aslight.workhub.model.mcp;

import java.util.List;

/**
 * MCP 运行时调用者身份上下文。
 */
public record McpCallerContext(
        CallerType callerType,
        ClientTier clientTier,
        Long userId,
        String userName,
        String displayName,
        List<Long> roleIds,
        List<String> roleCodes,
        String clientId,
        String clientName,
        Long tokenId
) {

    public enum CallerType {
        /** 既有共享静态 Token（平台内部数字员工 CLI / 内部系统调用），保持全量兼容。 */
        INTERNAL_SERVICE,
        /** 通过 WorkHub OAuth 2.1 登录授权的外部 AI 客户端。 */
        EXTERNAL_OAUTH,
        /** 通过可选个人访问令牌 PAT 接入的外部客户端。 */
        EXTERNAL_PAT
    }

    public enum ClientTier {
        /** 公司内网运行或本地桌面客户端（ZCode、Codex、Cursor、VS Code、Claude Code 等）。 */
        INTERNAL_CLIENT,
        /** 外部公有云大模型平台（ChatGPT、Claude 网页/App 等）。 */
        EXTERNAL_CLOUD_AI
    }

    public static McpCallerContext internalService() {
        return new McpCallerContext(
                CallerType.INTERNAL_SERVICE,
                ClientTier.INTERNAL_CLIENT,
                null,
                "workhub-mcp",
                "WorkHub Internal",
                List.of(),
                List.of(),
                "workhub-internal",
                "WorkHub Internal",
                null
        );
    }

    public boolean isExternal() {
        return callerType != CallerType.INTERNAL_SERVICE;
    }

    public boolean isCloudAi() {
        return clientTier == ClientTier.EXTERNAL_CLOUD_AI;
    }
}
