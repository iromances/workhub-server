package cn.aslight.workhub.model.mcp;

/**
 * AI 客户端接入信息。token 只对持 MCP 资源管理权限的操作人返回明文，其余为 null。
 */
public record McpAccessResponse(String path,
                                String publicBaseUrl,
                                boolean tokenConfigured,
                                String token) {
}
