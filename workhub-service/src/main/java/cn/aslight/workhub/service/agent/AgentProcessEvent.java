package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.agent.AgentChatProcess;
import cn.aslight.workhub.model.agent.AgentEventEntity;
import cn.aslight.workhub.model.agent.AgentRunEntity;

import java.time.Instant;
import java.util.Set;
import java.util.UUID;

/** 仅存展示投影，字段均由适配器生成。轮次、消息和序号从可信的关联记录回填。 */
record AgentProcessEvent(String stepId, String kind, String source, String status, String label,
                         String tool, Instant startedAt, Long durationMs, String resultSummary,
                         String errorCode, boolean truncated, String parentStepId, long order) {
    static final String KIND = "CHAT_STEP";
    static final String INCOMPLETE = "proc:incomplete";
    static final int LIMIT = 1000;
    private static final Set<String> STATUSES = Set.of("QUEUED", "RUNNING", "SUCCEEDED", "FAILED", "DENIED", "CANCELLED", "UNKNOWN");

    static String id(char prefix) {
        return prefix + UUID.randomUUID().toString().replace("-", "");
    }

    static AgentProcessEvent note(String label, boolean summary, boolean truncated) {
        return new AgentProcessEvent(id(summary ? 's' : 'p'), summary ? "SUMMARY" : "PHASE",
                summary ? "MODEL" : "SYSTEM", "SUCCEEDED", label, null, Instant.now(), null,
                null, null, truncated, null, 0);
    }

    static AgentProcessEvent incomplete() {
        return new AgentProcessEvent("incomplete", "PHASE", "SYSTEM", "UNKNOWN", "部分过程未记录",
                null, null, null, null, "INCOMPLETE", true, null, 0);
    }

    AgentProcessEvent ordered(long ordinal) {
        return new AgentProcessEvent(stepId, kind, source, status, label, tool, startedAt, durationMs,
                resultSummary, errorCode, truncated, parentStepId, ordinal);
    }

    AgentChatProcess.Step view(AgentRunEntity run, AgentEventEntity event) {
        // 跳过不完整或不兼容的记录，不能让坏版本在客户端触发无限重连。
        if (stepId == null || stepId.isBlank() || label == null || label.isBlank()
                || order < 0 || order > event.ordinal() || status == null || !STATUSES.contains(status)
                || !validSource()) {
            throw new IllegalArgumentException("会话步骤格式无效");
        }
        return new AgentChatProcess.Step(run.id(), run.messageId(), event.ordinal(), stepId,
                order == 0 ? event.ordinal() : order, kind, source, status, label, tool,
                startedAt, durationMs, resultSummary, errorCode, truncated, parentStepId);
    }

    private boolean validSource() {
        return "SUMMARY".equals(kind) && "MODEL".equals(source)
                || "PHASE".equals(kind) && "SYSTEM".equals(source)
                || "TOOL".equals(kind) && ("WORKHUB_MCP".equals(source) || "CLI".equals(source));
    }
}
