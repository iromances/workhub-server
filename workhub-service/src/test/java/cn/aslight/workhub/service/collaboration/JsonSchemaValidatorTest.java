package cn.aslight.workhub.service.collaboration;

import org.junit.jupiter.api.Test;

import java.util.List;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;

/** REQ-79894896：结构化技能的约定子集。列出的关键字逐个校验，未列出的在保存约定时拒绝，错误带字段路径。 */
class JsonSchemaValidatorTest {
    private final ObjectMapper json = new ObjectMapper();

    private tools.jackson.databind.JsonNode node(String text) { return json.readTree(text); }

    @Test
    void acceptsEveryListedKeywordAndRejectsValuesThatBreakIt() {
        var schema = node("""
                {"type":"object","description":"告警汇总","required":["line","days","env","tags","ratio","note"],
                 "additionalProperties":false,"properties":{
                   "line":{"type":"string","minLength":1,"maxLength":4,"description":"业务线"},
                   "days":{"type":"integer","minimum":1,"maximum":90},
                   "env":{"type":"string","enum":["DEV","PROD"]},
                   "tags":{"type":"array","minItems":1,"maxItems":2,"items":{"type":"string"}},
                   "ratio":{"type":"number","minimum":0,"maximum":1},
                   "note":{"type":"null"}}}
                """);
        assertDoesNotThrow(() -> JsonSchemaValidator.requireSupported(schema));
        String ok = """
                {"line":"BL1","days":7,"env":"PROD","tags":["a"],"ratio":0.5,"note":null}""";
        var accepted = JsonSchemaValidator.validate(schema, node(ok));
        assertTrue(accepted.isEmpty(), "约定内的取值应通过：" + accepted);
        for (String bad : new String[]{
                "{\"line\":\"\",\"days\":7,\"env\":\"PROD\",\"tags\":[\"a\"],\"ratio\":0.5,\"note\":null}",          // minLength
                "{\"line\":\"BL000001\",\"days\":7,\"env\":\"PROD\",\"tags\":[\"a\"],\"ratio\":0.5,\"note\":null}", // maxLength
                "{\"line\":\"BL1\",\"days\":0,\"env\":\"PROD\",\"tags\":[\"a\"],\"ratio\":0.5,\"note\":null}",      // minimum
                "{\"line\":\"BL1\",\"days\":91,\"env\":\"PROD\",\"tags\":[\"a\"],\"ratio\":0.5,\"note\":null}",     // maximum
                "{\"line\":\"BL1\",\"days\":7.5,\"env\":\"PROD\",\"tags\":[\"a\"],\"ratio\":0.5,\"note\":null}",    // integer
                "{\"line\":\"BL1\",\"days\":7,\"env\":\"UAT\",\"tags\":[\"a\"],\"ratio\":0.5,\"note\":null}",       // enum
                "{\"line\":\"BL1\",\"days\":7,\"env\":\"PROD\",\"tags\":[],\"ratio\":0.5,\"note\":null}",          // minItems
                "{\"line\":\"BL1\",\"days\":7,\"env\":\"PROD\",\"tags\":[\"a\",\"b\",\"c\"],\"ratio\":0.5,\"note\":null}", // maxItems
                "{\"line\":\"BL1\",\"days\":7,\"env\":\"PROD\",\"tags\":[7],\"ratio\":0.5,\"note\":null}",          // items
                "{\"line\":\"BL1\",\"days\":7,\"env\":\"PROD\",\"tags\":[\"a\"],\"ratio\":1.5,\"note\":null}",       // number
                "{\"line\":\"BL1\",\"days\":7,\"env\":\"PROD\",\"tags\":[\"a\"],\"note\":null}",                    // required
                "{\"line\":\"BL1\",\"days\":7,\"env\":\"PROD\",\"tags\":[\"a\"],\"ratio\":0.5,\"note\":null,\"extra\":1}", // additionalProperties
                "{\"line\":7,\"days\":7,\"env\":\"PROD\",\"tags\":[\"a\"],\"ratio\":0.5,\"note\":null}",            // string
                "{\"line\":\"BL1\",\"days\":7,\"env\":\"PROD\",\"tags\":[\"a\"],\"ratio\":0.5,\"note\":\"x\"}"}) {  // null
            assertFalse(JsonSchemaValidator.validate(schema, node(bad)).isEmpty(), bad);
        }
        assertEquals(List.of("$.days 应为 integer，实际是 number"),
                JsonSchemaValidator.validate(schema, node("{\"line\":\"BL1\",\"days\":7.5,\"env\":\"PROD\",\"tags\":[\"a\"],\"ratio\":0.5,\"note\":null}")));
        assertEquals(List.of("$.extra 不在约定的字段里"),
                JsonSchemaValidator.validate(schema, node("{\"line\":\"BL1\",\"days\":7,\"env\":\"PROD\",\"tags\":[\"a\"],\"ratio\":0.5,\"note\":null,\"extra\":1}")));
        assertEquals(List.of("$.line 缺失"), JsonSchemaValidator.validate(schema, node("{\"days\":7,\"env\":\"PROD\",\"tags\":[\"a\"],\"ratio\":0.5,\"note\":null}")));
    }

