package cn.aslight.workhub.model.test;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;

import java.util.List;

/**
 * 发起用例评审（REQ-e28a2785）：挑一批用例、请一到十位评审人。
 */
public record TestReviewCreateRequest(@NotBlank @Size(max = 200) String title,
                                      @NotEmpty @Size(max = 500) List<Long> caseIds,
                                      @NotEmpty @Size(min = 1, max = 10) List<@NotBlank @Size(max = 64) String> reviewers) {
}
