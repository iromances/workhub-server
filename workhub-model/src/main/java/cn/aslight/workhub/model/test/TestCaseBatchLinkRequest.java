package cn.aslight.workhub.model.test;

import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * 把一批已有用例挂到需求上（REQ-e28a2785）：「按系统复用」勾选后调用。
 */
public record TestCaseBatchLinkRequest(@NotNull Long intakeId,
                                       @NotEmpty @Size(max = 500) List<Long> caseIds,
                                       @Size(max = 16) String linkType) {
}
