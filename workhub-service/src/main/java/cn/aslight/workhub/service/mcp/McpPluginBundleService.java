package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.model.mcp.McpGovernanceConfigEntity;
import cn.aslight.workhub.model.mcp.McpPluginBundleResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * AI 插件与一键接入中心数据包生成服务。
 *
 * <p>生成的所有插件壳与深链接均不含静态密钥，只指向统一的 WorkHub 远程 MCP 地址；
 * 客户端连上后自动触发标准 OAuth 2.1 登录授权，后续服务端新增/变更能力员工端免重装自动生效。</p>
 */
@Service
public class McpPluginBundleService {

    private final McpGovernanceConfigService governanceConfigService;
    private final McpCapabilityCatalog capabilityCatalog;
    private final ObjectMapper objectMapper;

    @Autowired
    public McpPluginBundleService(McpGovernanceConfigService governanceConfigService,
                                  McpCapabilityCatalog capabilityCatalog) {
        this.governanceConfigService = governanceConfigService;
        this.capabilityCatalog = capabilityCatalog;
        this.objectMapper = new ObjectMapper();
    }

    public McpPluginBundleResponse buildBundle(HttpServletRequest request) {
        String baseUrl = governanceConfigService.resolveBaseUrl(request);
        String endpoint = baseUrl + "/api/mcp/runtime";
        McpGovernanceConfigEntity config = governanceConfigService.getEntity();
        boolean isHttps = baseUrl.toLowerCase().startsWith("https://");
        String networkNotice = isHttps
                ? "当前已配置 HTTPS 地址：PC 端（ZCode/Codex/Cursor/VS Code/Claude Code）与云端/移动端 AI（ChatGPT/Claude）均可按 OAuth 2.1 接入。"
                : "当前为内网 HTTP（IP+端口）地址：公司内网 PC 客户端（ZCode/Codex/Cursor/VS Code/Claude Code）可直接跑通完整 OAuth 授权与能力调用；ChatGPT/Claude 网页与手机 App 需将来替换公网 HTTPS 域名后接入（届时仅需改对外地址配置，无需改代码或重装业务能力）。";

        String cursorDeeplink = buildCursorDeeplink(endpoint);
        String vscodeDeeplink = buildVscodeDeeplink(endpoint);
        String claudeCodeCommand = "claude mcp add --transport http workhub " + endpoint;
        String codexCommand = "codex mcp add workhub --url " + endpoint;

        Map<String, String> files = buildMarketplaceFiles(endpoint);

        return new McpPluginBundleResponse(
                baseUrl,
                endpoint,
                baseUrl + "/.well-known/oauth-protected-resource",
                baseUrl + "/.well-known/oauth-authorization-server",
                Boolean.TRUE.equals(config.getExternalMcpEnabled()),
                Boolean.TRUE.equals(config.getExternalWriteEnabled()),
                Boolean.TRUE.equals(config.getPatEnabled()),
                config.getForceMaskExternal() == null || config.getForceMaskExternal(),
                config.getIdentityProvider(),
                config.getApprovalChannel(),
                isHttps,
                networkNotice,
                cursorDeeplink,
                vscodeDeeplink,
                claudeCodeCommand,
                codexCommand,
                files,
                capabilityCatalog.groupSummaries()
        );
    }

    private String buildCursorDeeplink(String endpoint) {
        String configJson = toCompactJson(Map.of("url", endpoint));
        String encoded = Base64.getEncoder().encodeToString(configJson.getBytes(StandardCharsets.UTF_8));
        return "cursor://anysphere.cursor-deeplink/mcp/install?name=workhub&config=" + urlEncode(encoded);
    }

    private String buildVscodeDeeplink(String endpoint) {
        Map<String, Object> config = new LinkedHashMap<>();
        config.put("name", "workhub");
        config.put("type", "http");
        config.put("url", endpoint);
        return "vscode:mcp/install?" + urlEncode(toCompactJson(config));
    }

    private Map<String, String> buildMarketplaceFiles(String endpoint) {
        Map<String, String> files = new LinkedHashMap<>();

        Map<String, Object> marketplacePlugin = new LinkedHashMap<>();
        marketplacePlugin.put("name", "workhub-mcp");
        marketplacePlugin.put("source", "./plugins/workhub-mcp");
        marketplacePlugin.put("version", "1.0.0");
        marketplacePlugin.put("description", "连接 WorkHub 企业开放能力网关（免配置密钥，自动 OAuth 登录，服务端能力热更新）");
        marketplacePlugin.put("displayName", "WorkHub MCP");
        marketplacePlugin.put("displayName_i18n", Map.of("zh-CN", "WorkHub 企业开放能力"));
        marketplacePlugin.put("description_i18n", Map.of("zh-CN", "一次安装，随 WorkHub 服务端自动更新企业集成与研发运维能力"));
        marketplacePlugin.put("category", "developer-tools");

        Map<String, Object> marketplace = new LinkedHashMap<>();
        marketplace.put("name", "workhub-enterprise-marketplace");
        marketplace.put("description", "公司内部 WorkHub AI 能力私有插件市场");
        marketplace.put("plugins", List.of(marketplacePlugin));
        String marketplaceJson = toPrettyJson(marketplace);
        files.put("marketplace.json", marketplaceJson);
        files.put(".claude-plugin/marketplace.json", marketplaceJson);

        Map<String, Object> pluginManifest = new LinkedHashMap<>();
        pluginManifest.put("name", "workhub-mcp");
        pluginManifest.put("version", "1.0.0");
        pluginManifest.put("description", "WorkHub 统一远程 MCP 壳插件（无密钥，自动 OAuth 2.1 登录与角色鉴权）");
        pluginManifest.put("author", Map.of("name", "WorkHub"));
        pluginManifest.put("mcpServers", "./.mcp.json");
        String pluginJson = toPrettyJson(pluginManifest);
        files.put("plugins/workhub-mcp/.zcode-plugin/plugin.json", pluginJson);
        files.put("plugins/workhub-mcp/.claude-plugin/plugin.json", pluginJson);

        Map<String, Object> serverDef = new LinkedHashMap<>();
        serverDef.put("type", "http");
        serverDef.put("url", endpoint);
        String mcpJson = toPrettyJson(Map.of("mcpServers", Map.of("workhub", serverDef)));
        files.put("plugins/workhub-mcp/.mcp.json", mcpJson);

        return files;
    }

    private String toCompactJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("序列化插件配置失败", ex);
        }
    }

    private String toPrettyJson(Object value) {
        try {
            return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("序列化插件配置失败", ex);
        }
    }

    private static String urlEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
