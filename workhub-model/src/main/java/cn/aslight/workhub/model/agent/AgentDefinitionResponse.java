package cn.aslight.workhub.model.agent;

import java.time.LocalDateTime;

/** alertWebhook 回显明文（与原任务规格的预警地址回显口径一致），未配置为 null。 */
public record AgentDefinitionResponse(String id, AgentConfiguration configuration, boolean enabled,
                                      String ownerName, long version, LocalDateTime createdAt,
                                      LocalDateTime updatedAt, String alertWebhook) {
}
