package cn.aslight.workhub.model.im;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 「更新接入密钥」的请求（REQ-f28567e3 T-21）：PUT /api/agent/integration/agents/{agentId}/access，请求 {gateway, token}。
 * token 必填；gateway 选填，不传或为空白时保持绑定原来的网关。密钥只用来调平台 /me 核对并加密入库，不回显；toString 不带密钥。
 */
public record ImAccessUpdateRequest(@Size(max = 255) String gateway,
                                    @NotBlank @Size(max = 512) String token) {

    @Override
    public String toString() {
        return "ImAccessUpdateRequest[gateway=" + gateway + ", token=***]";
    }
}
