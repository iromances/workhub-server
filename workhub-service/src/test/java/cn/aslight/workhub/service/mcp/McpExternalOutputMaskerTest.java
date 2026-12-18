package cn.aslight.workhub.service.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REQ-12f7aadf v3.0：外部结果只按路径放行非生产环境的登录凭据，其余脱敏规则不变。
 * 未注入治理配置时按默认口径处理：强制脱敏开启、无自定义正则。
 */
class McpExternalOutputMaskerTest {

    private final McpExternalOutputMasker masker = new McpExternalOutputMasker(null);
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void loginCredentials_shouldStayMaskedUnlessReleasedByPath() throws Exception {
        String raw = """
                {"testContext":{"accessEndpoints":[
                  {"environmentCode":"TEST","loginUsername":"13800138000","loginPassword":"Test@13800138000","loginPasswordConfigured":true},
                  {"environmentCode":"PROD","loginPassword":"Prod#123456","loginPasswordConfigured":true}
                ]}}
                """;

        JsonNode masked = objectMapper.readTree(masker.maskExternalResult(raw));
        assertEquals("1**", masked.at("/testContext/accessEndpoints/0/loginUsername").asText());
        assertEquals("[REDACTED]", masked.at("/testContext/accessEndpoints/0/loginPassword").asText());
        assertEquals("[REDACTED]", masked.at("/testContext/accessEndpoints/1/loginPassword").asText());
        assertTrue(masked.at("/testContext/accessEndpoints/0/loginPasswordConfigured").asBoolean());

        Set<String> released = Set.of(
                "/testContext/accessEndpoints/0/loginUsername",
                "/testContext/accessEndpoints/0/loginPassword");
        JsonNode partlyReleased = objectMapper.readTree(masker.maskExternalResult(raw, released));
        assertEquals("13800138000", partlyReleased.at("/testContext/accessEndpoints/0/loginUsername").asText());
        assertEquals("Test@13800138000", partlyReleased.at("/testContext/accessEndpoints/0/loginPassword").asText());
        assertEquals("[REDACTED]", partlyReleased.at("/testContext/accessEndpoints/1/loginPassword").asText());
    }

    @Test
    void sameNamedFieldsOutsideReleasedPaths_shouldStayMasked() throws Exception {
        String raw = """
                {"note":{"loginPassword":"plain-should-redact"},"password":"plain-should-redact",
                 "testContext":{"accessEndpoints":[{"environmentCode":"TEST","loginPassword":"Test@123"}]}}
                """;

        JsonNode masked = objectMapper.readTree(masker.maskExternalResult(raw, Set.of("/testContext/accessEndpoints/0/loginPassword")));

        assertEquals("Test@123", masked.at("/testContext/accessEndpoints/0/loginPassword").asText());
        assertEquals("[REDACTED]", masked.at("/note/loginPassword").asText());
        assertEquals("[REDACTED]", masked.at("/password").asText());

        // 键名本身形如路径时按字面量比较，不能冒充放行路径
        String tricky = objectMapper.writeValueAsString(Map.of("testContext",
                Map.of("accessEndpoints/0/loginPassword", "plain-should-redact")));
        assertFalse(masker.maskExternalResult(tricky, Set.of("/testContext/accessEndpoints/0/loginPassword")).contains("plain-should-redact"));
    }

    @Test
    void releasedPathsInsideJsonString_shouldApplyToNestedFields() throws Exception {
        String nested = "{\"testContext\":{\"accessEndpoints\":[{\"environmentCode\":\"TEST\","
                + "\"loginUsername\":\"13800138000\",\"loginPassword\":\"Test@13800138000\"}]},"
                + "\"password\":\"plain-should-redact\"}";
        String raw = objectMapper.writeValueAsString(Map.of("status", "EXECUTED", "result", nested));

        assertFalse(masker.maskExternalResult(raw).contains("Test@13800138000"));

        Set<String> released = Set.of(
                "/result/testContext/accessEndpoints/0/loginUsername",
                "/result/testContext/accessEndpoints/0/loginPassword");
        String result = objectMapper.readTree(masker.maskExternalResult(raw, released)).path("result").asText();
        JsonNode nestedMasked = objectMapper.readTree(result);
        assertEquals("13800138000", nestedMasked.at("/testContext/accessEndpoints/0/loginUsername").asText());
        assertEquals("Test@13800138000", nestedMasked.at("/testContext/accessEndpoints/0/loginPassword").asText());
        assertEquals("[REDACTED]", nestedMasked.at("/password").asText());
    }

    @Test
    void plainTextResult_shouldNotSupportReleasedPaths() {
        String masked = masker.maskExternalResult("password=Test@123", Set.of("/password"));

        assertFalse(masked.contains("Test@123"));
    }
}
