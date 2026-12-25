package cn.aslight.workhub.model.im;

import jakarta.validation.constraints.Size;

/**
 * 更新关联的请求（REQ-f28567e3 T-23a，Design 3.12）：PUT /api/agent/integration/agents/{agentId}/links/{linkId}。
 * endpoint、token 选填，不传或为空白时保持原值；rotateCredential 为 true 时重发一张新的关联凭据，旧的立即作废。
 * 三样至少要提供一样（只重发凭据时前两样可以都不传），由关联服务校验。token 只用来加密入库，不回显；toString 不带它。
 */
public record ImLinkUpdateRequest(@Size(max = 255) String endpoint,
                                  @Size(max = 512) String token,
                                  Boolean rotateCredential) {

    @Override
    public String toString() {
        return "ImLinkUpdateRequest[endpoint=" + endpoint + ", token=***, rotateCredential=" + rotateCredential + "]";
    }
}
