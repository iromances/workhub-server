package cn.aslight.workhub.model.agent;

import jakarta.validation.constraints.PositiveOrZero;

/** 页面上暂停或恢复员工的定时；指令与周期的内容修改只在对话里经 update_schedule 工具进行。 */
public record AgentScheduleUpdateRequest(@PositiveOrZero Long expectedVersion, boolean enabled) {
}
