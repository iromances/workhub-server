package cn.aslight.workhub.model.agent;

import java.time.LocalDateTime;

/** 数字员工详情：配置之外只有归属、启停与版本。员工级预警机器人地址已随员工级预警一并删除（REQ-33693caf）。 */
public record AgentDefinitionResponse(String id, AgentConfiguration configuration, boolean enabled,
                                      String ownerName, long version, LocalDateTime createdAt,
                                      LocalDateTime updatedAt) {
}
