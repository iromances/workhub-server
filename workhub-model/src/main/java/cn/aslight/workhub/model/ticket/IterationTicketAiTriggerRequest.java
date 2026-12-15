package cn.aslight.workhub.model.ticket;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

/** 在工单详情页手动补触发某环节的 AI 自动能力（DEV / ACCEPTANCE / POST_RELEASE_CHECK）。 */
public record IterationTicketAiTriggerRequest(
        @NotNull(message = "版本号不能为空") @PositiveOrZero Long expectedVersion,
        @NotBlank(message = "阶段标识不能为空") String stage,
        @Size(max = 36) String agentId,
        @Size(max = 200) String branchName,
        @Size(max = 1000) String extraInstruction) {
}
