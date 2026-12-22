package cn.aslight.workhub.mcp.security;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import static cn.aslight.workhub.mcp.security.AgentSensitiveFields.*;
import static cn.aslight.workhub.mcp.security.SensitiveDataMasker.SensitiveType;
import static cn.aslight.workhub.mcp.security.SensitiveDataMasker.SensitiveType.*;

/**
 * 数据库单元格的强制保护。源列和标签独立判断，额外规则没有豁免路径。
 * JSON 只保留可识别的诊断值和打码后的个人字段。自由备注不尝试靠正则还原语义。
 */
public final class AgentQueryMasker {
    public static final String HIDDEN = "[已隐藏]";
    public static final String SECRET_VALUE = "******";
    private static final int MAX_BYTES = 65_536;
    private static final int MAX_DEPTH = 16;
    private static final int MAX_DECODES = 3;
    private static final ObjectMapper JSON = new ObjectMapper(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(MAX_DEPTH)
                    .maxStringLength(MAX_BYTES).maxNumberLength(128).build())
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    private static final Pattern LONG_NUMBER = Pattern.compile("(?<![0-9])[0-9](?:[ -]?+[0-9]){11,}+[xX]?");
    private static final Pattern PHONE = Pattern.compile("(?<![0-9])(?:\\+?86[ -]?)?1[3-9][0-9][ -]?[0-9]{4}[ -]?[0-9]{4}(?![0-9])");
    private static final Pattern HIGH_RISK = Pattern.compile("(?i)(?:姓名|联系人|身份证|住址|地址|银行卡|户名|密码|密钥|口令|"
            + "验证码|法定代表人|经办人|私钥|bearer\\s|basic\\s|-----BEGIN |(?:name|address|phone|mobile|id_?card|"
            + "token|secret|pwd|password|passwd|credential|key|authorization|cookie|cipher|digest)[\"'\\s]*[=:：])");
    private static final Pattern CREDENTIAL = Pattern.compile("(?i)(?:wh_(?:at|pat|agent_v1)_|glpat-|gh[pousr]_|sk-)[a-z0-9_-]{6,}"
            + "|eyJ[\\w-]+\\.[\\w-]+\\.[\\w-]+");
    private static final Pattern LABEL = Pattern.compile("[\\p{L}_][\\p{L}\\p{N}_-]{0,127}");
    private static final Pattern CODE = Pattern.compile("[a-zA-Z0-9_.:-]{1,64}");
    private static final Set<String> CODES = Set.of("code", "errorcode", "errcode", "status", "resultcode",
            "responsecode", "returncode", "retcode", "state", "type", "channelcode", "currency", "错误码", "状态");
    private static final Set<String> NUMBERS = Set.of("amount", "total", "count", "duration", "durationms",
            "retrycount", "page", "pagesize", "金额", "数量");
    private static final Set<String> BUSINESS_IDS = Set.of("orderno", "orderid", "transactionno", "traceno",
            "traceid", "serialno", "applicationno", "contractprocessid", "businessno", "bizno", "eventid", "requestid", "流水号", "订单号");
    private static final SensitiveDataMasker BASE = new SensitiveDataMasker();
    private static final ServerFileContentMasker TEXT = new ServerFileContentMasker();
    private final List<Pattern> extra;

    public AgentQueryMasker(List<String> extraPatterns) {
        // 规则非法时由入口拒绝本次查询，不允许忽略或返回未处理数据。
        extra = extraPatterns.stream().map(Pattern::compile).toList();
    }

    public boolean safeLabel(String label) {
        if (label == null || !LABEL.matcher(label).matches() || custom(label)
                || CREDENTIAL.matcher(label).find() || LONG_NUMBER.matcher(label).find() || PHONE.matcher(label).find()) {
            return false;
        }
        String key = key(label);
        return label.chars().allMatch(ch -> ch < 128) || type(label) != NONE || freeText(key)
                || document(key) || CODES.contains(key) || NUMBERS.contains(key) || BUSINESS_IDS.contains(key);
    }

