package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.mcp.security.ServerFileContentMasker;

/**
 * 写给使用者看的失败原因：外层说明，加上 cause 链最里层的消息。协议失败这类场景里外层只是一句固定文案
 * （“CLI 协议执行失败”），真实原因挂在 cause 上；轮次的失败原因、批次和事件页都只取最外层这一句，
 * 不把根因带出来，使用者看到的就只有“执行失败”（2026-12-27 模型上游限流时批次里全是这一句）。
 */
final class AgentFailureReason {
    /** 轮次表的 error_message 存 2000 字符（{@code AgentRunStore#finish} 再截一次），这里留出余量。 */
    private static final int MAX_LENGTH = 1000;

    private AgentFailureReason() {
    }

    /** 外层说明取异常自己的消息，没有消息时用类名。 */
    static String describe(Throwable error) {
        Throwable root = root(error);
        return compose(error.getMessage() == null || error.getMessage().isBlank() ? error.getClass().getSimpleName() : error.getMessage(),
                root == error ? null : root.getMessage());
    }

    /** 外层说明由调用方给（例如 CLI 启动前的预检失败），原因取 cause 链的最里层。 */
    static String describe(String summary, Throwable cause) {
        return compose(summary, cause == null ? null : root(cause).getMessage());
    }

    private static Throwable root(Throwable error) {
        Throwable root = error;
        while (root.getCause() != null && root.getCause() != root) root = root.getCause();
        return root;
    }

    /** 外层已经包含原因时不重复；过掩码器、压成一行并截断。 */
    private static String compose(String summary, String cause) {
        String text = summary == null ? "" : summary.strip();
        if (cause != null && !cause.isBlank() && !text.contains(cause)) text = text.isEmpty() ? cause : text + "；原因：" + cause;
        if (text.isEmpty()) return "执行失败";
        text = new ServerFileContentMasker().mask(text).replaceAll("\\s+", " ").trim();
        return text.length() <= MAX_LENGTH ? text : text.substring(0, MAX_LENGTH) + "…";
    }
}
