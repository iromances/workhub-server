package cn.aslight.workhub.model.test;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * 改用例状态（REQ-e28a2785）：草稿、评审中、已评审、废弃之间按规则流转。
 */
public record TestCaseStatusRequest(@NotBlank @Size(max = 16) String status,
                                    @NotNull Long expectedVersion) {
}