    public Object mask(String label, String source, Object raw) {
        return mask(label, source, raw, source != null && !source.isBlank());
    }

    /** 驱动可能将表达式别名也作为原列名。仅有来源表时才允许按业务列保留长流水和金额。 */
    public Object mask(String label, String source, Object raw, boolean hasOrigin) {
        if (raw == null) return null;
        if (!(raw instanceof String || raw instanceof Number || raw instanceof Boolean
                || raw instanceof java.util.Date || raw instanceof java.time.temporal.TemporalAccessor)) return HIDDEN;
        String value = raw.toString();
        if (value.length() > MAX_BYTES) return HIDDEN;
        try {
            Budget budget = new Budget();
            budget.charge(value);
            String column = key(source);
            String alias = key(label);
            SensitiveType original = type(source);
            SensitiveType named = type(label);
            if (original == SECRET || named == SECRET) return SECRET_VALUE;
            if (freeText(column) || freeText(alias)) return HIDDEN;
            if (original != NONE && named != NONE && original != named) return HIDDEN;
            SensitiveType kind = original != NONE ? original : named;
            String trimmed = value.strip();
            if (looksStructured(trimmed)) {
                if (kind != NONE) return HIDDEN;
                return encoded(trimmed, budget, 1, 0);
            }
            if (document(column) || document(alias) || fragment(value)) return HIDDEN;
            if (custom(value) || CREDENTIAL.matcher(value).find()) return HIDDEN;
            if (kind != NONE) return personal(kind, value);
            if (column.endsWith("masked") || alias.endsWith("masked")) return HIDDEN;
            if (hasOrigin && raw instanceof Number && NUMBERS.contains(column)) return raw;
            Object first = BASE.mask(label, source, raw);
            if (hasOrigin && BUSINESS_IDS.contains(column) && CODE.matcher(value).matches()) return first;
            if (first instanceof Number && (LONG_NUMBER.matcher(value).find() || PHONE.matcher(value).find())) {
                return SECRET_VALUE;
            }
            if (!(first instanceof String text)) return first;
            // 无来源的字符串表达式不能按客户端自报的列名豁免。只保留确定的打码结果或受控状态。
            if (!hasOrigin && text.equals(value)
                    && !(CODES.contains(column) && CODE.matcher(value).matches() && !suspicious(value))) return HIDDEN;
            return plain(text);
        } catch (IOException | InvalidContent ex) {
            return HIDDEN;
        }
    }

    private String encoded(String text, Budget budget, int decodes, int depth) throws IOException {
        if (decodes > MAX_DECODES) throw new InvalidContent();
        if (decodes > 1) budget.charge(text);
        JsonNode node = JSON.readTree(text);
        if (node == null || node.isValueNode() && !(node.isTextual() && looksStructured(node.textValue().strip()))) {
            throw new InvalidContent();
        }
        String safe = JSON.writeValueAsString(clean(node, "", budget, decodes, depth));
        // 附加正则还可能匹配键和值的组合，序列化后再次检查。
        return custom(safe) ? HIDDEN : safe;
    }

    private JsonNode clean(JsonNode node, String field, Budget budget, int decodes, int depth) throws IOException {
        if (--budget.nodes < 0 || depth > MAX_DEPTH) throw new InvalidContent();
        if (node.isNull()) return node;
        String key = key(field);
        SensitiveType kind = type(field);
        if (kind == SECRET) return TextNode.valueOf(SECRET_VALUE);
        if (freeText(key)) return TextNode.valueOf(HIDDEN);
        if (node.isObject()) {
            if (kind != NONE) return TextNode.valueOf(HIDDEN);
            ObjectNode result = JSON.createObjectNode();
            var protectedKeys = companionKeys(node.properties().stream().map(java.util.Map.Entry::getKey).toList());
            for (var entry : node.properties()) {
                if (!safeLabel(entry.getKey())) throw new InvalidContent();
                JsonNode item = entry.getValue();
                result.set(entry.getKey(), !item.isNull() && unknownCompanion(entry.getKey(), protectedKeys)
                        ? TextNode.valueOf(HIDDEN) : clean(item, entry.getKey(), budget, decodes, depth + 1));
            }
            return result;
        }
        if (node.isArray()) {
            ArrayNode result = JSON.createArrayNode();
            for (JsonNode item : node) result.add(clean(item, field, budget, decodes, depth + 1));
            return result;
        }
        String value = node.asText();
        if (node.isTextual() && looksStructured(value.strip())) {
            return TextNode.valueOf(kind == NONE ? encoded(value.strip(), budget, decodes + 1, depth + 1) : HIDDEN);
        }
        if (custom(value) || fragment(value) || CREDENTIAL.matcher(value).find()) return TextNode.valueOf(HIDDEN);
        if (kind != NONE) return TextNode.valueOf(personal(kind, value));
        if (node.isBoolean() || NUMBERS.contains(key) && node.isNumber() && !suspicious(value)) return node;
        if (CODES.contains(key) && CODE.matcher(value).matches() && !suspicious(value)) return node;
        return TextNode.valueOf(HIDDEN);
    }

