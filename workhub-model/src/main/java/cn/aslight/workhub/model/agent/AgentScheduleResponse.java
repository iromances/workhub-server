package cn.aslight.workhub.model.agent;

import java.time.LocalDateTime;

/** 员工定时（REQ-c051a911）：每个员工至多一个；version 是定时乐观锁版本（暂停/恢复须回传）。 */
public record AgentScheduleResponse(String mode, String cronExpression, String zoneId, String misfirePolicy,
                                    boolean enabled, String instruction, LocalDateTime nextRunAt,
                                    LocalDateTime lastScheduledAt, long version) {
}
