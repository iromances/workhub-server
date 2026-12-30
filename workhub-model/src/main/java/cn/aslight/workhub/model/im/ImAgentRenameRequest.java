package cn.aslight.workhub.model.im;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/** 接入平台调 WorkHub「改名」的请求（REQ-f28567e3，Design 3.2）：PUT /api/agent/integration/agents/{agentId}，只改平台侧显示名。 */
public record ImAgentRenameRequest(@NotBlank @Size(max = 128) String agentName) {
}
