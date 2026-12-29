package cn.aslight.workhub.model.agent;

import java.time.LocalDateTime;
import java.util.List;

/** 可见范围与本轮过程一致。请求幂等键与内部租约不下发。 */
public record AgentChatFeedback(List<Input> inputs, String outcome, String reasonCode, String notice) {
    public record Input(String id, String runId, int ordinal, String sender, String content, String status,
                        LocalDateTime createdAt) {}
}
