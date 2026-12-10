package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.config.McpProperties;
import cn.aslight.workhub.model.mcp.McpAccessResponse;
import cn.aslight.workhub.service.system.SystemAuditService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.Optional;
import java.util.Set;

/**
 * AI 客户端接入信息：端点路径、对外基地址和运行时 Token。
 * Token 持有者拥有全部 MCP 工具权限，所以明文只对持 MCP 资源管理权限的操作人返回，并记录操作日志。
 */
@Service
public class McpAccessService {

    /** MCP 运行时端点路径，与 McpRuntimeController 的映射一致。 */
    static final String RUNTIME_PATH = "/api/mcp/runtime";
    /** Token 明文只对持有这个权限的操作人可见。 */
    static final String MANAGE_PERMISSION = "ops:mcp-resource:manage";

    private final McpProperties mcpProperties;
    private final String environmentAccessToken;
    private final String publicBaseUrl;
    private final SystemAuditService auditService;

    public McpAccessService(McpProperties mcpProperties,
                            @Value("${WORKHUB_MCP_ACCESS_TOKEN:}") String environmentAccessToken,
                            @Value("${workhub.mcp.public-base-url:}") String publicBaseUrl,
                            SystemAuditService auditService) {
        this.mcpProperties = mcpProperties;
        this.environmentAccessToken = environmentAccessToken;
        this.publicBaseUrl = publicBaseUrl;
        this.auditService = auditService;
    }

    /** 与 McpAccessTokenAuthenticationFilter 同一口径：环境变量优先，其次配置文件。 */
    public Optional<String> token() {
        if (StringUtils.hasText(environmentAccessToken)) {
            return Optional.of(environmentAccessToken);
        }
        return Optional.ofNullable(mcpProperties.getAccessToken()).filter(StringUtils::hasText);
    }

    public McpAccessResponse access(Set<String> permissions, String operator, String ip) {
        Optional<String> token = token();
        String revealed = permissions.contains(MANAGE_PERMISSION) ? token.orElse(null) : null;
        if (revealed != null) {
            auditService.operation(operator, MANAGE_PERMISSION, "REVEAL_ACCESS_TOKEN", "MCP_ACCESS_TOKEN",
                    null, null, null, "SUCCESS", null, ip);
        }
        return new McpAccessResponse(RUNTIME_PATH, trimToNull(publicBaseUrl), token.isPresent(), revealed);
    }

    private static String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }
}
