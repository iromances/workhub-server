package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.model.mcp.McpGovernanceConfigEntity;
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

    /** 构建日志里登录接口的回显：单独一行的 JWT 没有键名也没有 Bearer 前缀，原有凭据规则认不出。 */
    private static final String NACOS_JWT = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiJuYWNvcyIsImV4cCI6MTY2MjExOTgxOH0."
            + "qddnRlToMNyQck9Fxn5lmNtOrBLyOCM_SXPis-vnoAQ";

    @Test
    void bareJwt_shouldBeMaskedLikeOtherCredentials() {
        String log = "\"" + NACOS_JWT + "\"\r\n===================获取token完成======================\r\n"
                + "[INFO] deploy amp-intf-common finish\r\n";
        assertEquals("\"[REDACTED JWT]\"\r\n===================获取token完成======================\r\n"
                + "[INFO] deploy amp-intf-common finish\r\n", masker.maskExternalResult(log));

        // JWE 多出来的段一起脱敏，后面的正文保留
        String jwe = NACOS_JWT + ".AAAAAAAAAAAAAAAAAAAAAA.BBBBBBBBBBBBBBBBBBBBBBBB";
        assertEquals("token done [REDACTED JWT] end", masker.maskExternalResult("token done " + jwe + " end"));

        // 不是 eyJ 开头的 base64url 片段不动：提交号、请求 ID 原样返回
        assertEquals("sha 8342cfd342cbbe15750d23ec4791e05266c21286", masker.maskExternalResult(
                "sha 8342cfd342cbbe15750d23ec4791e05266c21286"));
    }

    @Test
    void bareJwt_shouldBeMaskedInsideJsonTextFieldsAndReleasedByPath() throws Exception {
        JsonNode masked = objectMapper.readTree(masker.maskExternalResult(
                "{\"content\":\"login ok: " + NACOS_JWT + "\\nnext line\",\"count\":3,\"accessToken\":\"" + NACOS_JWT + "\"}"));
        assertEquals("login ok: [REDACTED JWT]\nnext line", masked.at("/content").asText());
        assertEquals(3, masked.at("/count").asInt());
        assertEquals("[REDACTED]", masked.at("/accessToken").asText());

        JsonNode released = objectMapper.readTree(masker.maskExternalResult(
                "{\"content\":\"" + NACOS_JWT + "\"}", Set.of("/content")));
        assertEquals(NACOS_JWT, released.at("/content").asText());
    }

    @Test
    void bareJwt_shouldBeMaskedEvenWhenForceMaskIsOff() {
        var governance = org.mockito.Mockito.mock(McpGovernanceConfigService.class);
        var config = new McpGovernanceConfigEntity();
        config.setForceMaskExternal(false);
        org.mockito.Mockito.when(governance.getEntity()).thenReturn(config);
        var lenient = new McpExternalOutputMasker(governance);

        String masked = lenient.maskExternalResult("\"" + NACOS_JWT + "\"\r\nbuild finished");
        // 和强制脱敏开关无关：凭据照旧脱敏
        assertEquals("\"[REDACTED JWT]\"\r\nbuild finished", masked);
    }
}
