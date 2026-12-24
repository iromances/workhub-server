package cn.aslight.workhub.model.im;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * IM 平台调 WorkHub「绑定已有数字员工」的请求（REQ-f28567e3，Design 3.2）：POST /api/im/integration/agents/{imAgentId}/bind。
 * 非公共员工要求 owner 就是员工的归属人；公共员工（开放到 IM 的）任何已对应的 IM 用户都可以发起。
 */
public record ImAgentBindRequest(@NotBlank @Size(max = 64) String workhubAgentId,
                                 @NotNull @Valid ImOwner owner,
                                 @NotNull @Valid ImAccess access) {
}
