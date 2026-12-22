package cn.aslight.workhub.model.agent;

import java.time.LocalDateTime;

/**
 * 数字员工定义。配置版本 version 随配置与启停递增；定时单独计版本 scheduleVersion（对话里经工具调整、页面上暂停恢复），
 * 两把乐观锁互不干扰。schedule* 的默认值即“手动、无定时”。员工级预警机器人地址已随员工级预警一并删除（REQ-33693caf）。
 */
public record AgentDefinitionEntity(String id, String name, String configurationJson,
                                    boolean enabled, String ownerName, long version,
                                    LocalDateTime createdAt, LocalDateTime updatedAt,
                                    String scheduleMode, String cronExpression, String zoneId,
                                    String misfirePolicy, boolean scheduleEnabled, LocalDateTime nextRunAt,
                                    String scheduleInstruction, LocalDateTime lastScheduledAt, long scheduleVersion) {
    public AgentDefinitionEntity(String id, String name, String configurationJson, boolean enabled, String ownerName,
                                 long version, LocalDateTime createdAt, LocalDateTime updatedAt) {
        this(id, name, configurationJson, enabled, ownerName, version, createdAt, updatedAt,
                "MANUAL", null, "Asia/Shanghai", "RUN_ONCE", false, null, null, null, 0);
    }

    /** 只替换配置与版本（员工配置保存、启停），定时字段保持原值。 */
    public AgentDefinitionEntity withConfiguration(String configurationJson, boolean enabled, long version, LocalDateTime updatedAt) {
        return new AgentDefinitionEntity(id, name, configurationJson, enabled, ownerName, version, createdAt, updatedAt,
                scheduleMode, cronExpression, zoneId, misfirePolicy, scheduleEnabled, nextRunAt,
                scheduleInstruction, lastScheduledAt, scheduleVersion);
    }

    /** 写入定时后的定义：调度字段与定时版本取新值，其余不变。 */
    public AgentDefinitionEntity withSchedule(AgentScheduleRequest schedule, String instruction, LocalDateTime nextRunAt,
                                              long scheduleVersion, LocalDateTime updatedAt) {
        return new AgentDefinitionEntity(id, name, configurationJson, enabled, ownerName, version, createdAt, updatedAt,
                schedule.mode(), schedule.cronExpression(), schedule.zoneId(), schedule.misfirePolicy(), schedule.enabled(), nextRunAt,
                instruction, lastScheduledAt, scheduleVersion);
    }
}
