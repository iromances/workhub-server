package cn.aslight.workhub.model.agent;

import java.time.LocalDateTime;

/**
 * 会话列表项（REQ-5e0a9e11）：按最近活动倒序；running 表示是否有进行中的轮次，runId 为该轮运行 ID（无则 null）；
 * version 为会话乐观锁版本（删除会话须回传）；source 为会话来源（USER/SCHEDULE/INTAKE_DEV/ISSUE_FIX）。
 */
public record AgentConversationSummaryResponse(String id, String agentId, String title, boolean running, String runId,
                                               String lastSummary, String createdBy, String source,
                                               LocalDateTime createdAt, LocalDateTime updatedAt, long version) {
}
