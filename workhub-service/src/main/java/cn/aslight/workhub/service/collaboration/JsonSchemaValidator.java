package cn.aslight.workhub.service.collaboration;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * REQ-79894896：结构化技能的输入与输出约定，只支持契约 §6 列出的 JSON Schema 关键字子集，不引入新依赖。
 * 约定的根节点须是 object。校验错误带字段路径，可以直接回给模型和调用方。
 */
public final class JsonSchemaValidator {
    private JsonSchemaValidator() {}

    private static final Set<String> KEYWORDS = Set.of("type", "properties", "required", "items", "enum",
            "additionalProperties", "minLength", "maxLength", "minimum", "maximum", "minItems", "maxItems", "description");
    private static final Set<String> TYPES = Set.of("object", "array", "string", "number", "integer", "boolean", "null");

    /** 保存约定时调用：根节点须是 object，出现未列出的关键字（如 pattern、$ref、组合关键字）即拒绝。 */
    public static void requireSupported(JsonNode schema) {
        if (schema == null || !schema.isObject()) throw new IllegalArgumentException("$ 输出约定须是 JSON 对象");
        if (!"object".equals(schema.path("type").asText(""))) throw new IllegalArgumentException("$ 约定的根节点须是 object");
        checkSchema(schema, "$");
    }

    private static void checkSchema(JsonNode schema, String path) {
        for (var entry : schema.properties()) {
            String key = entry.getKey();
            JsonNode value = entry.getValue();
            if (!KEYWORDS.contains(key)) throw new IllegalArgumentException(path + " 含不支持的关键字 " + key);
            switch (key) {
                case "type" -> {
                    if (!value.isTextual() || !TYPES.contains(value.asText())) {
                        throw new IllegalArgumentException(path + " 的 type 只能是 " + String.join("、", TYPES.stream().sorted().toList()));
                    }
                }
                case "properties" -> {
                    require(value.isObject(), path + " 的 properties 须是对象");
                    for (var property : value.properties()) checkSchema(property.getValue(), path + "." + property.getKey());
                }
                case "required" -> {
                    require(value.isArray(), path + " 的 required 须是数组");
                    for (JsonNode name : value.values()) require(name.isTextual() && !name.asText().isBlank(), path + " 的 required 只能列字段名");
                }
                case "items" -> {
                    require(value.isObject(), path + " 的 items 须是对象");
                    checkSchema(value, path + ".items");
                }
                case "enum" -> {
                    require(value.isArray() && value.size() > 0, path + " 的 enum 须是非空数组");
                    for (JsonNode option : value.values()) require(option.isValueNode(), path + " 的 enum 只能列标量");
                }
                case "additionalProperties" -> require(value.isBoolean(), path + " 的 additionalProperties 须是布尔值");
                case "minLength", "maxLength", "minItems", "maxItems" -> requireCount(value, key, path);
                case "minimum", "maximum" -> require(value.isNumber(), path + " 的 " + key + " 须是数字");
                case "description" -> require(value.isTextual(), path + " 的 description 须是字符串");
                default -> throw new IllegalStateException(key);
            }
        }
        String minimum = schema.path("minimum").asText(""), maximum = schema.path("maximum").asText("");
        if (!minimum.isEmpty() && !maximum.isEmpty() && schema.path("minimum").doubleValue() > schema.path("maximum").doubleValue()) {
            throw new IllegalArgumentException(path + " 的 minimum 不能大于 maximum");
        }
        long minLength = schema.path("minLength").asLong(-1), maxLength = schema.path("maxLength").asLong(-1);
        if (minLength >= 0 && maxLength >= 0 && minLength > maxLength) throw new IllegalArgumentException(path + " 的 minLength 不能大于 maxLength");
        long minItems = schema.path("minItems").asLong(-1), maxItems = schema.path("maxItems").asLong(-1);
        if (minItems >= 0 && maxItems >= 0 && minItems > maxItems) throw new IllegalArgumentException(path + " 的 minItems 不能大于 maxItems");
    }

    /** 按约定校验取值，返回按字段路径列出的错误；空列表表示通过。 */
    public static List<String> validate(JsonNode schema, JsonNode value) {
        List<String> errors = new ArrayList<>();
        if (value == null) errors.add("$ 缺失");
        else check(schema == null ? NO_CONVENTION : schema, value, "$", errors);
        return errors;
    }

    private static final JsonNode NO_CONVENTION = new ObjectMapper().createObjectNode();

