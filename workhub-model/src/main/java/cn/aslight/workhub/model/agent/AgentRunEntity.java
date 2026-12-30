package cn.aslight.workhub.model.agent;

import java.time.LocalDateTime;

/**
 * 对话轮次（REQ-c051a911）：数字员工唯一的运行形态，必属于一个会话与一条员工消息。
 * specificationJson 保存 {@link AgentRunSpec}（本轮消息与授权范围快照）；toolToken 是本轮专属的工具令牌，
 * 只下发给本轮 CLI 进程，对话内工具据此定位“哪个员工的哪一轮”。
 * aiCredentialJson 是本轮实际使用的密钥来源快照（REQ-d3447596）：执行开始时写入，空值表示未解析、等同现状。
 */
public record AgentRunEntity(String id, String agentId, String triggerKey, String requestedBy,
                             String configurationJson, String specificationJson, String providerBindingJson,
                             String status, int stepCount, long elapsedMillis,
                             boolean cancelRequested, String ownerToken, LocalDateTime leaseUntil,
                             String externalHandle, String resultText, String errorMessage,
                             long version, LocalDateTime createdAt, LocalDateTime updatedAt,
                             String conversationId, String messageId, String toolToken,
                             String aiCredentialJson) {
    public AgentRunEntity(String id, String agentId, String triggerKey, String requestedBy,
                          String configurationJson, String specificationJson, String providerBindingJson,
                          String status, int stepCount, long elapsedMillis,
                          boolean cancelRequested, String ownerToken, LocalDateTime leaseUntil,
                          String externalHandle, String resultText, String errorMessage,
                          long version, LocalDateTime createdAt, LocalDateTime updatedAt,
                          String conversationId, String messageId, String toolToken) {
        this(id, agentId, triggerKey, requestedBy, configurationJson, specificationJson, providerBindingJson,
                status, stepCount, elapsedMillis, cancelRequested, ownerToken, leaseUntil, externalHandle,
                resultText, errorMessage, version, createdAt, updatedAt, conversationId, messageId, toolToken, null);
    }
}
