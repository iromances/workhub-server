package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.mcp.security.SensitiveDataMasker;
import cn.aslight.workhub.mcp.security.ServerFileContentMasker;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 外部 AI 强制脱敏管道。
 *
 * <p>职责：
 * 1. 递归剥离/掩蔽所有明文凭据字段（如业务线登录密码 {@code loginPassword}、API Key、私钥、Token），
 *    仅调用方按路径明确放行的字段原样输出；
 * 2. 对全部文本输出执行手机号、身份证、银行卡、邮箱、密钥片段脱敏；
 * 3. 应用管理员在后台配置的额外自定义脱敏正则。</p>
 */
@Component
public class McpExternalOutputMasker {

    private static final Pattern BANK_CARD_PATTERN = Pattern.compile("(?<!\\d)(62\\d{14,17}|[345]\\d{15})(?!\\d)");
    /**
     * 裸 JWT：头、载荷两段 base64url 都以 eyJ 开头，后面是签名段，JWE 还有更多段。登录接口的回显和构建日志里常见，
     * 前面的凭据规则只认键名或 Bearer 前缀，认不出单独一行的令牌。
     */
    private static final Pattern JWT_PATTERN = Pattern.compile(
            "(?<![A-Za-z0-9_-])eyJ[A-Za-z0-9_-]{8,}\\.eyJ[A-Za-z0-9_-]{8,}(?:\\.[A-Za-z0-9_-]{8,}){1,4}");
    private static final Set<String> SECRET_KEY_KEYWORDS = Set.of(
            "password", "passwd", "pwd", "secret", "apikey", "api_key", "accesskey", "access_key",
            "privatekey", "private_key", "accesstoken", "access_token", "refreshtoken", "refresh_token",
            "loginpassword", "login_password", "credential", "authorization", "webhook"
    );
    private static final Set<String> NON_SECRET_SUFFIXES = Set.of(
            "configured", "enabled", "status", "type", "count", "hint"
    );

    private final McpGovernanceConfigService governanceConfigService;
    private final SensitiveDataMasker sensitiveDataMasker;
    private final ServerFileContentMasker fileContentMasker;
    private final ObjectMapper objectMapper;

    @Autowired
    public McpExternalOutputMasker(McpGovernanceConfigService governanceConfigService) {
        this.governanceConfigService = governanceConfigService;
        this.sensitiveDataMasker = new SensitiveDataMasker();
        this.fileContentMasker = new ServerFileContentMasker();
        this.objectMapper = new ObjectMapper();
    }

    /**
     * 对外部 AI 返回的结果文本执行强制脱敏（无论结果是 JSON 还是纯文本）。
     */
    public String maskExternalResult(String rawText) {
        return maskExternalResult(rawText, Set.of());
    }

