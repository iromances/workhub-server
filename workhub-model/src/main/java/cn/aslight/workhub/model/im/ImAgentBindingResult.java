package cn.aslight.workhub.model.im;

/**
 * 「绑定已有」「更新接入密钥」的返回（REQ-f28567e3，Design 3.2）。「新建并绑定」的 {@link ImAgentCreateResult} 前五个字段与它相同，
 * 另多一个 link。name 是数字员工在 WorkHub 里的名字；model 是解析后的完整模型标识；runMode 恒为 SERVER（经接口建立的分身一律由
 * WorkHub 服务器运行，本地运行已不再提供）；status 是绑定状态。
 */
public record ImAgentBindingResult(String workhubAgentId, String name, String model, String runMode, String status) {
}
