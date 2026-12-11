package cn.aslight.workhub.model.agent;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

/**
 * alertWebhook：预警企微机器人地址。缺省（null）保持原值，空串清除，其余覆盖；
 * 只在选择了企微预警时使用，地址以密文保存。
 */
public record AgentSaveRequest(@PositiveOrZero Long expectedVersion,
                               @NotNull @Valid AgentConfiguration configuration,
                               @Size(max = 600) String alertWebhook) {
}
