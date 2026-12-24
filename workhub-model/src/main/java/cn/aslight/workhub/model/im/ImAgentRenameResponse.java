package cn.aslight.workhub.model.im;

/** 改名的返回（REQ-f28567e3，Design 3.2）：{imAgentId, imAgentName}。 */
public record ImAgentRenameResponse(String imAgentId, String imAgentName) {
}
