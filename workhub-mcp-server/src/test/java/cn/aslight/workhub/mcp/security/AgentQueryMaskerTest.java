package cn.aslight.workhub.mcp.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static cn.aslight.workhub.mcp.security.AgentQueryMasker.*;
import static org.junit.jupiter.api.Assertions.*;

class AgentQueryMaskerTest {
    private final AgentQueryMasker masker = new AgentQueryMasker(List.of("TEST-CUSTOM-[0-9]+"));
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void scfFieldsInResultMetadataAndPayloads() throws Exception {
        // scf-order、scf-saps、scf-payment 的 SensitiveField、实体和 DDL，以及渠道端展示字段。
        check("张三", "张**", "acctName accountName bankAccountName payerAccountName agentName companyContact "
                + "companyLegalName legalName legalRepresentative name namePic contactsName customerName linkman realName");
        check("110101199001011234", "110***********1234", "agentIdentNo certNo certNoPic companyLegalCertNo "
                + "idCardNo idCard idNo idNum identNo legalIdcardNo legalIdentNo");
        check("13812345678", "138****5678", "agentMobile bankcardPhone companyContactMobile companyLegalMobile "
                + "contactsMobile customerMobile customerPhone legalMobile linkmanMobile mobile newMobile oldMobile phone");
        check("6222021234568888", "************8888", "bankAccountNum bankCard bankcard bankcardNo cardNo payerAccountNo");
    }

    private void check(String value, String expected, String fields) throws Exception {
        for (String name : fields.split(" ")) {
            String column = name.replaceAll("([a-z])([A-Z])", "$1_$2").toLowerCase(java.util.Locale.ROOT);
            for (String key : List.of(column, name, column.toUpperCase(java.util.Locale.ROOT))) {
                assertEquals(expected, masker.mask("value", key, value), key);
                assertEquals(expected, masker.mask(key, "value", value), key);
                assertEquals(expected, masker.mask("value", key + "_masked", value), key);
                assertEquals(expected, masker.mask(key, key, expected), key);
                assertFalse(AgentSensitiveFields.permittedProjection(key), key);
                assertTrue(AgentSensitiveFields.permittedProjection(column + "_masked"), key);
                var body = json.writeValueAsString(Map.of(key, value, key + "Cipher", "fake-cipher",
                        key + "_digest", "fake-digest", key + "Masked", expected));
                var out = json.readTree((String) masker.mask("payload", "payload", body));
                assertEquals(expected, out.path(key).asText(), key);
                assertEquals(expected, out.path(key + "Masked").asText(), key);
                assertEquals(SECRET_VALUE, out.path(key + "Cipher").asText());
                assertEquals(SECRET_VALUE, out.path(key + "_digest").asText());
            }
        }
    }

    @Test
    void hidesSecretsEvenWhenAliasIsMarkedAsANonValue() {
        for (String field : List.of("acct_name_cipher", "customerNameHash", "cardNoDigest", "apiKey", "token",
                "Authorization", "password", "secret", "cookie", "fileContent", "证件照", "短信验证码")) {
            assertEquals(SECRET_VALUE, masker.mask("status", field, "TEST_ONLY"), field);
            assertFalse(AgentSensitiveFields.permittedProjection(field));
        }
        assertEquals(SECRET_VALUE, masker.mask("mobile", "phone_cipher", "TEST_ONLY"));
        assertEquals(HIDDEN, masker.mask("customer_name", "phone", "13812345678"));
    }

    @Test
    void dynamicEncryptionCompanionsAndEmbeddedCredentialsAreProtected() throws Exception {
        for (String suffix : List.of("_cipher", "Digest", "Hash", "_masked")) {
            String body = json.writeValueAsString(Map.of("meta", Map.of("status", "TEST_ONLY", "status" + suffix, "other")));
            var safe = json.readTree((String) masker.mask("payload", "payload", body));
            assertEquals(HIDDEN, safe.at("/meta/status").asText(), suffix);
            assertFalse(safe.toString().contains("other"));
        }
        for (String raw : List.of("wh_agent_v1_SYNTHETIC", "wh_at_SYNTHETIC", "wh_pat_SYNTHETIC",
                "https://tester:SYNTHETIC@example.com", "<password>SYNTHETIC</password>", "--password SYNTHETIC")) {
            assertFalse(masker.mask("v", "v", raw).toString().contains("SYNTHETIC"));
        }
        assertFalse(masker.safeLabel("wh_agent_v1_SYNTHETIC"));
        assertEquals(SECRET_VALUE, masker.mask("value", "webhook", "SYNTHETIC"));
    }

