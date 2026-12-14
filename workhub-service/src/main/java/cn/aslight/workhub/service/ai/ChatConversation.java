package cn.aslight.workhub.service.ai;

/**
 * REQ-5e0a9e11 T-04：对话轮次的 CLI 会话。与任务会话（{@link CliTaskConversation}）的差异：
 * 不传输出 schema、不要求写结果文件、无报告整理；文本增量与工具活动经 {@link Listener} 实时回调；
 * 会话标识（ZCode sessionId / Codex 线程标识）由执行器在轮次结束时取出经 finishChat 落库。
 */
public interface ChatConversation extends CliTaskConversation {
    /** 原生会话标识：create/resume 成功后非空；尚未建立或协议未返回时为 null。 */
    String sessionId();

    /** 最终回复文本：turn 完成（或等价终态）前调用抛 IllegalStateException。 */
    String resultText();

    /** resume 失败标记：执行器据此改走“新建会话 + 回放”兜底。 */
    boolean resumeFailed();

    /** 对话事件回调：文本快照（整段）、思维链快照与耗时、工具活动；实现不得抛出异常阻断协议读线程之外的逻辑。 */
    interface Listener {
        void delta(String text);

        void activity(String kind, String label, String detail);

        /** 模型思考过程整段快照及累计思考耗时（毫秒）；不支持或未启用思维链的通道无需回调。 */
        default void thinking(String text, long durationMillis) {
        }
    }
}
