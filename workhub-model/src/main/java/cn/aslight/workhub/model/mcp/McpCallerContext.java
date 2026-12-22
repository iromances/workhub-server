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
        /** 内部服务共享凭据。 */
        INTERNAL_SERVICE,
        /** 仅在一次有效 CLI 轮次内可用。 */
        DIGITAL_EMPLOYEE,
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

    public static McpCallerContext employee(String runId, String agentId) {
        return new McpCallerContext(CallerType.DIGITAL_EMPLOYEE, ClientTier.INTERNAL_CLIENT,
                null, "workhub-agent", "数字员工", List.of(), List.of(), runId, agentId, null);
    }

    public boolean isEmployee() {
        return callerType == CallerType.DIGITAL_EMPLOYEE;
    }

    public boolean isExternal() {
        return callerType != CallerType.INTERNAL_SERVICE && !isEmployee();
    }

    public boolean isCloudAi() {
        return clientTier == ClientTier.EXTERNAL_CLOUD_AI;
    }
}
