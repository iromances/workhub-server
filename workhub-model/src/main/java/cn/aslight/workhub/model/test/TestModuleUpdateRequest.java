package cn.aslight.workhub.model.test;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * 模块改名、调整顺序（REQ-e28a2785）。{@code expectedVersion} 是页面读到时的版本，不一致说明别人改过。
 */
public record TestModuleUpdateRequest(@NotBlank @Size(max = 128) String moduleName,
                                      Integer sortOrder,
                                      @NotNull Long expectedVersion) {
}
