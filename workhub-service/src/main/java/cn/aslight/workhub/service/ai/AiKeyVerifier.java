package cn.aslight.workhub.service.ai;

import cn.aslight.workhub.dao.ai.AiProviderConfigMapper;
import cn.aslight.workhub.mcp.security.ServerFileContentMasker;
import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 验证一把 AI 密钥能不能在 AIServer 上使用（REQ-d3447596）：以接入配置的默认模型发一条 max_tokens=1 的最小请求，
 * 看上游状态码，也看返回内容里有没有错误——AIServer 会用 2xx 状态包着错误（2026-12-26 实测错误码 1210），只看状态码会把被拒的密钥判成可用。
 * 请求目标与数字员工轮次实际走的通道一致：
 * <ul>
 *   <li>API 通道：接入配置的 API 地址与协议；</li>
 *   <li>ZCode 通道：服务器 ZCode 个人配置里，默认模型所在供应商的 api-key 接入，与中继转发的目标相同；</li>
 *   <li>Codex 通道：接入配置的 API 地址与 Responses 协议，没有地址时无法验证。</li>
 * </ul>
 * 响应正文只用来取错误码与一句说明：去掉密钥、过掩码器、压成一行并截断，不保存其余内容；草稿密钥不落日志。
 */
@Component
public class AiKeyVerifier {
    private static final Logger log = LoggerFactory.getLogger(AiKeyVerifier.class);
    private static final int TIMEOUT_SECONDS = 30;
    private static final String PROTOCOL_RESPONSES = "OPENAI_RESPONSES";

    private final AiProviderConfigMapper providers;
    private final ObjectMapper json;

    public AiKeyVerifier(AiProviderConfigMapper providers, ObjectMapper json) {
        this.providers = providers;
        this.json = json;
    }

    /**
     * 验证结果：所用接入、模型、上游状态码与耗时。连接失败时 statusCode 为空。
     * upstreamError 是返回内容里的错误（错误码与一句说明，已脱敏截断）；状态码是 2xx 而内容是错误时它非空，验证按失败算。
     */
    public record Verification(Long providerConfigId, String providerName, String model, Integer statusCode, long durationMs,
                               String upstreamError) {
        public Verification(Long providerConfigId, String providerName, String model, Integer statusCode, long durationMs) {
            this(providerConfigId, providerName, model, statusCode, durationMs, null);
        }
        public boolean ok() { return statusCode != null && statusCode >= 200 && statusCode < 300 && upstreamError == null; }
    }

    /** 这些顶层 code 表示成功（部分网关把结果包在 code/msg/data 里）。 */
    private static final java.util.Set<String> SUCCESS_CODES = java.util.Set.of("0", "200", "success");

    /** 验证目标：AIServer 的基址、协议路由与模型。 */
    private record Endpoint(String url, String route, String model) { }

