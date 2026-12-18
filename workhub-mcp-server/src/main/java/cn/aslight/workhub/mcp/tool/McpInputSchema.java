package cn.aslight.workhub.mcp.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * 工具入参的 JSON Schema。数值、布尔、枚举参数按真实类型声明；服务端的解析逻辑不变，仍同时接受数字和整数字符串。
 */
public final class McpInputSchema {

    private final ObjectMapper objectMapper;
    private final ObjectNode properties;
    private final ArrayNode required;
    private ArrayNode oneOf;

    private McpInputSchema(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
        this.properties = objectMapper.createObjectNode();
        this.required = objectMapper.createArrayNode();
    }

    public static McpInputSchema of(ObjectMapper objectMapper) {
        return new McpInputSchema(objectMapper);
    }

    public McpInputSchema requiredText(String name) {
        return property(name, "string", null, null, true);
    }

    public McpInputSchema optionalText(String name) {
        return property(name, "string", null, null, false);
    }

    /** min、max 可以为 null，表示该方向不设限。 */
    public McpInputSchema requiredInteger(String name, Integer min, Integer max) {
        return property(name, "integer", min, max, true);
    }

    public McpInputSchema optionalInteger(String name, Integer min, Integer max) {
        return property(name, "integer", min, max, false);
    }

    public McpInputSchema optionalBoolean(String name) {
        return property(name, "boolean", null, null, false);
    }

    public McpInputSchema requiredEnum(String name, String... values) {
        property(name, "string", null, null, true);
        ArrayNode options = objectMapper.createArrayNode();
        for (String value : values) {
            options.add(value);
        }
        ((ObjectNode) properties.get(name)).set("enum", options);
        return this;
    }

    /**
     * 几个参数必须且只能填一个（例如归属二选一），用 oneOf 写进 Schema 提示客户端；服务端执行时仍会再校验一次。
     * 这些参数本身要先用 optional 系列方法声明。
     */
    public McpInputSchema exactlyOneOf(String... names) {
        oneOf = objectMapper.createArrayNode();
        for (String name : names) {
            oneOf.addObject().putArray("required").add(name);
        }
        return this;
    }

    public ObjectNode build() {
        ObjectNode schema = objectMapper.createObjectNode();
        schema.put("type", "object");
        schema.set("properties", properties);
        schema.set("required", required);
        if (oneOf != null) {
            schema.set("oneOf", oneOf);
        }
        return schema;
    }

    private McpInputSchema property(String name, String type, Integer min, Integer max, boolean isRequired) {
        ObjectNode property = objectMapper.createObjectNode();
        property.put("type", type);
        if (min != null) {
            property.put("minimum", min);
        }
        if (max != null) {
            property.put("maximum", max);
        }
        properties.set(name, property);
        if (isRequired) {
            required.add(name);
        }
        return this;
    }
}
