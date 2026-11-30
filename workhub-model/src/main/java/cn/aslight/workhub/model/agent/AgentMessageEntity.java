package cn.aslight.workhub.model.agent;

import java.time.LocalDateTime;

/** 会话消息（REQ-5e0a9e11）：role 取 USER 或 ASSISTANT；ASSISTANT 的内容由轮次结束后的运行结果写入，run_id 指向最近一次运行（重发换运行不换消息）。 */
public record AgentMessageEntity(String id, String conversationId, String agentId, int ordinal, String role,
                                 String content, String runId, String requestKey, String createdBy,
                                 LocalDateTime createdAt) {
}
