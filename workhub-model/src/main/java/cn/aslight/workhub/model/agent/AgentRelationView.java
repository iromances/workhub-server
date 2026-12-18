package cn.aslight.workhub.model.agent;

import java.util.List;

/**
 * 数字员工组织关系视图（REQ-2f35ccc2）：agentId、name、enabled 是对方员工；scopes 是这段关系的有效范围。
 * unrestricted 表示对方未限定授权范围；scopeAvailable 为假表示关系限定的业务线已不在对方当前授权范围内。
 */
public record AgentRelationView(String relationId, String agentId, String name, boolean enabled, String businessLineCode,
                                List<AgentScope> scopes, boolean unrestricted, boolean scopeAvailable, String duty) {
}
