package cn.aslight.workhub.service.im;

import cn.aslight.workhub.service.mcp.McpExternalOutputMasker;
import cn.aslight.workhub.service.mcp.McpGovernanceConfigService;
import cn.aslight.workhub.model.mcp.McpGovernanceConfigEntity;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * REQ-f28567e3 T-02：交回 IM 的结果脱敏与截断。脱敏不看强制脱敏开关，JSON 样式的文本不被重排，超过上限的文本截到上限并带提示。
 */
class ImResultMaskerTest {
    private static final String MOBILE = "13800138000";
    private static final String MOBILE_MASKED = "138****8000";
    private static final String ID_CARD = "110101199003071234";
    private static final String BANK_CARD = "6222021234567890123";
    private static final String BANK_CARD_MASKED = "*".repeat(15) + "0123";
    private static final String EMAIL = "zhangsan@example.com";
    private static final String EXTRA_PATTERN = "ORD-\\d{6}";
    private static final int LIMIT = 9000;
    private static final int KEEP = LIMIT - ImResultMasker.TRUNCATION_NOTICE.length();

    @Test
    void masksMobileIdCardBankCardEmailAndAdminRulesInAnyText() {
        String text = "联系人张三，手机 " + MOBILE + "，身份证 " + ID_CARD + "，\n"
                + "收款卡 " + BANK_CARD + "，邮箱 " + EMAIL + "，单号 ORD-123456，另一个单号 ORD-654321，\n"
                + "带横线的手机 138-0013-8000 和英文句子 a.b@example.com。";
        String masked = masker(false, EXTRA_PATTERN).mask(text);

        for (String secret : List.of(MOBILE, ID_CARD, BANK_CARD, EMAIL, "ORD-123456", "ORD-654321")) {
            assertFalse(masked.contains(secret), secret + "：" + masked);
        }
        assertEquals("联系人张三，手机 " + MOBILE_MASKED + "，身份证 110" + "*".repeat(11) + "1234，\n"
                + "收款卡 " + BANK_CARD_MASKED + "，邮箱 z***@example.com，单号 [MASKED]，另一个单号 [MASKED]，\n"
                + "带横线的手机 138-0013-8000 和英文句子 a***@example.com。", masked);
    }

    @Test
    void masksCredentialFragmentsToo() {
        String masked = masker(true, null).mask("配置如下 password=Test@123 token: abc123\n"
                + "还有 {\"apiKey\":\"sk-live-123\"} 和 Authorization: Bearer eyJhbGciOi.abc");

        for (String secret : List.of("Test@123", "abc123", "sk-live-123", "eyJhbGciOi.abc")) {
            assertFalse(masked.contains(secret), secret + "：" + masked);
        }
        assertTrue(masked.contains("[REDACTED]"), masked);
    }

    @Test
    void resultIsTheSameWhetherForceMaskExternalIsOnOrOff() {
        String text = "手机 " + MOBILE + "，身份证 " + ID_CARD + "，卡号 " + BANK_CARD + "，邮箱 " + EMAIL + "，单号 ORD-123456。";

        String switchOff = masker(false, EXTRA_PATTERN).mask(text);
        String switchOn = masker(true, EXTRA_PATTERN).mask(text);

        assertEquals(switchOn, switchOff);
        for (String secret : List.of(MOBILE, ID_CARD, BANK_CARD, EMAIL, "ORD-123456")) {
            assertFalse(switchOff.contains(secret), secret + "：" + switchOff);
        }
        assertTrue(switchOff.contains(BANK_CARD_MASKED) && switchOff.contains("[MASKED]"), switchOff);

        // 开关关着时，原有的脱敏入口会放过银行卡和管理员的规则；新的入口不会。结果相同不是因为开关没起作用
        McpGovernanceConfigService off = governance(false, EXTRA_PATTERN);
        String sample = "卡号 " + BANK_CARD + "，单号 ORD-123456";
        String throughOldEntry = new McpExternalOutputMasker(off).maskExternalResult(sample);
        assertEquals(sample, throughOldEntry);
        assertEquals("卡号 " + BANK_CARD_MASKED + "，单号 [MASKED]", new McpExternalOutputMasker(off).maskTextAlways(sample));
        assertEquals("卡号 " + BANK_CARD_MASKED + "，单号 [MASKED]", new McpExternalOutputMasker(governance(true, EXTRA_PATTERN)).maskTextAlways(sample));
    }

    @Test
    void textStartingWithBraceOrBracketGetsANoticeAndKeepsItsLayout() {
        ImResultMasker masker = masker(true, null);
        String json = "{\"name\":\"张三\",\"mobile\":\"" + MOBILE + "\",\"email\":\"" + EMAIL + "\","
                + "\"amount\":1.10,\"code\":\"007\",\"tags\":[\"a\",\"b\"]}";

        String masked = masker.mask(json);

        assertEquals(ImResultMasker.JSON_NOTICE + "\n"
                + "{\"name\":\"张三\",\"mobile\":\"" + MOBILE_MASKED + "\",\"email\":\"z***@example.com\","
                + "\"amount\":1.10,\"code\":\"007\",\"tags\":[\"a\",\"b\"]}", masked);
        assertEquals(2, masked.split("\n", -1).length, "没有被重新排版成多行");
        // 原有的入口会把它当 JSON 解析后重新输出，排版和数值写法都会变；这里没有被重排
        assertNotEquals(masked.substring(masked.indexOf('\n') + 1),
                new McpExternalOutputMasker(governance(true, null)).maskExternalResult(json));
        assertFalse(masked.contains(MOBILE) || masked.contains(EMAIL));

        assertEquals(ImResultMasker.JSON_NOTICE + "\n[{\"id\":1,\"mobile\":\"" + MOBILE_MASKED + "\"}]",
                masker.mask("[{\"id\":1,\"mobile\":\"" + MOBILE + "\"}]"));
        // 前面有空白、或者根本不是合法 JSON，也一样只加说明、按文本脱敏
        assertEquals(ImResultMasker.JSON_NOTICE + "\n  {\"a\":1,\"mobile\":\"139****5678\"}",
                masker.mask("  {\"a\":1,\"mobile\":\"13912345678\"}"));
        assertEquals(ImResultMasker.JSON_NOTICE + "\n{\"broken\": ", masker.mask("{\"broken\": "));
        assertEquals("花括号在中间 {\"mobile\":\"" + MOBILE_MASKED + "\"}", masker.mask("花括号在中间 {\"mobile\":\"" + MOBILE + "\"}"),
                "不是以括号开头的不加说明");
    }

