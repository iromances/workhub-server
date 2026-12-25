package cn.aslight.workhub.model.im;

/**
 * 建立关联的请求（REQ-f28567e3 T-23a，Design 3.12）：接入平台调「创建之后补关联」，或「创建并关联」时随请求带上的 link。
 * peerType 取 LOCAL、PLATFORM、EXTERNAL（不分大小写）；endpoint 是 WorkHub 直连调对方 Agent 的地址；
 * token 是对方 Agent 给 WorkHub 的凭据，只用来加密入库，不回显。
 * owner 是对方 Agent 背后的人（按发起人解析的三条规则对到 WorkHub 账号，权限跟他走），不传时取云端分身的归属人。
 * toString 不带 token：请求对象进了日志或异常消息也不会把它带出去。
 */
public record ImAgentLinkRequest(String peerAgentId, String peerAgentName, String peerType, String endpoint, String token,
                                 ImOwner owner) {

    @Override
    public String toString() {
        return "ImAgentLinkRequest[peerAgentId=" + peerAgentId + ", peerAgentName=" + peerAgentName + ", peerType=" + peerType
                + ", endpoint=" + endpoint + ", token=***, owner=" + owner + "]";
    }
}
