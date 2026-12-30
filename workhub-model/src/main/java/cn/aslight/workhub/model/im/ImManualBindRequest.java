package cn.aslight.workhub.model.im;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 试点期管理员手工绑定的请求（REQ-f28567e3，Design 3.4，Q2 已确认做）：POST /api/agents/{agentId}/integration/bind-manual，
 * 请求 {gateway, token}。密钥只用来调平台 /me 核对并加密入库，不回显；toString 不带密钥。
 * 平台侧「新建即接入」（EXT-01）上线后停用这个接口。
 */
public record ImManualBindRequest(@NotBlank @Size(max = 255) String gateway,
                                  @NotBlank @Size(max = 512) String token) {

    @Override
    public String toString() {
        return "ImManualBindRequest[gateway=" + gateway + ", token=***]";
    }
}
