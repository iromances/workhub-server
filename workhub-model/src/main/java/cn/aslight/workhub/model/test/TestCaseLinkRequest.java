package cn.aslight.workhub.model.test;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * 用例挂到需求上（REQ-e28a2785）。{@code linkType} 是 {@code NEW}（这条用例是为这个需求新写的）或 {@code REUSE}（复用了已有的用例），留空按新写。
 */
public record TestCaseLinkRequest(@NotNull Long intakeId,
                                  @Size(max = 16) String linkType) {
}
