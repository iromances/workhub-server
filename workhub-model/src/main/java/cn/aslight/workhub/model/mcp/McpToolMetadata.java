package cn.aslight.workhub.model.mcp;

/**
 * 单个 MCP 工具的统一能力元数据。
 */
public record McpToolMetadata(
        String toolName,
        McpCapabilityGroup capabilityGroup,
        String displayName,
        boolean writeOperation,
        boolean internalAgentOnly,
        String defaultRiskLevel
) {
}