    /**
     * 同 {@link #maskExternalResult(String)}，并按 JSON 路径原样放行调用方明确解禁的字段（如非生产环境的登录凭据）。
     * 路径之外的同名字段照旧屏蔽；纯文本结果不支持放行。
     */
    public String maskExternalResult(String rawText, Set<String> releasedPaths) {
        if (rawText == null || rawText.isBlank()) {
            return rawText;
        }
        boolean forceMask = governanceConfigService == null
                || governanceConfigService.getEntity().getForceMaskExternal() == null
                || governanceConfigService.getEntity().getForceMaskExternal();
        List<String> extraPatterns = governanceConfigService == null
                ? List.of()
                : governanceConfigService.extraMaskPatterns();

        // 即使强制脱敏开关关闭，凭据字段也必须屏蔽，只放行调用方按路径明确解禁的字段
        String trimmed = rawText.trim();
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            try {
                JsonNode root = objectMapper.readTree(trimmed);
                JsonNode sanitized = sanitizeJsonNode(root, forceMask, extraPatterns, "", releasedPaths);
                return objectMapper.writerWithDefaultPrettyPrinter().writeValueAsString(sanitized);
            } catch (Exception ignored) {
                // 非合法 JSON，走纯文本脱敏
            }
        }
        return maskPlainText(rawText, forceMask, extraPatterns);
    }

    /**
     * 不看强制脱敏开关的纯文本脱敏（REQ-f28567e3）：凭据片段、手机号、身份证、银行卡、邮箱和管理员配置的额外规则始终生效，
     * {@code forceMaskExternal} 关闭也一样。只按纯文本处理，不解析 JSON、不按字段名屏蔽，原文的换行与排版保持不变。
     * 供交回接入平台结果这类无论开关如何都必须脱敏的场合使用。
     */
    public String maskTextAlways(String input) {
        if (input == null || input.isEmpty()) {
            return input;
        }
        List<String> extraPatterns = governanceConfigService == null ? List.of() : governanceConfigService.extraMaskPatterns();
        return maskPlainText(input, true, extraPatterns);
    }

    /** 附件使用完整字段脱敏后再分页，避免跨页拆开敏感串。原件分块和校验值在此之后填入。 */
    ObjectNode maskAttachmentFields(ObjectNode fields) {
        List<String> patterns = governanceConfigService == null ? List.of() : governanceConfigService.extraMaskPatterns();
        return (ObjectNode) sanitizeJsonNode(fields, true, patterns, "", Set.of());
    }

    private JsonNode sanitizeJsonNode(JsonNode node, boolean forceMask, List<String> extraPatterns, String path,
                                      Set<String> releasedPaths) {
        if (node == null || node.isNull()) {
            return node;
        }
        if (node.isObject()) {
            ObjectNode copy = objectMapper.createObjectNode();
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                String key = entry.getKey();
                JsonNode value = entry.getValue();
                String childPath = path + "/" + key.replace("~", "~0").replace("/", "~1");
                if (releasedPaths.contains(childPath)) {
                    // 调用方明确放行的字段原样输出，不做字段屏蔽与文本脱敏
                    copy.set(key, value);
                    continue;
                }
                if (isSecretFieldName(key)) {
                    // 外部 AI 屏蔽明文密码/密钥字段，保留存在性语义
                    if (!value.isNull() && !value.asText("").isBlank()) {
                        copy.put(key, "[REDACTED]");
                    } else {
                        copy.set(key, value);
                    }
                    continue;
                }
                if (forceMask && value.isTextual()) {
                    String masked = sanitizeNestedJson(value.asText(), childPath, forceMask, extraPatterns, releasedPaths);
                    if (masked == null) {
                        Object columnMasked = sensitiveDataMasker.mask(key, key, value.asText());
                        masked = maskPlainText(String.valueOf(columnMasked), true, extraPatterns);
                    }
                    copy.put(key, masked);
                } else {
                    copy.set(key, sanitizeJsonNode(value, forceMask, extraPatterns, childPath, releasedPaths));
                }
            }
            return copy;
        }
        if (node.isArray()) {
            ArrayNode copy = objectMapper.createArrayNode();
            int index = 0;
            for (JsonNode item : node) {
                copy.add(sanitizeJsonNode(item, forceMask, extraPatterns, path + "/" + index++, releasedPaths));
            }
            return copy;
        }
        if (node.isTextual() && forceMask) {
            return TextNode.valueOf(maskPlainText(node.asText(), true, extraPatterns));
        }
        return node;
    }

    /** 值是 JSON 字符串且放行路径落在其中时（如审批回查的 result），按结构脱敏后重新序列化；其余返回 null 走文本脱敏。 */
    private String sanitizeNestedJson(String text, String path, boolean forceMask, List<String> extraPatterns,
                                      Set<String> releasedPaths) {
        String trimmed = text.trim();
        if (!(trimmed.startsWith("{") || trimmed.startsWith("["))) {
            return null;
        }
        String nestedPrefix = path + "/";
        if (releasedPaths.stream().noneMatch(released -> released.startsWith(nestedPrefix))) {
            return null;
        }
        try {
            JsonNode sanitized = sanitizeJsonNode(objectMapper.readTree(trimmed), forceMask, extraPatterns, path, releasedPaths);
            return objectMapper.writeValueAsString(sanitized);
        } catch (Exception ignored) {
            // 非合法 JSON，走纯文本脱敏
            return null;
        }
    }

    private String maskPlainText(String input, boolean forceMask, List<String> extraPatterns) {
        if (input == null || input.isEmpty()) {
            return input;
        }
        String result = fileContentMasker.mask(input);
        // 和凭据一样不看强制脱敏开关：日志里单独一行的 JWT 没有键名，也没有 Bearer 前缀
        result = JWT_PATTERN.matcher(result).replaceAll("[REDACTED JWT]");
        if (!forceMask) {
            return result;
        }
        result = sensitiveDataMasker.maskText(result);
        result = maskBankCards(result);
        if (extraPatterns != null) {
            for (String regex : extraPatterns) {
                try {
                    result = Pattern.compile(regex).matcher(result).replaceAll("[MASKED]");
                } catch (Exception ignored) {
                    // 忽略异常正则
                }
            }
        }
        return result;
    }

    private String maskBankCards(String input) {
        Matcher matcher = BANK_CARD_PATTERN.matcher(input);
        StringBuffer sb = new StringBuffer();
        while (matcher.find()) {
            String card = matcher.group(1);
            String masked = "*".repeat(Math.max(4, card.length() - 4)) + card.substring(card.length() - 4);
            matcher.appendReplacement(sb, Matcher.quoteReplacement(masked));
        }
        matcher.appendTail(sb);
        return sb.toString();
    }

    private boolean isSecretFieldName(String fieldName) {
        if (fieldName == null || fieldName.isBlank()) {
            return false;
        }
        String normalized = fieldName.replaceAll("([a-z0-9])([A-Z])", "$1_$2")
                .toLowerCase(Locale.ROOT);
        for (String suffix : NON_SECRET_SUFFIXES) {
            if (normalized.endsWith("_" + suffix) || normalized.endsWith(suffix)) {
                return false;
            }
        }
        String compact = normalized.replace("_", "");
        for (String keyword : SECRET_KEY_KEYWORDS) {
            if (normalized.contains(keyword) || compact.contains(keyword.replace("_", ""))) {
                return true;
            }
        }
        return false;
    }
}
