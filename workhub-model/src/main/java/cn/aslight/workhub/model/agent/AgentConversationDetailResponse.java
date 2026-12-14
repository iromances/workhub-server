package cn.aslight.workhub.model.agent;

import java.time.LocalDateTime;

/** 会话详情（REQ-5e0a9e11，REQ-a94537c5 增模型与推理档位覆盖）：消息按 ordinal 倒序分页（beforeOrdinal 向前翻页）；version 为会话乐观锁版本。 */
public record AgentConversationDetailResponse(String id, String agentId, String title, String nativeSessionId,
                                              String cliType, String createdBy, String source,
                                              LocalDateTime createdAt, LocalDateTime updatedAt,
                                              AgentConversationMessagesResponse messages,
                                              long version,
                                              String model, String reasoningLevel) {
}