    private static void check(JsonNode schema, JsonNode value, String path, List<String> errors) {
        String type = schema.path("type").asText("");
        if (!type.isEmpty() && !matches(type, value)) {
            errors.add(path + " 应为 " + type + "，实际是 " + kind(value));
            return;
        }
        JsonNode allowed = schema.get("enum");
        if (allowed != null && allowed.isArray()) {
            boolean found = false;
            for (JsonNode option : allowed.values()) if (option.equals(value)) found = true;
            if (!found) errors.add(path + " 不在约定的取值范围内");
        }
        if (value.isObject()) {
            JsonNode required = schema.path("required");
            if (required.isArray()) for (JsonNode name : required.values()) {
                // required 只看字段是否出现：显式的 null 也算出现，由 type 决定它合不合约。
                if (value.get(name.asText()) == null) errors.add(path + "." + name.asText() + " 缺失");
            }
            JsonNode properties = schema.path("properties");
            if (properties.isObject()) for (var property : properties.properties()) {
                JsonNode child = value.get(property.getKey());
                if (child != null) check(property.getValue(), child, path + "." + property.getKey(), errors);
            }
            JsonNode additional = schema.path("additionalProperties");
            if (additional.isBoolean() && !additional.asBoolean()) {
                for (var field : value.properties()) {
                    if (!properties.has(field.getKey())) errors.add(path + "." + field.getKey() + " 不在约定的字段里");
                }
            }
        }
        if (value.isArray()) {
            int size = value.size();
            atLeast(schema.get("minItems"), size, path, "元素个数", errors);
            atMost(schema.get("maxItems"), size, path, "元素个数", errors);
            JsonNode items = schema.get("items");
            if (items != null && items.isObject()) for (int i = 0; i < size; i++) check(items, value.get(i), path + "[" + i + "]", errors);
        }
        if (value.isTextual()) {
            int length = value.asText().codePointCount(0, value.asText().length());
            atLeast(schema.get("minLength"), length, path, "长度", errors);
            atMost(schema.get("maxLength"), length, path, "长度", errors);
        }
        if (value.isNumber()) {
            JsonNode minimum = schema.get("minimum"), maximum = schema.get("maximum");
            if (minimum != null && minimum.isNumber() && value.doubleValue() < minimum.doubleValue()) errors.add(path + " 不能小于 " + minimum.asText());
            if (maximum != null && maximum.isNumber() && value.doubleValue() > maximum.doubleValue()) errors.add(path + " 不能大于 " + maximum.asText());
        }
    }

    private static void atLeast(JsonNode limit, int actual, String path, String what, List<String> errors) {
        if (limit != null && limit.isNumber() && actual < limit.asLong()) errors.add(path + " " + what + "不能少于 " + limit.asText());
    }

    private static void atMost(JsonNode limit, int actual, String path, String what, List<String> errors) {
        if (limit != null && limit.isNumber() && actual > limit.asLong()) errors.add(path + " " + what + "不能多于 " + limit.asText());
    }

    private static boolean matches(String type, JsonNode value) {
        return switch (type) {
            case "object" -> value.isObject();
            case "array" -> value.isArray();
            case "string" -> value.isTextual();
            case "number" -> value.isNumber();
            case "integer" -> value.isIntegralNumber();
            case "boolean" -> value.isBoolean();
            case "null" -> value.isNull();
            default -> false;
        };
    }

    private static String kind(JsonNode value) {
        if (value.isObject()) return "object";
        if (value.isArray()) return "array";
        if (value.isTextual()) return "string";
        if (value.isIntegralNumber()) return "integer";
        if (value.isNumber()) return "number";
        if (value.isBoolean()) return "boolean";
        if (value.isNull()) return "null";
        return "unknown";
    }

    /**
     * 从员工回复里取出一个 JSON 对象：可以是裸 JSON，也可以是一个 JSON 代码块，其余文字忽略。
     * 取不到合法的对象时返回空。
     */
    public static Optional<JsonNode> extractObject(ObjectMapper json, String text) {
        if (text == null || text.isBlank()) return Optional.empty();
        String trimmed = text.strip();
        JsonNode whole = parse(json, trimmed);
        if (whole != null && whole.isObject()) return Optional.of(whole);
        var fenced = java.util.regex.Pattern.compile("```[a-zA-Z]*\\s*\\n([\\s\\S]*?)```").matcher(trimmed);
        while (fenced.find()) {
            JsonNode block = parse(json, fenced.group(1).strip());
            if (block != null && block.isObject()) return Optional.of(block);
        }
        for (int start = trimmed.indexOf('{'); start >= 0; start = trimmed.indexOf('{', start + 1)) {
            int end = closing(trimmed, start);
            if (end < 0) continue;
            JsonNode node = parse(json, trimmed.substring(start, end + 1));
            if (node != null && node.isObject()) return Optional.of(node);
        }
        return Optional.empty();
    }

    /** 从 open 起找到配对的右花括号，跳过字符串里的括号与转义。 */
    private static int closing(String text, int open) {
        int depth = 0;
        boolean string = false;
        for (int i = open; i < text.length(); i++) {
            char c = text.charAt(i);
            if (string) {
                if (c == '\\') i++;
                else if (c == '"') string = false;
                continue;
            }
            if (c == '"') string = true;
            else if (c == '{') depth++;
            else if (c == '}' && --depth == 0) return i;
        }
        return -1;
    }

    private static JsonNode parse(ObjectMapper json, String text) {
        try {
            return json.readTree(text);
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static void require(boolean condition, String reason) { if (!condition) throw new IllegalArgumentException(reason); }

    private static void requireCount(JsonNode value, String key, String path) {
        require(value.isIntegralNumber() && value.asLong() >= 0, path + " 的 " + key + " 须是非负整数");
    }
}