    /**
     * 用草稿密钥发一条最小请求。providerConfigId 为空时取第一个能直达 AIServer 的启用接入配置（按编号）；
     * 指定的接入配置不存在、已停用或没有可请求的地址时抛 IllegalArgumentException，由调用方换成固定文案。
     */
    public Verification verify(Long providerConfigId, String apiKey) {
        long startedAt = System.nanoTime();
        AiProviderConfigEntity provider;
        Endpoint endpoint;
        if (providerConfigId != null) {
            provider = providers.findById(providerConfigId);
            if (provider == null || !Boolean.TRUE.equals(provider.getEnabled())) {
                throw new IllegalArgumentException("AI 接入配置不存在或已停用");
            }
            endpoint = endpointOf(provider);
            if (endpoint == null) throw new IllegalArgumentException("该接入配置没有可请求的 AIServer 地址，无法验证密钥");
        } else {
            provider = null;
            endpoint = null;
            for (var candidate : providers.findAll().stream()
                    .filter(item -> Boolean.TRUE.equals(item.getEnabled()))
                    .sorted(Comparator.comparing(AiProviderConfigEntity::getId, Comparator.nullsLast(Comparator.naturalOrder())))
                    .toList()) {
                endpoint = endpointOf(candidate);
                if (endpoint != null) {
                    provider = candidate;
                    break;
                }
            }
            if (provider == null) throw new IllegalArgumentException("没有可用于验证密钥的接入配置");
        }
        Integer statusCode = null;
        String upstreamError = null;
        try {
            HttpResponse<String> response = AiHttpExecutor.send(request(endpoint, apiKey), provider, TIMEOUT_SECONDS);
            statusCode = response.statusCode();
            upstreamError = upstreamError(response.body(), apiKey);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (Exception unreachable) {
            log.warn("验证 AI 密钥时无法到达 AIServer. providerId={}, reasonType={}",
                    provider.getId(), unreachable.getClass().getSimpleName());
        }
        return new Verification(provider.getId(), provider.getProviderName(), endpoint.model(), statusCode,
                (System.nanoTime() - startedAt) / 1_000_000, upstreamError);
    }

    /**
     * 返回内容里的错误：Anthropic、OpenAI 风格在 error 对象里（code / type / message），智谱风格把 code 与 msg 放在顶层。
     * 只取错误码与一句说明：去掉密钥、过掩码器、压成一行并截断。正常补全或不是 JSON 时返回 null。
     */
    String upstreamError(String body, String apiKey) {
        if (body == null || body.isBlank()) return null;
        tools.jackson.databind.JsonNode root;
        try {
            root = json.readTree(body);
        } catch (RuntimeException notJson) {
            return null;
        }
        if (!root.isObject()) return null;
        String code = null;
        String message = null;
        var error = root.get("error");
        if (error != null && !error.isNull()) {
            if (error.isObject()) {
                code = text(error.get("code"));
                message = firstText(error.get("message"), error.get("msg"), error.get("type"));
            } else {
                message = error.asText();
            }
        } else if (root.get("code") != null && (root.get("msg") != null || root.get("message") != null)
                && !SUCCESS_CODES.contains(text(root.get("code")))) {
            code = text(root.get("code"));
            message = firstText(root.get("msg"), root.get("message"));
        }
        if (code == null && (message == null || message.isBlank())) return null;
        String detail = message == null ? "" : message;
        if (code != null) detail = detail.isBlank() ? "错误码 " + code : "错误码 " + code + "：" + detail;
        if (apiKey != null && !apiKey.isBlank()) detail = detail.replace(apiKey, "[REDACTED]");
        detail = new ServerFileContentMasker().mask(detail).replaceAll("\\s+", " ").trim();
        if (detail.length() > 160) detail = detail.substring(0, 160) + "…";
        return detail.isBlank() ? null : detail;
    }

    private static String text(tools.jackson.databind.JsonNode node) {
        return node == null || node.isNull() || node.isContainer() ? null : node.asText().trim();
    }

    private static String firstText(tools.jackson.databind.JsonNode... nodes) {
        for (var node : nodes) {
            String text = text(node);
            if (text != null && !text.isEmpty()) return text;
        }
        return null;
    }

    private HttpRequest request(Endpoint endpoint, String apiKey) throws IOException {
        // 目标与中继一致：供应商地址可能已经包含版本段，Messages 协议没有时补 /v1
        String url = endpoint.url() + ("/messages".equals(endpoint.route()) && !endpoint.url().endsWith("/v1") ? "/v1" : "")
                + endpoint.route();
        List<Map<String, String>> messages = List.of(Map.of("role", "user", "content", "ping"));
        Map<String, Object> body = "/responses".equals(endpoint.route())
                ? Map.of("model", endpoint.model(), "input", "ping", "max_output_tokens", 1)
                : Map.of("model", endpoint.model(), "messages", messages, "max_tokens", 1);
        var builder = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofSeconds(TIMEOUT_SECONDS))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json.writeValueAsString(body)));
        // 与中继相同：Messages 协议带 x-api-key 与版本头（原生适配器同时带 Bearer），其余只带 Bearer
        if ("/messages".equals(endpoint.route())) {
            builder.header("x-api-key", apiKey).header("anthropic-version", "2023-06-01");
        }
        builder.header("Authorization", "Bearer " + apiKey);
        return builder.build();
    }

    /** 接入配置对应的验证目标；读不出地址时为空。 */
    private Endpoint endpointOf(AiProviderConfigEntity provider) {
        String model = provider.getDefaultModel() == null ? "" : provider.getDefaultModel().trim();
        if (model.isEmpty()) return null;
        if ("API".equalsIgnoreCase(nullToEmpty(provider.getChannelType()).trim())) {
            String route = PROTOCOL_RESPONSES.equals(nullToEmpty(provider.getApiProtocol()).trim().toUpperCase(Locale.ROOT))
                    ? "/responses" : "/chat/completions";
            return endpoint(provider.getApiBaseUrl(), route, model);
        }
        if (AiCliType.is(provider, "ZCODE")) return zcodeEndpoint(provider);
        if (AiCliType.is(provider, "CODEX")) return endpoint(provider.getApiBaseUrl(), "/responses", model);
        return null;
    }

    /** ZCode 通道：本机 ZCode 个人配置里，默认模型所在供应商的 api-key 接入。只读，不改写任何配置。 */
    private Endpoint zcodeEndpoint(AiProviderConfigEntity provider) {
        try {
            Path configured = personalConfig(provider);
            if (configured == null || !Files.isRegularFile(configured, LinkOption.NOFOLLOW_LINKS)
                    || Files.size(configured) > 2_000_000) return null;
            var personal = json.readTree(Files.readAllBytes(configured));
            var selection = AiCliType.selection(provider.getDefaultModel(), provider.getDefaultReasoningLevel(), personal);
            String providerId = String.valueOf(selection.get("providerId"));
            String modelId = String.valueOf(selection.get("modelId"));
            for (var rule : personal.path("config").path("providerConfigRules").path("providerRules")) {
                if (!providerId.equals(rule.path("providerId").asText())) continue;
                var config = rule.path("config");
                if (!"api-key".equals(config.path("access").path("type").asText())) return null;
                String route = switch (config.path("api").path("type").asText()) {
                    case "openai-chat-completions" -> "/chat/completions";
                    case "openai-responses" -> "/responses";
                    case "anthropic-messages" -> "/messages";
                    default -> null;
                };
                return route == null ? null : endpoint(config.path("api").path("baseUrl").asText(), route, modelId);
            }
        } catch (RuntimeException | IOException ex) {
            return null;
        }
        return null;
    }

    /** 与 ZCode 客户端相同的个人配置位置：接入配置指定，或运行账号的 ~/.zcode/v2/provider_config.json。 */
    private static Path personalConfig(AiProviderConfigEntity provider) {
        String configured = provider.getCliPersonalConfigPath();
        if (configured != null && !configured.isBlank()) {
            Path path = Path.of(configured.trim());
            return path.isAbsolute() ? path : null;
        }
        return Path.of(System.getProperty("user.home"), ".zcode", "v2", "provider_config.json");
    }

    /** 与中继的出口校验一致：https，或本机回环的 http；不带账号、查询串与片段。 */
    private static Endpoint endpoint(String baseUrl, String route, String model) {
        if (baseUrl == null || baseUrl.isBlank()) return null;
        String url = baseUrl.trim().replaceAll("/+$", "");
        URI uri = URI.create(url);
        boolean loopback = "http".equalsIgnoreCase(uri.getScheme()) && "127.0.0.1".equals(uri.getHost());
        if (uri.getHost() == null || uri.getUserInfo() != null || uri.getRawQuery() != null || uri.getFragment() != null
                || !"https".equalsIgnoreCase(uri.getScheme()) && !loopback) {
            return null;
        }
        return new Endpoint(url, route, model);
    }

    private static String nullToEmpty(String value) { return value == null ? "" : value; }
}
