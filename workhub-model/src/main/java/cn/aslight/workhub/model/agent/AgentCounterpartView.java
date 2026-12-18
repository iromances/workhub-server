package cn.aslight.workhub.model.agent;

/** 对方员工的摘要（REQ-2f35ccc2）：组织任务视图里只用得到标识、名称与启停状态。 */
public record AgentCounterpartView(String agentId, String name, boolean enabled) {
}
