package cn.aslight.workhub.model.im;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * IM 平台调 WorkHub「新建并绑定」的请求（REQ-f28567e3，Design 3.2）：POST /api/im/integration/agents。
 * 按 imAgentId 幂等，重复调用返回第一次的结果。runMode 不传时取系统配置 agent.im.defaultRunMode。
 */
public record ImAgentCreateRequest(@NotBlank @Size(max = 64) String imAgentId,
                                   @NotBlank @Size(max = 128) String imAgentName,
                                   @Size(max = 16) String runMode,
                                   @NotNull @Valid ImOwner owner,
                                   @NotNull @Valid ImAccess access) {
}