    private static boolean looksStructured(String text) {
        return text.startsWith("{") || text.startsWith("[") || text.startsWith("\"");
    }

    private static boolean fragment(String value) {
        return value.indexOf('{') >= 0 || value.indexOf('[') >= 0 || value.contains("\\\"")
                || value.contains("\\u") || value.contains("<?xml");
    }

    private boolean custom(String text) {
        return extra.stream().anyMatch(pattern -> pattern.matcher(text).find());
    }

    private static boolean suspicious(String value) {
        return HIGH_RISK.matcher(value).find() || LONG_NUMBER.matcher(value).find() || PHONE.matcher(value).find()
                || !BASE.maskText(value).equals(value);
    }

    private static String plain(String value) {
        if (HIGH_RISK.matcher(value).find()) return HIDDEN;
        String masked = LONG_NUMBER.matcher(value).replaceAll("******");
        masked = PHONE.matcher(masked).replaceAll(match -> {
            String digits = match.group().replace("-", "").replace(" ", "");
            return (String) BASE.mask("mobile", "mobile", digits.substring(digits.length() - 11));
        });
        return masked.contains("://") || masked.contains("<") || masked.contains("--")
                ? TEXT.mask(masked) : BASE.maskText(masked);
    }

    /** 不信任 *_masked 列内的数据已经处理过。错误格式不得按固定长度直接截取。 */
    private static String personal(SensitiveType kind, String value) {
        if (value.isBlank()) return HIDDEN;
        return switch (kind) {
            case SECRET -> SECRET_VALUE;
            case PERSON_NAME -> value.matches("[\\p{L}·. *]{2,64}") ? (String) BASE.mask("real_name", "", value) : HIDDEN;
            case MOBILE -> value.matches("1[3-9][0-9][0-9*]{4}[0-9]{4}") ? (String) BASE.mask("mobile", "", value) : HIDDEN;
            case BANK_CARD -> value.matches("[0-9*]{12,19}") ? (String) BASE.mask("bank_card", "", value) : HIDDEN;
            case ID_CARD -> value.matches("[0-9*]{14,17}[0-9Xx*]") ? (String) BASE.mask("id_card", "", value) : HIDDEN;
            case EMAIL -> value.matches("[^\\s@]+@[a-zA-Z0-9.-]+\\.[A-Za-z]{2,}") ? (String) BASE.mask("email", "", value) : HIDDEN;
            case ADDRESS -> (String) BASE.mask("address", "", value);
            case BIRTH_DATE -> "****-**-**";
            case LICENSE_PLATE -> (String) BASE.mask("plate_no", "", value);
            case IP_ADDRESS -> (String) BASE.mask("client_ip", "", value);
            case NONE -> HIDDEN;
        };
    }

    private static final class Budget {
        private int bytes = MAX_BYTES;
        private int nodes = 4096;
        void charge(String text) {
            bytes -= text.getBytes(StandardCharsets.UTF_8).length;
            if (bytes < 0) throw new InvalidContent();
        }
    }

    private static final class InvalidContent extends RuntimeException {}
}
