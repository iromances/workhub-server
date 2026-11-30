package cn.aslight.workhub.model.agent;

import java.time.LocalDateTime;

/** interaction 区分任务轮次（TASK，现状不变）与对话轮次（CHAT，REQ-5e0a9e11）；对话轮次回填 conversation_id/message_id。 */
public record AgentRunEntity(String id, String taskId, String agentId, String triggerKey,
                             String requestedBy, String configurationJson, String specificationJson, String providerBindingJson,
                             String status, int stepCount, long elapsedMillis,
                             boolean cancelRequested, String ownerToken, LocalDateTime leaseUntil,
                             String externalHandle, String resultText, String errorMessage,
                             long version, LocalDateTime createdAt, LocalDateTime updatedAt,
                             String interaction, String conversationId, String messageId) {
}
