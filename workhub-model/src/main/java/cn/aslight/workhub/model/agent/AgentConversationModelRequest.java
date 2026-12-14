package cn.aslight.workhub.model.agent;

import jakarta.validation.constraints.Size;

/** 设置会话级模型与推理档位覆盖（REQ-a94537c5）：仅 CLI 接入有效，空或空白表示恢复员工/AI 接入默认值。 */
public record AgentConversationModelRequest(@Size(max = 128) String model,
                                            @Size(max = 32) String reasoningLevel) {
}
