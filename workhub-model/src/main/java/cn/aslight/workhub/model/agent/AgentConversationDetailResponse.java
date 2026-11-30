package cn.aslight.workhub.model.agent;

import java.time.LocalDateTime;

/** 会话详情（REQ-5e0a9e11）：消息按 ordinal 倒序分页（beforeOrdinal 向前翻页）。 */
public record AgentConversationDetailResponse(String id, String agentId, String title, String nativeSessionId,
                                              String cliType, String createdBy, LocalDateTime createdAt,
                                              LocalDateTime updatedAt, AgentConversationMessagesResponse messages) {
}