    @Test
    void rejectsKeywordsOutsideTheSubsetAndRootsThatAreNotObjects() {
        for (String unsupported : new String[]{
                "{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"string\",\"pattern\":\"^x\"}}}",
                "{\"type\":\"object\",\"properties\":{\"a\":{\"$ref\":\"#/definitions/a\"}}}",
                "{\"type\":\"object\",\"oneOf\":[{\"type\":\"object\"}]}",
                "{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"string\",\"format\":\"email\"}}}",
                "{\"type\":\"object\",\"additionalProperties\":{\"type\":\"string\"}}"}) {
            var error = assertThrows(IllegalArgumentException.class, () -> JsonSchemaValidator.requireSupported(node(unsupported)), unsupported);
            assertTrue(error.getMessage().startsWith("$"), error.getMessage());
        }
        assertTrue(assertThrows(IllegalArgumentException.class, () -> JsonSchemaValidator.requireSupported(node("{\"type\":\"array\"}")))
                .getMessage().contains("根节点须是 object"));
        assertThrows(IllegalArgumentException.class, () -> JsonSchemaValidator.requireSupported(node("[1,2]")));
        assertThrows(IllegalArgumentException.class, () -> JsonSchemaValidator.requireSupported(null));
        // 约定自身的上下限写反了也拒绝。
        assertThrows(IllegalArgumentException.class, () -> JsonSchemaValidator.requireSupported(
                node("{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"integer\",\"minimum\":10,\"maximum\":1}}}")));
        assertThrows(IllegalArgumentException.class, () -> JsonSchemaValidator.requireSupported(
                node("{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"string\",\"minLength\":5,\"maxLength\":2}}}")));
        assertThrows(IllegalArgumentException.class, () -> JsonSchemaValidator.requireSupported(
                node("{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"nope\"}}}")));
        assertThrows(IllegalArgumentException.class, () -> JsonSchemaValidator.requireSupported(
                node("{\"type\":\"object\",\"properties\":{\"a\":{\"type\":\"string\",\"minLength\":-1}}}")));
    }

    @Test
    void extractsTheFirstJsonObjectFromAReply() {
        assertEquals("{\"a\":1}", JsonSchemaValidator.extractObject(json, "{\"a\":1}").orElseThrow().toString());
        var fenced = JsonSchemaValidator.extractObject(json, "结果如下：\n```json\n{\"a\": 1, \"b\": \"x}\"}\n```\n以上。").orElseThrow();
        assertEquals(1, fenced.path("a").asInt());
        assertEquals("x}", fenced.path("b").asText());
        var leading = JsonSchemaValidator.extractObject(json, "{\"not\":\"json\" 先说明 {\"ok\":true} 然后").orElseThrow();
        assertTrue(leading.path("ok").asBoolean());
        assertTrue(JsonSchemaValidator.extractObject(json, "没有对象").isEmpty());
        assertTrue(JsonSchemaValidator.extractObject(json, "{\"broken\":").isEmpty());
        assertTrue(JsonSchemaValidator.extractObject(json, "").isEmpty());
        assertTrue(JsonSchemaValidator.extractObject(json, null).isEmpty());
    }
}
