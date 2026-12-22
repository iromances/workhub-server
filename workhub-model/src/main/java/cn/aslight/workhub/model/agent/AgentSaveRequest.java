package cn.aslight.workhub.model.agent;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

/** 保存数字员工的请求：配置版本做乐观锁。员工级预警机器人地址已随员工级预警一并删除（REQ-33693caf）。 */
public record AgentSaveRequest(@PositiveOrZero Long expectedVersion,
                               @NotNull @Valid AgentConfiguration configuration) {
}
