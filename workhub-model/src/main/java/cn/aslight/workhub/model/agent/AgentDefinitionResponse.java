package cn.aslight.workhub.model.agent;

import java.time.LocalDateTime;

/**
 * 数字员工详情：配置之外只有归属、类型、启停与版本。员工级预警机器人地址已随员工级预警一并删除（REQ-33693caf）。
 * scheduleEnabled 表示是否有启用中的定时（REQ-d3447596）：有定时任务的平台数字员工在列表与对话页提示共用队列。
 */
public record AgentDefinitionResponse(String id, AgentConfiguration configuration, boolean enabled,
                                      String ownerName, String employeeType, boolean scheduleEnabled, long version,
                                      LocalDateTime createdAt, LocalDateTime updatedAt) {
}
