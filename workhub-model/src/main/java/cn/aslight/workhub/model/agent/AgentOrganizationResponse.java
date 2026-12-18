package cn.aslight.workhub.model.agent;

import java.util.List;

/** 员工的组织关系（REQ-2f35ccc2）：上级、下属与近期组织任务；editable 表示当前登录人能否添加下属与解除关系。 */
public record AgentOrganizationResponse(List<AgentRelationView> superiors, List<AgentRelationView> subordinates,
                                        List<AgentOrgTaskView> tasks, boolean editable) {
}
