package cn.aslight.workhub.model.agent;

import java.time.LocalDateTime;

/** 组织任务视图（REQ-2f35ccc2）：direction 为 SENT（该员工发出）或 RECEIVED（该员工收到）；runStatus 是关联轮次的原始状态。 */
public record AgentOrgTaskView(String id, String kind, String direction, AgentCounterpartView counterpart, AgentScope scope,
                               String title, String status, String runStatus, boolean overdue, boolean reportBack,
                               LocalDateTime createdAt, LocalDateTime finishedAt, String resultPreview, String conversationId) {
}
