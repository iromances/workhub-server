package cn.aslight.workhub.model.im;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * 接入平台调 WorkHub「新建并绑定」的请求（REQ-f28567e3，Design 3.2、3.12）：POST /api/agent/integration/agents。
 * 按 agentId 幂等，重复调用返回第一次的结果。runMode 只接受 SERVER（经接口建立的分身一律由 WorkHub 服务器运行，本地运行已不再提供），
 * 不传时取系统配置 agent.integration.defaultRunMode。
 *
 * <p>mode 选填（Design 3.12）：CREATE（默认）单纯创建；CREATE_AND_LINK 创建并关联，请求体带 link，关联凭据随响应的 link 返回，
 * 只在这一次给。带了 link 时 mode 必须是 CREATE_AND_LINK，不会被悄悄忽略。mode 的取值、link 的字段、对方 Agent 背后的人是否对得上账号
 * 都在服务里校验，在写任何东西之前。
 */
public record ImAgentCreateRequest(@NotBlank @Size(max = 64) String agentId,
                                   @NotBlank @Size(max = 128) String agentName,
                                   @Size(max = 16) String runMode,
                                   @NotNull @Valid ImOwner owner,
                                   @NotNull @Valid ImAccess access,
                                   @Size(max = 32) String mode,
                                   @Valid ImLinkRequest link) {
}
