package cn.aslight.workhub.model.im;

/**
 * 建立关联、更新关联的返回（REQ-f28567e3 T-23a，Design 3.12）。
 * credential 是 WorkHub 发给对方 Agent 的关联凭据的明文，只在建立和重发凭据的那一次返回，由接入平台转交给对方 Agent；
 * 幂等地返回已有的一条、或只更新地址和对方凭据时为 null。库里只存它的摘要，对方弄丢了只能重发。
 * toString 不带 credential：返回对象进了日志或异常消息也不会把它带出去。
 */
public record ImAgentLinkResult(long linkId, String credential) {

    @Override
    public String toString() {
        return "ImAgentLinkResult[linkId=" + linkId + ", credential=***]";
    }
}
