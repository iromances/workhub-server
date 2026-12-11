package cn.aslight.workhub.model.agent;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 会话消息视图（REQ-5e0a9e11）：员工消息的状态由关联轮次合成（REPLYING/COMPLETED/FAILED/STOPPED/INTERRUPTED），表内不单独保存。
 * 没有关联轮次的员工消息（早期任务轮次的回执文字）status 为 null。reportAvailable 表示本轮提交过正式报告（前端渲染报告卡片）；
 * deliverables 为该轮附件（可为空数组）。
 */
public record AgentMessageResponse(String id, String conversationId, String agentId, int ordinal, String role,
                                   String content, String runId, String status, boolean retryAllowed,
                                   boolean reportAvailable, String errorMessage,
                                   List<AgentDeliverableResponse> deliverables,
                                   LocalDateTime createdAt) {
}
