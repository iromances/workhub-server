package cn.aslight.workhub.model.agent;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** 会话消息重发请求（REQ-5e0a9e11）：仅对最后一条已失败或已停止的员工回复生效。 */
public record AgentMessageRetryRequest(@NotBlank @Size(max = 64) String requestKey) {
}
