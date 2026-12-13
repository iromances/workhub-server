package cn.aslight.workhub.model.mcp;

import java.util.List;
import java.util.Map;

/**
 * AI 插件与一键接入中心数据包（无密钥，全部走 OAuth 自动授权）。
 */
public record McpPluginBundleResponse(
        String baseUrl,
        String mcpEndpoint,
        String protectedResourceMetadataUrl,
        String authorizationServerMetadataUrl,
        boolean externalMcpEnabled,
        boolean externalWriteEnabled,
        boolean patEnabled,
        boolean forceMaskExternal,
        String identityProvider,
        String approvalChannel,
        boolean httpsEndpoint,
        String networkNotice,
        String cursorDeeplink,
        String vscodeDeeplink,
        String claudeCodeCommand,
        String codexCommand,
        Map<String, String> marketplaceFiles,
        List<CapabilityGroupSummary> capabilityGroups
) {
    public record CapabilityGroupSummary(
            String code,
            String displayName,
            String description,
            boolean writeGroup,
            boolean internalAgentOnly,
            List<McpToolMetadata> tools
    ) {
    }
}
