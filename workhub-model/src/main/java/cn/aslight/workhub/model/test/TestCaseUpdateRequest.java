package cn.aslight.workhub.model.test;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;

/**
 * 修改用例（REQ-e28a2785）：整份表单加上页面读到时的版本。版本不一致说明别人改过，后端拒绝。
 */
public record TestCaseUpdateRequest(@NotNull Long expectedVersion,
                                    @Valid TestCaseForm form) {
}