    @Test
    void blankTextIsReturnedAsIs() {
        ImResultMasker masker = masker(true, null);
        assertNull(masker.mask(null));
        assertEquals("", masker.mask(""));
        assertEquals("  \n", masker.mask("  \n"));
    }

    @Test
    void textOverTheLimitIsCutToTheLimitWithTheNoticeAndShorterTextIsUntouched() {
        ImResultMasker masker = masker(true, null);
        String exactly = "字".repeat(LIMIT);
        String over = "字".repeat(LIMIT + 1);
        String wayOver = "字".repeat(LIMIT * 2 + 37);

        assertSame(exactly, masker.truncate(exactly, LIMIT));
        assertEquals("字".repeat(LIMIT - 1), masker.truncate("字".repeat(LIMIT - 1), LIMIT));
        assertEquals("字".repeat(LIMIT + 1), masker.truncate(over, LIMIT + 1), "上限放宽后不变");
        assertNull(masker.truncate(null, LIMIT));

        String cut = masker.truncate(over, LIMIT);
        assertEquals(LIMIT, cut.length());
        assertEquals("字".repeat(KEEP) + ImResultMasker.TRUNCATION_NOTICE, cut);
        assertEquals(cut, masker.truncate(wayOver, LIMIT), "超出的部分去掉，只留到上限");
        assertEquals("字".repeat(1000), masker.truncate("字".repeat(1000), LIMIT), "没超过上限的不变");
    }

    @Test
    void truncationNeverSplitsAnEmojiAndHandlesTinyLimits() {
        ImResultMasker masker = masker(true, null);
        String emoji = "\uD83D\uDE00";
        String text = "ab" + emoji + "cd";
        int notice = ImResultMasker.TRUNCATION_NOTICE.length();

        assertEquals("ab", masker.truncate(text, 3), "不把 emoji 从中间切开");
        assertEquals("ab" + emoji, masker.truncate(text, 4));
        assertEquals("a", masker.truncate(text, 1));
        assertEquals("字".repeat(notice), masker.truncate("字".repeat(1000), notice), "上限刚好放不下提示时只截断");
        assertEquals("字" + ImResultMasker.TRUNCATION_NOTICE,
                masker.truncate("字".repeat(1000), notice + 1), "刚好放得下提示时带提示");
        assertThrows(IllegalArgumentException.class, () -> masker.truncate(text, 0));
    }

    @Test
    void maskingHappensBeforeTruncationSoAHalfCutValueCannotEscape() {
        ImResultMasker masker = masker(false, null);
        // 截断点落在手机号中间，留下前 5 位
        String raw = "字".repeat(KEEP - 5) + MOBILE + "字".repeat(LIMIT);

        String result = masker.maskAndTruncate(raw, LIMIT);

        assertEquals(LIMIT, result.length());
        assertEquals("字".repeat(KEEP - 5) + "138**" + ImResultMasker.TRUNCATION_NOTICE, result);
        assertFalse(result.contains("13800"), result);
        // 如果先截断再脱敏，留下的半截手机号规则认不出来
        assertTrue(masker.mask(masker.truncate(raw, LIMIT)).contains("13800"));
        assertEquals(MOBILE_MASKED, masker.maskAndTruncate(MOBILE, LIMIT));
    }

    /** 项目里没有整体起 Spring 的测试，这里单独确认两个新组件能被容器建出来：脱敏器拿到原有的外部结果脱敏器，客户端走它的公开构造。 */
    @Test
    void springCanCreateTheMaskerAndTheClient() {
        McpGovernanceConfigService governance = governance(true, null);
        new ApplicationContextRunner()
                .withBean(McpGovernanceConfigService.class, () -> governance)
                .withUserConfiguration(McpExternalOutputMasker.class, ImResultMasker.class, ImAgentClient.class)
                .run(context -> {
                    assertNull(context.getStartupFailure(), String.valueOf(context.getStartupFailure()));
                    assertEquals("138****8000", context.getBean(ImResultMasker.class).mask(MOBILE));
                    assertNotNull(context.getBean(ImAgentClient.class));
                });
    }

    private static ImResultMasker masker(boolean forceMaskExternal, String extraPattern) {
        return new ImResultMasker(new McpExternalOutputMasker(governance(forceMaskExternal, extraPattern)));
    }

    private static McpGovernanceConfigService governance(boolean forceMaskExternal, String extraPattern) {
        McpGovernanceConfigService governance = mock(McpGovernanceConfigService.class);
        McpGovernanceConfigEntity entity = new McpGovernanceConfigEntity();
        entity.setForceMaskExternal(forceMaskExternal);
        when(governance.getEntity()).thenReturn(entity);
        when(governance.extraMaskPatterns()).thenReturn(extraPattern == null ? List.of() : List.of(extraPattern));
        return governance;
    }
}
