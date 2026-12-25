package cn.aslight.workhub.model.im;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * 接入平台调 WorkHub「新建并绑定」的请求（REQ-f28567e3，Design 3.2）：POST /api/agent/integration/agents。
 * 按 agentId 幂等，重复调用返回第一次的结果。runMode 不传时取系统配置 agent.integration.defaultRunMode。
 */
public record ImAgentCreateRequest(@NotBlank @Size(max = 64) String agentId,
                                   @NotBlank @Size(max = 128) String agentName,
                                   @Size(max = 16) String runMode,
                                   @NotNull @Valid ImOwner owner,
                                   @NotNull @Valid ImAccess access) {
}
