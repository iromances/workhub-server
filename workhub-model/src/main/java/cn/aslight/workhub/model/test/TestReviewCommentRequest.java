package cn.aslight.workhub.model.test;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * 评审意见（REQ-e28a2785）。{@code caseId} 留空或 0 表示对整场评审提意见。
 */
public record TestReviewCommentRequest(Long caseId,
                                       @NotBlank @Size(max = 2000) String content) {
}
