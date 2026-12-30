package cn.aslight.workhub.model.agent;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** 会话消息发送请求（REQ-5e0a9e11）：requestKey 提供幂等，重复提交返回同一结果。 */
public record AgentMessageSendRequest(@NotBlank @Size(min = 1, max = 12000) String content,
                                      @NotBlank @Size(max = 64) String requestKey,
                                      @Size(max = 8) String intent, @Size(max = 64) String targetRunId) {
    public AgentMessageSendRequest(String content, String requestKey) {
        this(content, requestKey, null, null);
    }
}
