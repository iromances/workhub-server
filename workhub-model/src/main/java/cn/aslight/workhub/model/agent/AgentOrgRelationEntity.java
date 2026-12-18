package cn.aslight.workhub.model.agent;

import java.time.LocalDateTime;

/**
 * 数字员工之间的上下级汇报关系（REQ-2f35ccc2）：上级对下属，可限定业务线并附职责说明。
 * lineCode 为空串表示不限业务线；关系只说明责任分工，不进入员工自身的鉴权链路。
 */
public record AgentOrgRelationEntity(String id, String superiorAgentId, String subordinateAgentId,
                                     String lineCode, String duty, String createdBy,
                                     LocalDateTime createdAt, LocalDateTime updatedAt) {
    public boolean limited() { return lineCode != null && !lineCode.isEmpty(); }
}
