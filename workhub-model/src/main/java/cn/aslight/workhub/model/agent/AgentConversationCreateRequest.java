package cn.aslight.workhub.model.agent;

import jakarta.validation.constraints.Size;

/** 新建会话请求（REQ-5e0a9e11）：标题可空，默认「新对话」。 */
public record AgentConversationCreateRequest(@Size(max = 200) String title) {
}