    @Test
    void nestedArraysEmbeddedJsonNumbersAndDiagnosticFields() throws Exception {
        var nested = json.writeValueAsString(Map.of("agentIdentNo", "110101199001011234",
                "银行卡号", 6222021234568888L, "状态", "OK"));
        var raw = json.writeValueAsString(Map.of("data", List.of(Map.of("mobile", 13812345678L,
                "name", "张三", "token", Map.of("sub", "TOKEN-VALUE"), "requestBody", nested,
                "remark", "客户回电", "unclassified", "机密")),
                "code", "TIMEOUT", "amount", 342, "errorCode", "TEST-CUSTOM-123"));
        String clean = (String) masker.mask("value", "response_body", raw);
        for (String original : List.of("张三", "13812345678", "TOKEN-VALUE", "客户回电", "机密",
                "TEST-CUSTOM-123", "110101199001011234", "6222021234568888")) assertFalse(clean.contains(original));
        var response = json.readTree(clean);
        assertEquals("TIMEOUT", response.at("/code").asText());
        assertEquals(342, response.at("/amount").intValue());
        assertEquals("张**", response.at("/data/0/name").asText());
        assertEquals("138****5678", response.at("/data/0/mobile").asText());
        assertTrue(response.at("/data/0/requestBody").isTextual());
        assertEquals("************8888", json.readTree(response.at("/data/0/requestBody").asText()).path("银行卡号").asText());
        assertEquals(HIDDEN, response.at("/data/0/remark").asText());
        assertEquals(SECRET_VALUE, response.at("/data/0/token").asText());
    }

    @Test
    void freeTextAndUnknownKeysAreNeverPassedThroughAsUnparsedDocuments() throws Exception {
        for (String label : List.of("remarks", "备注", "customerNote", "memo", "errorMessage", "err_msg",
                "description", "postscriptRemark", "第三方错误描述", "fail_msg", "error_desc", "user_notes",
                "postscript", "rejectReason", "return_message", "补充说明")) {
            assertEquals(HIDDEN, masker.mask("value", label, "张三 13812345678 北京市某街道"), label);
        }
        assertEquals(HIDDEN, masker.mask("v", "v", "姓名：张三，手机 13812345678"));
        assertEquals(HIDDEN, masker.mask("data", "v", "prefix { \"secret\": \"value\" } suffix"));
        assertEquals(HIDDEN, masker.mask("v", "v", "Bearer TEST_ONLY"));
        assertEquals(HIDDEN, masker.mask("v", "v", "key=TEST_ONLY"));
        assertEquals(HIDDEN, masker.mask("v", "v", "TEST-CUSTOM-654"));
        String text = "回拨 13812345678 与 139-1234-4321，卡 6222 0212 3456 8888，证件 110101199001011234，a@example.com";
        assertEquals("回拨 138****5678 与 139****4321，卡 ******，证件 ******，a***@example.com", masker.mask("value", "value", text));
        assertEquals(HIDDEN, masker.mask("v", "v", "{\"13812345678\":\"safe\"}"));
        var combined = new AgentQueryMasker(List.of("\"code\":\"APPROVED\""));
        assertEquals(HIDDEN, combined.mask("payload", "payload", "{\"code\":\"APPROVED\"}"));
        String escaped = json.writeValueAsString("{\"mobile\":\"13812345678\"}");
        assertFalse(masker.mask("v", "v", escaped).toString().contains("13812345678"));
    }

    @Test
    void driverAliasesAndNestedAmountsCannotAuthorizeLongNumbers() throws Exception {
        assertEquals(HIDDEN, masker.mask("order_no", "order_no", "6222021234568888", false));
        assertEquals(SECRET_VALUE, masker.mask("amount", "amount", 6222021234568888L, false));
        assertEquals("138****5678", masker.mask("order_no", "order_no", "13812345678"));
        assertEquals(HIDDEN, masker.mask("alias", "alias", "张三", false));
        assertEquals("138****5678", masker.mask("amount", "amount", 13812345678L, false));
        for (String field : List.of("req_data", "respData", "request_content", "responseText", "req_msg", "content")) {
            assertEquals(HIDDEN, masker.mask("v", field, "张三"), field);
            var safe = json.readTree((String) masker.mask("v", field, "{\"amount\":13812345678,\"code\":\"OK\"}"));
            assertEquals(HIDDEN, safe.path("amount").asText(), field);
            assertEquals("OK", safe.path("code").asText(), field);
        }
    }

    @Test
    void masksInvalidOrOversizedCellsAndPreservesApprovedNumbers() throws Exception {
        String deep = "{\"a\":".repeat(18) + "true" + "}".repeat(18);
        String encoded = "{\"code\":\"TIMEOUT\"}";
        for (int i = 0; i < 3; i++) encoded = json.writeValueAsString(encoded);
        for (String bad : List.of("{\"secret\":", "{\"code\":1,\"code\":2}", "{} {}", deep, encoded,
                "[" + "true,".repeat(4096) + "false]", "张".repeat(22000))) {
            assertEquals(HIDDEN, masker.mask("payload", "payload", bad));
        }
        assertEquals(HIDDEN, masker.mask("a", "a", new byte[]{1, 2, 3}));
        assertEquals("******", masker.mask("v", "v", "1".repeat(65000)));
        assertEquals(HIDDEN, masker.mask("mobile", "mobile", "wrong"));
        assertNull(masker.mask("secret", "secret", null));
        assertEquals(12L, masker.mask("count", "count", 12L));
        assertEquals(13812345678L, masker.mask("amount", "amount", 13812345678L));
        assertEquals("6222021234568888", masker.mask("order_no", "order_no", "6222021234568888"));
        assertEquals("OK", masker.mask("status", "status", "OK"));
        assertEquals("138****5678", masker.mask("value", "value", 13812345678L));
        assertEquals("******", masker.mask("value", "value", 6222021234568888L));
        assertThrows(IllegalArgumentException.class, () -> new AgentQueryMasker(List.of("[")));
    }
}
