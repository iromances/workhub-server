package cn.aslight.workhub.model.im;

import java.time.LocalDateTime;

/**
 * 数字员工的平台任务列表里的一项（REQ-f28567e3，Design 3.4）：GET /api/agents/{agentId}/integration/tasks。
 * triggerText 是这次 @ 的原文，截到 200 字；requesterDisplayName 是解析出的 WorkHub 账号的显示名，
 * 没对应上时是接入平台里的显示名；conversationId、runId 在发起轮次后才有值。
 */
public record ImTaskView(Long id, String platformTaskId, String platformGroupId, String platformGroupName, String requesterUserName,
                         String requesterDisplayName, String status, String triggerText, String modelUsed,
                         String conversationId, String runId, LocalDateTime createdAt, LocalDateTime acceptedAt,
                         LocalDateTime completedAt, String failureCode, String failureMessage) {
}
