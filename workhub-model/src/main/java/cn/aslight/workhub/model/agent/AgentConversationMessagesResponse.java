package cn.aslight.workhub.model.agent;

import java.util.List;

/** 会话消息倒序分页（REQ-5e0a9e11）：beforeOrdinal 向前翻页，hasMore 表示还有更早的消息。 */
public record AgentConversationMessagesResponse(List<AgentMessageResponse> items, boolean hasMore) {
}
