package cn.aslight.workhub.model.agent;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 会话消息视图（REQ-5e0a9e11）：员工消息的状态由关联运行合成（REPLYING/COMPLETED/FAILED/STOPPED/INTERRUPTED），表内不单独保存。
 * interaction/TASK 的消息前端渲染为任务轮次回执卡片；taskId 供停止与运行详情接口使用；deliverables 为该轮附件（可为空数组）。
 */
public record AgentMessageResponse(String id, String conversationId, String agentId, int ordinal, String role,
                                   String content, String runId, String status, boolean retryAllowed,
                                   String interaction, String taskId, String errorMessage,
                                   List<AgentDeliverableResponse> deliverables,
                                   LocalDateTime createdAt) {
}
