package cn.aslight.workhub.model.ticket;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/** 页面手工新建迭代工单请求。 */
public record IterationTicketCreateRequest(
        @NotBlank(message = "工单标题不能为空") @Size(max = 300) String title,
        @Pattern(regexp = "P0|P1|P2|P3", message = "严重级别须为 P0/P1/P2/P3") String severity,
        @NotBlank(message = "业务线不能为空") @Size(max = 32) String businessLineCode,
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
        @Size(max = 128) String systemName) {
}
