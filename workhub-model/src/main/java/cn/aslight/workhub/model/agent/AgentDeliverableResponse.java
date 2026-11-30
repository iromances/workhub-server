package cn.aslight.workhub.model.agent;

import java.time.LocalDateTime;

/** 会话交付物视图（REQ-5e0a9e11 v1.3）：下载通道与附件卡片；字段与前端 AgentDeliverable 契约一致。 */
public record AgentDeliverableResponse(String id, String agentId, String runId, String messageId, String filename, String contentType,
                                       long sizeBytes, String sha256, String description, LocalDateTime createdAt) {
}
