package cn.aslight.workhub.model.agent;

import java.time.LocalDateTime;

/** 数字员工会话（REQ-5e0a9e11）：一个会话对应 CLI 的一个原生会话；native_session_id 与 cli_type 在首个对话轮次结束后写入。 */
public record AgentConversationEntity(String id, String agentId, String title,
                                      String nativeSessionId, String cliType, long contextVersion,
                                      String createdBy, long version,
                                      LocalDateTime createdAt, LocalDateTime updatedAt) {
}
