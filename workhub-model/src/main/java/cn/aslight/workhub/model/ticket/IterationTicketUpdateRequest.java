package cn.aslight.workhub.model.ticket;

import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

/** 编辑迭代工单基础信息与阶段协作字段请求（乐观锁）。 */
public record IterationTicketUpdateRequest(
        @NotNull(message = "版本号不能为空") @PositiveOrZero Long expectedVersion,
        @Size(max = 300) String title,
        @Pattern(regexp = "P0|P1|P2|P3", message = "严重级别须为 P0/P1/P2/P3") String severity,
        @Size(max = 64) String environmentCode,
        @Size(max = 4000) String problemSummary,
        @Size(max = 12000) String evidenceSummary,
        @Size(max = 4000) String rootCause,
        @Size(max = 4000) String fixSuggestion,
        @Size(max = 64) String devOwner,
        @Size(max = 64) String testOwner,
        @Size(max = 64) String acceptanceOwner,
        @Size(max = 64) String releaseOwner,
        @Size(max = 200) String repoName,
        @Size(max = 200) String branchName,
        @Size(max = 64) String commitSha,
        @Size(max = 500) String mrUrl,
        @Size(max = 4000) String devSummary,
        @Size(max = 64) String testEnvCode,
        @Size(max = 4000) String testSummary,
        @Size(max = 4000) String acceptanceSummary,
        @Size(max = 128) String releaseVersion,
        @Size(max = 4000) String releaseSummary,
        @Size(max = 128) String systemName) {
}
