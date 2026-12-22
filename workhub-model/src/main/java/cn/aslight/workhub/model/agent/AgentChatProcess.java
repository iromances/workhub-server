package cn.aslight.workhub.model.agent;

import java.time.Instant;
import java.util.List;

/** 普通会话公开视图。只传允许呈现的字段，不传内部事件键、输入数据或原始回执。 */
public final class AgentChatProcess {
    private AgentChatProcess() { }

    public record Step(String runId, String messageId, long seq, String stepId, long order,
                       String kind, String source, String status, String label, String tool,
                       Instant startedAt, Long durationMs, String resultSummary, String errorCode,
                       boolean truncated, String parentStepId) { }

    public record Summary(String runId, int toolCount, int summaryCount, boolean hasIssues,
                          boolean incomplete, long elapsedMillis, boolean hasMonitor) { }

    public record Page(String runId, String messageId, List<Step> steps, long nextAfter, long through,
                       boolean hasMore, boolean incomplete, String status, long elapsedMillis) { }
}
