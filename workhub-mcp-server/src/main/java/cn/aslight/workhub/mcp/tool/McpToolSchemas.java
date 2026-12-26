package cn.aslight.workhub.mcp.tool;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * 工具入参定义的结构检查。JSON Schema 关键字的取值类型写错时（2026-12-25 实测 {@code minItems} 写成了数组 {@code [1]}），
 * 上游模型会拒收整条请求（AIServer 返回 1210），所有带该工具的轮次都失败，而平台这边没有任何报错。
 * 这里只核对各关键字取值的类型，不做完整的 Schema 校验；工具注册时调用，写错即抛错。
 */
public final class McpToolSchemas {
    /** 取值必须是数字的关键字。 */
    private static final List<String> NUMBERS = List.of("minItems", "maxItems", "minLength", "maxLength", "minProperties",
            "maxProperties", "multipleOf", "minimum", "maximum");
    /** 取值是数字或布尔的关键字（旧版 Schema 用布尔表示「不含端点」）。 */
    private static final List<String> NUMBERS_OR_BOOLEANS = List.of("exclusiveMinimum", "exclusiveMaximum");
    /** 取值是一个子 Schema 的关键字。 */
    private static final List<String> SCHEMAS = List.of("not", "contains", "propertyNames", "if", "then", "else");
    /** 取值是一个子 Schema 或布尔的关键字。 */
    private static final List<String> SCHEMAS_OR_BOOLEANS = List.of("additionalProperties", "additionalItems");
    /** 取值是若干子 Schema 的关键字。 */
    private static final List<String> SCHEMA_ARRAYS = List.of("allOf", "anyOf", "oneOf");
    /** 取值是一组带名字的子 Schema 的关键字。 */
    private static final List<String> SCHEMA_MAPS = List.of("properties", "patternProperties", "$defs", "definitions");

    private McpToolSchemas() {
    }

    /** 入参定义不合法时抛 IllegalArgumentException，消息里带工具名与出错位置。 */
    public static void requireValid(String tool, JsonNode schema) {
        String problem = problem(schema, "");
        if (problem != null) {
            throw new IllegalArgumentException("MCP 工具 " + tool + " 的入参定义不合法：" + problem);
        }
    }

    /** 第一处问题的描述，含位置（如 properties/results/minItems）；没有问题时为 null。 */
    public static String problem(JsonNode schema, String path) {
        if (schema == null || !schema.isObject()) {
            return at(path) + " 必须是对象";
        }
        for (String keyword : NUMBERS) {
            JsonNode value = schema.get(keyword);
            if (value != null && !value.isNumber()) {
                return at(path + "/" + keyword) + " 应为数字，实际是" + kind(value);
            }
        }
        for (String keyword : NUMBERS_OR_BOOLEANS) {
            JsonNode value = schema.get(keyword);
            if (value != null && !value.isNumber() && !value.isBoolean()) {
                return at(path + "/" + keyword) + " 应为数字或布尔，实际是" + kind(value);
            }
        }
        JsonNode type = schema.get("type");
        if (type != null && !isTextOrTextArray(type)) {
            return at(path + "/type") + " 应为类型名或类型名数组，实际是" + kind(type);
        }
        JsonNode required = schema.get("required");
        if (required != null && (!required.isArray() || !allText(required))) {
            return at(path + "/required") + " 应为字段名数组";
        }
        JsonNode options = schema.get("enum");
        if (options != null && (!options.isArray() || options.size() == 0)) {
            return at(path + "/enum") + " 应为非空数组";
        }
        for (String keyword : SCHEMAS) {
            JsonNode value = schema.get(keyword);
            if (value != null) {
                String problem = problem(value, path + "/" + keyword);
                if (problem != null) return problem;
            }
        }
        for (String keyword : SCHEMAS_OR_BOOLEANS) {
            JsonNode value = schema.get(keyword);
            if (value != null && !value.isBoolean()) {
                String problem = problem(value, path + "/" + keyword);
                if (problem != null) return problem;
            }
        }
        // items 既是单个子 Schema，也允许写成数组（逐项约束）
        JsonNode items = schema.get("items");
        if (items != null && items.isArray()) {
            for (int i = 0; i < items.size(); i++) {
                String problem = problem(items.get(i), path + "/items/" + i);
                if (problem != null) return problem;
            }
        } else if (items != null) {
            String problem = problem(items, path + "/items");
            if (problem != null) return problem;
        }
        for (String keyword : SCHEMA_ARRAYS) {
            JsonNode value = schema.get(keyword);
            if (value == null) continue;
            if (!value.isArray()) return at(path + "/" + keyword) + " 应为 Schema 数组";
            for (int i = 0; i < value.size(); i++) {
                String problem = problem(value.get(i), path + "/" + keyword + "/" + i);
                if (problem != null) return problem;
            }
        }
        for (String keyword : SCHEMA_MAPS) {
            JsonNode value = schema.get(keyword);
            if (value == null) continue;
            if (!value.isObject()) return at(path + "/" + keyword) + " 应为对象";
            for (Iterator<Map.Entry<String, JsonNode>> fields = value.fields(); fields.hasNext(); ) {
                Map.Entry<String, JsonNode> field = fields.next();
                String problem = problem(field.getValue(), path + "/" + keyword + "/" + field.getKey());
                if (problem != null) return problem;
            }
        }
        return null;
    }

    private static boolean isTextOrTextArray(JsonNode node) {
        if (node.isTextual()) return true;
        return node.isArray() && allText(node);
    }

    private static boolean allText(JsonNode node) {
        for (JsonNode item : node) {
            if (!item.isTextual()) return false;
        }
        return true;
    }

    private static String at(String path) {
        return path.isEmpty() ? "入参定义" : path;
    }

    private static String kind(JsonNode node) {
        return switch (node.getNodeType()) {
            case OBJECT -> "对象";
            case ARRAY -> "数组";
            case STRING -> "字符串";
            case NUMBER -> "数字";
            case BOOLEAN -> "布尔";
            default -> "空值";
        };
    }
}
