package cn.aslight.workhub.model.agent;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

/**
 * 保存数字员工的请求：配置版本做乐观锁。员工级预警机器人地址已随员工级预警一并删除（REQ-33693caf）。
 * employeeType 是员工类型 PRIVATE / PLATFORM（REQ-d3447596）：创建时不传即私有员工，保存时不传即保持原值；
 * 设为平台数字员工仅限持 agent:manage 的管理员。
 */
public record AgentSaveRequest(@PositiveOrZero Long expectedVersion,
                               @NotNull @Valid AgentConfiguration configuration,
                               String employeeType) {
    public AgentSaveRequest(Long expectedVersion, AgentConfiguration configuration) {
        this(expectedVersion, configuration, null);
    }
}
