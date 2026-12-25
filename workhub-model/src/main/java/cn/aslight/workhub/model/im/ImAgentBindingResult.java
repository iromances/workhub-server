package cn.aslight.workhub.model.im;

/**
 * 「新建并绑定」「绑定已有」的返回（REQ-f28567e3，Design 3.2）。同一个 platformAgentId 重复调用时返回第一次的结果。
 * name 是数字员工在 WorkHub 里的名字；model 是解析后的完整模型标识；runMode 取 SERVER、LOCAL；status 是绑定状态。
 */
public record ImAgentBindingResult(String workhubAgentId, String name, String model, String runMode, String status) {
}
