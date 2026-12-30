package cn.aslight.workhub.service.agent;

import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentFailureReasonTest {
    private static final String RATE_LIMIT = "ZCode 对话执行失败；错误类型 rate_limit_error：Upstream rate limit exceeded, please retry later";

    @Test
    void theDeepestCauseIsAppendedToTheOuterSummary() {
        var error = new IllegalStateException("CLI 协议执行失败", new IllegalArgumentException(RATE_LIMIT));

        assertEquals("CLI 协议执行失败；原因：" + RATE_LIMIT, AgentFailureReason.describe(error),
                "批次和事件页从轮次的失败原因看问题，只写外层那一句就看不出是限流");
    }

    @Test
    void itSkipsIntermediateWrappersAndKeepsTheDeepestMessage() {
        var error = new IllegalStateException("外层", new RuntimeException("中间层", new IllegalStateException("最里层")));

        assertEquals("外层；原因：最里层", AgentFailureReason.describe(error));
    }

    @Test
    void anErrorWithoutACauseKeepsItsOwnMessageAndABlankOneFallsBackToTheClassName() {
        assertEquals("数据库不可用", AgentFailureReason.describe(new IllegalStateException("数据库不可用")));
        assertEquals("IllegalStateException", AgentFailureReason.describe(new IllegalStateException()));
    }

    @Test
    void aSummaryThatAlreadyContainsTheCauseIsNotRepeated() {
        assertEquals("预检失败：ZCode 内置 Provider 定义缺失",
                AgentFailureReason.describe("预检失败：ZCode 内置 Provider 定义缺失", new IOException("ZCode 内置 Provider 定义缺失")));
        assertEquals("CLI 预检失败，未启动本轮进程；原因：node:sqlite 不可用",
                AgentFailureReason.describe("CLI 预检失败，未启动本轮进程", new IOException("node:sqlite 不可用")));
        assertEquals("node:sqlite 不可用", AgentFailureReason.describe("  ", new IOException("node:sqlite 不可用")), "没有外层说明时只留原因");
        assertEquals("执行失败", AgentFailureReason.describe("  ", null));
    }

    @Test
    void theTextIsOneLineAndTruncated() {
        var error = new IllegalStateException("CLI 协议执行失败", new IllegalArgumentException("第一行\n第二行  " + "x".repeat(1200)));

        String reason = AgentFailureReason.describe(error);

        assertFalse(reason.contains("\n"), "多行压成一行");
        assertEquals(1001, reason.length());
        assertTrue(reason.endsWith("…"));
    }
}
