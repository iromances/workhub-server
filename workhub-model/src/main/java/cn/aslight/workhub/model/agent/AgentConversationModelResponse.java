package cn.aslight.workhub.model.agent;

import java.time.LocalDateTime;

/** 会话模型与推理档位设置结果（REQ-a94537c5）。 */
public record AgentConversationModelResponse(String id, String model, String reasoningLevel,
                                             LocalDateTime updatedAt, long version) {
}
