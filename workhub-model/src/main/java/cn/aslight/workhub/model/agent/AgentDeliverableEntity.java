package cn.aslight.workhub.model.agent;

import java.time.LocalDateTime;

/** 对话交付物（REQ-5e0a9e11 v1.3）：工位目录内文件经 submit_deliverable 校验入库，按 SHA-256 去重存储。 */
public record AgentDeliverableEntity(String id, String agentId, String runId, String messageId,
                                     String filename, String contentType, long sizeBytes, String sha256,
                                     String description, byte[] content, String createdBy,
                                     LocalDateTime createdAt) {
}
