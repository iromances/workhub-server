package cn.aslight.workhub.service.intake;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApprovalCodeRuleTest {

    @Test
    void check_shouldAcceptTwelveDigitCodeMatchingSubmittedDate() {
        assertNull(ApprovalCodeRule.check("202611060003", "2026/11/6 10:29"));
        assertNull(ApprovalCodeRule.check(" 202612020001 ", "2026/12/02 11:15"));
        assertNull(ApprovalCodeRule.check("202611190004", null));
        assertNull(ApprovalCodeRule.check("202611190004", "看不清"));
    }

    @Test
    void check_shouldAcceptWhenNothingWasRead() {
        assertNull(ApprovalCodeRule.check(null, "2026/11/6 10:29"));
        assertNull(ApprovalCodeRule.check("  ", "2026/11/6 10:29"));
    }

    @Test
    void check_shouldRejectThirteenDigitCodeAndSuggestTheLikelyValue() {
        String message = ApprovalCodeRule.check("2026110600003", "2026/11/6 10:29");

        assertEquals("审批编号识别为「2026110600003」，共 13 位，应为 12 位数字，未采用该编号。按规则推断可能为「202611060003」，"
                + "请对照截图核对后手工填写", message);
        assertFalse(message.contains("Codex CLI"));
    }

    @Test
    void suggest_shouldOnlyDropTheExtraZeroWhenTheDatePartIsTheSubmittedDate() {
        assertEquals("202611060003", ApprovalCodeRule.suggest("2026110600003", "2026/11/6 10:29"));
        assertEquals("202611100001", ApprovalCodeRule.suggest("2026111000001", "2026/11/10 08:56"));
        // 提交时间读丢、日期对不上、或末段不是以 0 开头时无法推断。
        assertNull(ApprovalCodeRule.suggest("2026110600003", null));
        assertNull(ApprovalCodeRule.suggest("2026110600003", "2026/11/7 10:29"));
        assertNull(ApprovalCodeRule.suggest("2026110610003", "2026/11/6 10:29"));
        assertNull(ApprovalCodeRule.suggest("202611060003", "2026/11/6 10:29"));
    }

    @Test
    void check_shouldRejectCodeThatDisagreesWithSubmittedTime() {
        assertEquals("审批编号识别为「202611070003」，前 8 位与提交时间「2026/11/6」不一致，未采用该编号。"
                + "请对照截图核对后手工填写审批编号", ApprovalCodeRule.check("202611070003", "2026/11/6 10:29"));
    }

    @Test
    void check_shouldRejectNonDigitOrWrongLengthCodes() {
        assertNull(ApprovalCodeRule.suggest("20261106000", "2026/11/6 10:29"));
        assertTrue(ApprovalCodeRule.check("20261106000", "2026/11/6 10:29").startsWith("审批编号识别为「20261106000」，共 11 位，应为 12 位数字"));
        assertTrue(ApprovalCodeRule.check("2026-1106-0003", "2026/11/6 10:29").startsWith("审批编号识别为「2026-1106-0003」，应为 12 位数字"));
        assertTrue(ApprovalCodeRule.check("THJTBL2026-(GSZG)-ZG-01", "2026/11/6 10:29").startsWith("审批编号识别为「THJTBL2026-(GSZG)-ZG-01」，应为 12 位数字"));
    }

    @Test
    void check_shouldIgnoreImpossibleSubmittedDate() {
        assertNull(ApprovalCodeRule.check("202611060003", "2026/13/40 10:29"));
        assertEquals("审批编号识别为「2026110600003」，共 13 位，应为 12 位数字，未采用该编号。请对照截图核对后手工填写审批编号",
                ApprovalCodeRule.check("2026110600003", "2026/13/40 10:29"));
    }

    @Test
    void check_shouldKeepMessageShortEnoughForTheSummaryColumn() {
        String message = ApprovalCodeRule.check("9".repeat(200), "2026/11/6 10:29");

        assertTrue(message.length() <= 255);
    }

    @Test
    void missingCode_shouldBeReportedAsFailureThatNeedsRetry() {
        assertTrue(ApprovalCodeRule.isMissing(null));
        assertTrue(ApprovalCodeRule.isMissing("  "));
        assertFalse(ApprovalCodeRule.isMissing("202611060003"));

        assertTrue(ApprovalCodeRule.MISSING_CODE_FAILURE.startsWith("未识别到审批编号"));
        assertTrue(ApprovalCodeRule.MISSING_CODE_FAILURE.endsWith("请重试识别"));
        assertFalse(ApprovalCodeRule.MISSING_CODE_FAILURE.contains("Codex CLI"));
        assertTrue(ApprovalCodeRule.MISSING_CODE_FAILURE.length() <= 255);
    }
}
