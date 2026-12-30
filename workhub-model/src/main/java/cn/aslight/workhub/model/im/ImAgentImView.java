package cn.aslight.workhub.model.im;

/**
 * 数字员工的 Agent 接入状态（REQ-f28567e3，Design 3.4）。GET /api/agents/{agentId}/integration、PUT /integration/shared、POST /integration/bind-manual 都返回它。
 * 没有绑定（或绑定已随删除同步作废）时 bound 为 false、binding 为 null，照常返回而不是 404：前端用 404 判断「后端还没升级」。
 */
public record ImAgentImView(String agentId, String agentName, boolean shared, boolean bound, ImBindingDetailView binding) {
}
