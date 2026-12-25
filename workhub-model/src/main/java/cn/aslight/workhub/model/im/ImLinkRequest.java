package cn.aslight.workhub.model.im;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 接入平台报文里的 link（REQ-f28567e3 T-23a，Design 3.12）：「创建并关联」时随 POST /api/agent/integration/agents 的请求体带上，
 * 或创建之后补关联时作为 POST /agents/{agentId}/links 的请求体。字段名按 Design 3.12，与对外文档一致。
 *
 * <p>agentId、name 是对方 Agent 的编号和名称（接入平台那边的编号，不是 WorkHub 数字员工编号）；type 是 LOCAL（本地）、PLATFORM（平台内）、
 * EXTERNAL（平台外），不分大小写；endpoint 是对方 Agent 接收消息的地址，WorkHub 直连调它；token 是对方给 WorkHub 的凭据，
 * 只用来加密入库，不回显。owner 是对方 Agent 背后的人，按发起人解析的三条规则对到 WorkHub 账号（权限跟他走），不传时取云端分身的归属人。
 *
 * <p>这里的 Bean Validation 只在接口层挡明显不合规格的字段；规则本身在关联服务里（{@link #toRequest()} 换算成它的请求），
 * 不走接口的调用方也躲不开。toString 不带 token。
 */
public record ImLinkRequest(@NotBlank @Size(max = 64) String agentId,
                            @NotBlank @Size(max = 128) String name,
                            @NotBlank @Size(max = 16) String type,
                            @NotBlank @Size(max = 255) String endpoint,
                            @NotBlank @Size(max = 512) String token,
                            @Valid ImOwner owner) {

    /** 换算成关联服务的请求：报文里的 agentId、name、type，在关联表里叫 peer。 */
    public ImAgentLinkRequest toRequest() {
        return new ImAgentLinkRequest(agentId, name, type, endpoint, token, owner);
    }

    @Override
    public String toString() {
        return "ImLinkRequest[agentId=" + agentId + ", name=" + name + ", type=" + type + ", endpoint=" + endpoint
                + ", token=***, owner=" + owner + "]";
    }
}
