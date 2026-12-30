package cn.aslight.workhub.model.test;

import jakarta.validation.constraints.NotNull;

/**
 * 停用、启用模块要带版本（REQ-e28a2785）。
 */
public record TestModuleStatusRequest(@NotNull Long expectedVersion) {
}
