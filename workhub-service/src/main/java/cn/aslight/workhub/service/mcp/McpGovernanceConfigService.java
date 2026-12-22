package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.dao.mcp.McpGovernanceMapper;
import cn.aslight.workhub.model.mcp.McpGovernanceConfigEntity;
import cn.aslight.workhub.model.mcp.McpGovernanceConfigResponse;
import cn.aslight.workhub.model.mcp.McpGovernanceConfigUpdateRequest;
import cn.aslight.workhub.service.ai.AiGatewayClient;
import cn.aslight.workhub.service.ai.AiUseCaseDefinitions;
import cn.aslight.workhub.service.system.SystemAuditService;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * MCP 全局开放治理、放行清单、脱敏与风控开关配置服务。
 */
@Service
public class McpGovernanceConfigService {

    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};
    private static final Set<String> VALID_FALLBACKS = Set.of("REQUIRE_APPROVAL", "DENY", "ALLOW");
    private static final Set<String> VALID_APPROVAL_MODES = Set.of("SELF_CONFIRM", "ROLE_APPROVER");

    private final McpGovernanceMapper governanceMapper;
    private final AiGatewayClient aiGatewayClient;
    private final List<McpIdentityProvider> identityProviders;
    private final List<McpApprovalNotifier> approvalNotifiers;
    private final SystemAuditService auditService;
    private final ObjectMapper objectMapper;
    private final String fallbackPublicBaseUrl;

    private volatile McpGovernanceConfigEntity cached;

    @Autowired
    public McpGovernanceConfigService(McpGovernanceMapper governanceMapper,
                                      @Autowired(required = false) AiGatewayClient aiGatewayClient,
                                      List<McpIdentityProvider> identityProviders,
                                      List<McpApprovalNotifier> approvalNotifiers,
                                      @Autowired(required = false) SystemAuditService auditService,
                                      @Value("${workhub.mcp.public-base-url:}") String fallbackPublicBaseUrl) {
        this.governanceMapper = governanceMapper;
        this.aiGatewayClient = aiGatewayClient;
        this.identityProviders = identityProviders == null ? List.of() : List.copyOf(identityProviders);
        this.approvalNotifiers = approvalNotifiers == null ? List.of() : List.copyOf(approvalNotifiers);
        this.auditService = auditService;
        this.fallbackPublicBaseUrl = trimToNull(fallbackPublicBaseUrl);
        this.objectMapper = new ObjectMapper();
    }

    public McpGovernanceConfigEntity getEntity() {
        McpGovernanceConfigEntity snapshot = cached;
        if (snapshot != null) {
            return snapshot;
        }
        McpGovernanceConfigEntity found = governanceMapper.findSingleton();
        if (found == null) {
            found = defaultEntity();
        }
        cached = found;
        return found;
    }

    public void evictCache() {
        cached = null;
    }

    public McpGovernanceConfigResponse getResponse() {
        return toResponse(getEntity());
    }

    @Transactional
    public McpGovernanceConfigResponse update(McpGovernanceConfigUpdateRequest request, String operator, String ip) {
        if (request == null) {
            throw new IllegalArgumentException("治理配置请求不能为空");
        }
        McpGovernanceConfigEntity existing = governanceMapper.findSingleton();
        boolean isInsert = existing == null;
        McpGovernanceConfigEntity entity = isInsert ? defaultEntity() : existing;

        if (request.externalMcpEnabled() != null) {
            entity.setExternalMcpEnabled(request.externalMcpEnabled());
        }
        if (request.externalWriteEnabled() != null) {
            entity.setExternalWriteEnabled(request.externalWriteEnabled());
        }
        if (request.patEnabled() != null) {
            entity.setPatEnabled(request.patEnabled());
        }
        if (StringUtils.hasText(request.identityProvider())) {
            String providerCode = request.identityProvider().trim().toUpperCase();
            McpIdentityProvider provider = identityProviders.stream()
                    .filter(item -> providerCode.equalsIgnoreCase(item.providerCode()))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("不支持的身份认证源: " + providerCode));
            if (!provider.enabled()) {
                throw new IllegalArgumentException(provider.displayName() + " 尚未启用，暂无法切换");
            }
            entity.setIdentityProvider(provider.providerCode());
        }
        if (StringUtils.hasText(request.approvalChannel())) {
            String channelCode = request.approvalChannel().trim().toUpperCase();
            McpApprovalNotifier notifier = approvalNotifiers.stream()
                    .filter(item -> channelCode.equalsIgnoreCase(item.channelCode()))
                    .findFirst()
                    .orElseThrow(() -> new IllegalArgumentException("不支持的二次授权通知通道: " + channelCode));
            if (!notifier.enabled()) {
                throw new IllegalArgumentException(notifier.displayName() + " 尚未启用，暂无法切换");
            }
            entity.setApprovalChannel(notifier.channelCode());
        }
        if (request.publicBaseUrl() != null) {
            String normalized = trimToNull(request.publicBaseUrl());
            if (normalized != null && !normalized.startsWith("http://") && !normalized.startsWith("https://")) {
                throw new IllegalArgumentException("对外访问地址必须以 http:// 或 https:// 开头");
            }
            entity.setPublicBaseUrl(normalized == null ? null : normalized.replaceAll("/+$", ""));
        }
        if (request.externalAllowedTools() != null) {
            entity.setExternalAllowedToolsJson(writeStringList(normalizeList(request.externalAllowedTools())));
        }
        if (request.cloudAiAllowedTools() != null) {
            entity.setCloudAiAllowedToolsJson(writeStringList(normalizeList(request.cloudAiAllowedTools())));
        }
        if (request.forceMaskExternal() != null) {
            entity.setForceMaskExternal(request.forceMaskExternal());
        }
        if (request.extraMaskPatterns() != null) {
            List<String> patterns = normalizeList(request.extraMaskPatterns());
            validateRegexList(patterns);
            entity.setExtraMaskPatternsJson(writeStringList(patterns));
        }
        if (request.aiRiskReviewEnabled() != null) {
            entity.setAiRiskReviewEnabled(request.aiRiskReviewEnabled());
        }
        if (request.aiRiskReviewTimeoutSeconds() != null) {
            int timeout = request.aiRiskReviewTimeoutSeconds();
            if (timeout < 3 || timeout > 60) {
                throw new IllegalArgumentException("AI 风险审查超时需在 3 到 60 秒之间");
            }
            entity.setAiRiskReviewTimeoutSeconds(timeout);
        }
        if (StringUtils.hasText(request.aiRiskReviewFallback())) {
            String fallback = request.aiRiskReviewFallback().trim().toUpperCase();
            if (!VALID_FALLBACKS.contains(fallback)) {
                throw new IllegalArgumentException("无效的 AI 风控降级策略: " + fallback);
            }
            entity.setAiRiskReviewFallback(fallback);
        }
        if (request.aiRiskReviewPolicy() != null) {
            entity.setAiRiskReviewPolicy(request.aiRiskReviewPolicy().trim());
        }
        if (request.approvalWaitSeconds() != null) {
            int wait = request.approvalWaitSeconds();
            if (wait < 0 || wait > 60) {
                throw new IllegalArgumentException("审批短等待秒数需在 0 到 60 之间");
            }
            entity.setApprovalWaitSeconds(wait);
        }
        if (request.approvalTtlSeconds() != null) {
            int ttl = request.approvalTtlSeconds();
            if (ttl < 30 || ttl > 3600) {
                throw new IllegalArgumentException("审批单有效期需在 30 到 3600 秒之间");
            }
            entity.setApprovalTtlSeconds(ttl);
        }
        if (StringUtils.hasText(request.approvalMode())) {
            String mode = request.approvalMode().trim().toUpperCase();
            if (!VALID_APPROVAL_MODES.contains(mode)) {
                throw new IllegalArgumentException("无效的审批模式: " + mode);
            }
            entity.setApprovalMode(mode);
        }
        if (request.approverRoleCodes() != null) {
            entity.setApproverRoleCodesJson(writeStringList(normalizeList(request.approverRoleCodes())));
        }
        entity.setUpdatedBy(operator);

        if (isInsert) {
            governanceMapper.insertSingleton(entity);
        } else {
            governanceMapper.updateSingleton(entity);
        }
        evictCache();
        if (auditService != null) {
            auditService.operation(operator, "ops:mcp-governance:manage", "UPDATE", "MCP_GOVERNANCE_CONFIG", "1",
                    null, "更新 MCP 开放治理与风控配置", "SUCCESS", null, ip);
        }
        return toResponse(getEntity());
    }

    /**
     * 解析当前对外基地址（支持内网 IP:端口 与未来切换公网 HTTPS 域名，零代码改动）。
     */
    public String resolveBaseUrl(HttpServletRequest request) {
        String configured = trimToNull(getEntity().getPublicBaseUrl());
        if (configured != null) {
            return configured.replaceAll("/+$", "");
        }
        if (fallbackPublicBaseUrl != null) {
            return fallbackPublicBaseUrl.replaceAll("/+$", "");
        }
        if (request == null) {
            return "http://127.0.0.1:8080";
        }
        String forwardedProto = firstHeaderValue(request.getHeader("X-Forwarded-Proto"));
        String forwardedHost = firstHeaderValue(request.getHeader("X-Forwarded-Host"));
        String scheme = StringUtils.hasText(forwardedProto) ? forwardedProto : request.getScheme();
        if (StringUtils.hasText(forwardedHost)) {
            return (scheme + "://" + forwardedHost).replaceAll("/+$", "");
        }
        String host = request.getServerName();
        int port = request.getServerPort();
        boolean defaultPort = ("http".equalsIgnoreCase(scheme) && port == 80)
                || ("https".equalsIgnoreCase(scheme) && port == 443)
                || port <= 0;
        return defaultPort ? scheme + "://" + host : scheme + "://" + host + ":" + port;
    }

    public List<String> externalAllowedTools() {
        return readStringList(getEntity().getExternalAllowedToolsJson());
    }

    public List<String> cloudAiAllowedTools() {
        return readStringList(getEntity().getCloudAiAllowedToolsJson());
    }

    public List<String> extraMaskPatterns() {
        return readStringList(getEntity().getExtraMaskPatternsJson());
    }

    /** 员工查询的强制规则不可因配置损坏而静默清空。 */
    List<String> employeeMaskPatterns() {
        String json = getEntity().getExtraMaskPatternsJson();
        if (!StringUtils.hasText(json)) return List.of();
        try {
            var array = objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(json);
            if (!array.isArray()) throw new IllegalArgumentException();
            List<String> patterns = new ArrayList<>();
            for (var item : array) {
                if (!item.isTextual() || item.textValue().isBlank()) throw new IllegalArgumentException();
                patterns.add(item.textValue());
            }
            return List.copyOf(patterns);
        } catch (Exception ex) {
            throw new IllegalStateException("员工脱敏规则不可用");
        }
    }

    public List<String> approverRoleCodes() {
        List<String> list = readStringList(getEntity().getApproverRoleCodesJson());
        return list.isEmpty() ? List.of("SUPER_ADMIN") : list;
    }

    public McpIdentityProvider activeIdentityProvider() {
        String code = getEntity().getIdentityProvider();
        return identityProviders.stream()
                .filter(p -> p.providerCode().equalsIgnoreCase(code) && p.enabled())
                .findFirst()
                .orElseGet(() -> identityProviders.stream()
                        .filter(McpIdentityProvider::enabled)
                        .findFirst()
                        .orElseThrow(() -> new IllegalStateException("未配置可用的 MCP 登录身份源")));
    }

    public McpApprovalNotifier activeApprovalNotifier() {
        String code = getEntity().getApprovalChannel();
        return approvalNotifiers.stream()
                .filter(n -> n.channelCode().equalsIgnoreCase(code) && n.enabled())
                .findFirst()
                .orElseGet(() -> approvalNotifiers.stream()
                        .filter(McpApprovalNotifier::enabled)
                        .findFirst()
                        .orElseThrow(() -> new IllegalStateException("未配置可用的 MCP 二次授权通知通道")));
    }

    private McpGovernanceConfigResponse toResponse(McpGovernanceConfigEntity entity) {
        boolean aiConfigured = aiGatewayClient != null && safeIsConfigured();
        return new McpGovernanceConfigResponse(
                Boolean.TRUE.equals(entity.getExternalMcpEnabled()),
                Boolean.TRUE.equals(entity.getExternalWriteEnabled()),
                Boolean.TRUE.equals(entity.getPatEnabled()),
                defaultIfBlank(entity.getIdentityProvider(), WorkhubPasswordIdentityProvider.CODE),
                identityProviders.stream().map(p -> p.providerCode() + (p.enabled() ? "" : ":RESERVED")).toList(),
                defaultIfBlank(entity.getApprovalChannel(), WorkhubWebApprovalNotifier.CODE),
                approvalNotifiers.stream().map(n -> n.channelCode() + (n.enabled() ? "" : ":RESERVED")).toList(),
                trimToNull(entity.getPublicBaseUrl()) != null ? entity.getPublicBaseUrl() : fallbackPublicBaseUrl,
                readStringList(entity.getExternalAllowedToolsJson()),
                readStringList(entity.getCloudAiAllowedToolsJson()),
                entity.getForceMaskExternal() == null || entity.getForceMaskExternal(),
                readStringList(entity.getExtraMaskPatternsJson()),
                Boolean.TRUE.equals(entity.getAiRiskReviewEnabled()),
                entity.getAiRiskReviewTimeoutSeconds() == null ? 15 : entity.getAiRiskReviewTimeoutSeconds(),
                defaultIfBlank(entity.getAiRiskReviewFallback(), "REQUIRE_APPROVAL"),
                entity.getAiRiskReviewPolicy(),
                aiConfigured,
                entity.getApprovalWaitSeconds() == null ? 30 : entity.getApprovalWaitSeconds(),
                entity.getApprovalTtlSeconds() == null ? 300 : entity.getApprovalTtlSeconds(),
                defaultIfBlank(entity.getApprovalMode(), "SELF_CONFIRM"),
                approverRoleCodes(),
                entity.getUpdatedBy(),
                entity.getUpdatedAt()
        );
    }

    private boolean safeIsConfigured() {
        try {
            return aiGatewayClient.isConfigured(AiUseCaseDefinitions.MCP_RISK_REVIEW);
        } catch (Exception ignored) {
            return false;
        }
    }

    private McpGovernanceConfigEntity defaultEntity() {
        McpGovernanceConfigEntity entity = new McpGovernanceConfigEntity();
        entity.setId(1L);
        entity.setExternalMcpEnabled(false);
        entity.setExternalWriteEnabled(false);
        entity.setPatEnabled(false);
        entity.setIdentityProvider(WorkhubPasswordIdentityProvider.CODE);
        entity.setApprovalChannel(WorkhubWebApprovalNotifier.CODE);
        entity.setPublicBaseUrl(fallbackPublicBaseUrl);
        entity.setForceMaskExternal(true);
        entity.setAiRiskReviewEnabled(false);
        entity.setAiRiskReviewTimeoutSeconds(15);
        entity.setAiRiskReviewFallback("REQUIRE_APPROVAL");
        entity.setApprovalWaitSeconds(30);
        entity.setApprovalTtlSeconds(300);
        entity.setApprovalMode("SELF_CONFIRM");
        entity.setApproverRoleCodesJson("[\"SUPER_ADMIN\",\"OPS_ADMIN\"]");
        return entity;
    }

    private void validateRegexList(List<String> patterns) {
        for (String pattern : patterns) {
            try {
                Pattern.compile(pattern);
            } catch (PatternSyntaxException ex) {
                throw new IllegalArgumentException("自定义脱敏正则不合法 [" + pattern + "]: " + ex.getDescription());
            }
        }
    }

    private List<String> readStringList(String json) {
        if (!StringUtils.hasText(json)) {
            return List.of();
        }
        try {
            List<String> list = objectMapper.readValue(json, STRING_LIST_TYPE);
            return normalizeList(list);
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private String writeStringList(List<String> values) {
        try {
            return objectMapper.writeValueAsString(values == null ? List.of() : values);
        } catch (Exception ex) {
            throw new IllegalStateException("序列化配置列表失败", ex);
        }
    }

    private List<String> normalizeList(List<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        Set<String> set = new LinkedHashSet<>();
        for (String item : values) {
            if (StringUtils.hasText(item)) {
                set.add(item.trim());
            }
        }
        return new ArrayList<>(set);
    }

    private static String firstHeaderValue(String header) {
        if (!StringUtils.hasText(header)) {
            return null;
        }
        return header.split(",")[0].trim();
    }

    private static String trimToNull(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String defaultIfBlank(String value, String fallback) {
        return StringUtils.hasText(value) ? value.trim() : fallback;
    }
}
