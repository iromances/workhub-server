package cn.aslight.workhub.model.agent;

/** 一次对话轮次的发送/重发结果（REQ-5e0a9e11）：用户消息、空的员工消息与排队中的运行。 */
public record AgentConversationTurnResponse(AgentMessageResponse userMessage, AgentMessageResponse assistantMessage,
                                            AgentRunResponse run) {
}
