package cn.aslight.workhub.model.test;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 评审人对一条用例的结论（REQ-e28a2785）：{@code conclusion} 是 {@code PASS}（通过）或 {@code REJECT}（有问题）。
 */
public record TestReviewConclusionRequest(@NotBlank @Size(max = 16) String conclusion,
                                          @Size(max = 2000) String comment) {
}
