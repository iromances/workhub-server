package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.model.mcp.McpCallerContext;
import cn.aslight.workhub.service.ai.AiGatewayClient;
import cn.aslight.workhub.service.ai.AiGatewayRequest;
import cn.aslight.workhub.service.ai.AiGatewayResult;
import cn.aslight.workhub.service.ai.AiUseCaseDefinitions;
import cn.aslight.workhub.service.project.BusinessLineNames;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * 可配置的独立 AI 风险审查服务（复用 WorkHub 内置 AI 网关场景 mcp.risk.review，不依赖外部发起调用的 AI）。
 */
@Service
public class McpAiRiskReviewer {

    private static final Logger log = LoggerFactory.getLogger(McpAiRiskReviewer.class);
    private static final Set<String> VALID_ACTIONS = Set.of("ALLOW", "REQUIRE_APPROVAL", "DENY");
    private static final Set<String> VALID_LEVELS = Set.of("LOW", "MEDIUM", "HIGH", "CRITICAL");

    private final AiGatewayClient aiGatewayClient;
    private final McpGovernanceConfigService governanceConfigService;
    private final ObjectMapper objectMapper;
    /** 业务线写给人看的文字（名称（编码））；单元测试里不接，不接时只写编码。 */
    private BusinessLineNames businessLineNames = BusinessLineNames.none();

    @Autowired(required = false)
    void setBusinessLineNames(BusinessLineNames businessLineNames) {
        this.businessLineNames = businessLineNames;
    }

    @Autowired
    public McpAiRiskReviewer(@Autowired(required = false) AiGatewayClient aiGatewayClient,
                             McpGovernanceConfigService governanceConfigService) {
        this.aiGatewayClient = aiGatewayClient;
        this.governanceConfigService = governanceConfigService;
        this.objectMapper = new ObjectMapper();
    }

    public ReviewOutcome review(McpCallerContext caller,
                                String toolName,
                                String capabilityGroup,
                                String businessLineCode,
                                String environmentCode,
                                String argumentsJson) {
        var config = governanceConfigService.getEntity();
        String fallback = StringUtils.hasText(config.getAiRiskReviewFallback())
                ? config.getAiRiskReviewFallback().trim().toUpperCase(Locale.ROOT)
                : "REQUIRE_APPROVAL";
        int timeoutSeconds = config.getAiRiskReviewTimeoutSeconds() == null ? 15 : config.getAiRiskReviewTimeoutSeconds();

        if (aiGatewayClient == null || !safeIsConfigured()) {
            return fallbackOutcome(fallback, "AI 风险审查已启用，但场景 mcp.risk.review 尚未在「AI 配置」中绑定可用模型");
        }

        Map<String, Object> variables = new LinkedHashMap<>();
        variables.put("callerName", caller == null ? "unknown" : caller.userName());
        variables.put("clientName", caller == null ? "unknown" : caller.clientName());
        variables.put("clientTier", caller == null ? "INTERNAL_CLIENT" : caller.clientTier().name());
        variables.put("toolName", toolName);
        variables.put("capabilityGroup", capabilityGroup == null ? "" : capabilityGroup);
        variables.put("businessLine", businessLineCode == null ? "未指定" : businessLineNames.label(businessLineCode));
        variables.put("environment", environmentCode == null ? "未指定" : environmentCode);
        variables.put("argumentsJson", truncate(argumentsJson, 4000));
        variables.put("customPolicy", StringUtils.hasText(config.getAiRiskReviewPolicy())
                ? config.getAiRiskReviewPolicy() : "按默认企业数据安全标准审查");

        AiGatewayRequest request = AiGatewayRequest.withVariables(
                AiUseCaseDefinitions.MCP_RISK_REVIEW,
                variables,
                null,
                List.of(),
                List.of(),
                null
        );

        try {
            CompletableFuture<AiGatewayResult> future = CompletableFuture.supplyAsync(() -> aiGatewayClient.execute(request));
            AiGatewayResult result = future.get(timeoutSeconds, TimeUnit.SECONDS);
            if (result == null || !result.succeeded() || !StringUtils.hasText(result.output())) {
                String msg = result == null ? "空响应" : result.failureSummary();
                return fallbackOutcome(fallback, "AI 风险审查调用失败（" + msg + "）");
            }
            return parseModelOutput(result.output(), fallback);
        } catch (Exception ex) {
            log.warn("MCP AI 风险审查异常或超时，按降级策略 {} 处理: {}", fallback, ex.getMessage());
            return fallbackOutcome(fallback, "AI 风险审查超时或异常（" + ex.getClass().getSimpleName() + "）");
        }
    }

    private ReviewOutcome parseModelOutput(String rawOutput, String fallback) {
        String candidate = extractJsonObject(rawOutput);
        if (candidate == null) {
            return fallbackOutcome(fallback, "AI 风险审查未返回标准 JSON 结论");
        }
        try {
            JsonNode node = objectMapper.readTree(candidate);
            String action = textUpper(node, "action");
            String riskLevel = textUpper(node, "riskLevel");
            String reason = node.path("reason").asText("").trim();
            if (!VALID_ACTIONS.contains(action)) {
                return fallbackOutcome(fallback, "AI 风险审查返回了未识别的动作: " + action);
            }
            if (!VALID_LEVELS.contains(riskLevel)) {
                riskLevel = switch (action) {
                    case "DENY" -> "CRITICAL";
                    case "REQUIRE_APPROVAL" -> "HIGH";
                    default -> "LOW";
                };
            }
            if (reason.isEmpty()) {
                reason = "AI 风险审查判定为 " + riskLevel;
            }
            return new ReviewOutcome(action, riskLevel, reason);
        } catch (Exception ex) {
            return fallbackOutcome(fallback, "AI 风险审查结果解析失败");
        }
    }

    private ReviewOutcome fallbackOutcome(String fallback, String detail) {
        String action = VALID_ACTIONS.contains(fallback) ? fallback : "REQUIRE_APPROVAL";
        String level = "DENY".equals(action) ? "HIGH" : ("ALLOW".equals(action) ? "LOW" : "HIGH");
        return new ReviewOutcome(action, level, detail + "，已按降级策略处理（" + action + "）");
    }

    private boolean safeIsConfigured() {
        try {
            return aiGatewayClient.isConfigured(AiUseCaseDefinitions.MCP_RISK_REVIEW);
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String extractJsonObject(String raw) {
        if (raw == null) {
            return null;
        }
        int start = raw.indexOf('{');
        int end = raw.lastIndexOf('}');
        if (start < 0 || end <= start) {
            return null;
        }
        return raw.substring(start, end + 1);
    }

    private static String textUpper(JsonNode node, String field) {
        String text = node.path(field).asText("");
        return text == null ? "" : text.trim().toUpperCase(Locale.ROOT);
    }

    private static String truncate(String text, int maxLen) {
        if (text == null || text.length() <= maxLen) {
            return text == null ? "{}" : text;
        }
        return text.substring(0, maxLen) + "...(truncated)";
    }

    public record ReviewOutcome(
            String action,
            String riskLevel,
            String reason
    ) {
    }
}
