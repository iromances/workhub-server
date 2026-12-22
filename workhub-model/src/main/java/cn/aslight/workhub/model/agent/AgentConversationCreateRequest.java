package cn.aslight.workhub.model.agent;

import jakarta.validation.constraints.Size;

/** 新建会话请求（REQ-5e0a9e11，REQ-a94537c5 扩展）：标题、模型与推理档位均可空，空则使用默认。 */
public record AgentConversationCreateRequest(@Size(max = 200) String title,
                                             @Size(max = 128) String model,
                                             @Size(max = 32) String reasoningLevel,
                                             @jakarta.validation.Valid AgentScope memoryScope) {
    public AgentConversationCreateRequest(String title, String model, String reasoningLevel) {
        this(title, model, reasoningLevel, null);
    }
    public AgentConversationCreateRequest(String title) {
        this(title, null, null);
    }
}
