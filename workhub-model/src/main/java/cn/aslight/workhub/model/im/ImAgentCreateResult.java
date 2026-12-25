package cn.aslight.workhub.model.im;

/**
 * 接入平台调 WorkHub「新建并绑定」的返回（REQ-f28567e3，Design 3.2、3.12）。前五个字段与 {@link ImAgentBindingResult} 相同：
 * name 是数字员工在 WorkHub 里的名字；model 是解析后的完整模型标识；runMode 恒为 SERVER（本地运行已不再提供）；status 是绑定状态。
 * 同一个 platformAgentId 重复调用时返回第一次的结果。
 *
 * <p>link 是「创建并关联」时一并建立的那条关联 {linkId, credential}：credential 是 WorkHub 发给对方 Agent 的关联凭据，
 * 只在建立和重新启用的那一次返回，由接入平台转交给对方 Agent；单纯创建时为 null，对方 Agent 已关联过时只有 linkId。
 */
public record ImAgentCreateResult(String workhubAgentId, String name, String model, String runMode, String status,
                                  ImAgentLinkResult link) {
}
