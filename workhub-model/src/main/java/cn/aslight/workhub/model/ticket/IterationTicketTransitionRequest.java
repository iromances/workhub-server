package cn.aslight.workhub.model.ticket;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;
import jakarta.validation.constraints.Size;

/**
 * 迭代工单阶段流转请求（REQ-2c66af44）。
 * 所有自动开关默认 false（手工模式），由用户在对应环节按需开启。
 */
public record IterationTicketTransitionRequest(
        @NotNull(message = "版本号不能为空") @PositiveOrZero Long expectedVersion,
        @NotBlank(message = "流转动作不能为空") String action,
        @Size(max = 32) String targetStatus,
        @Size(max = 2000) String note,
        // 阶段负责人
        @Size(max = 64) String devOwner,
        @Size(max = 64) String testOwner,
        @Size(max = 64) String acceptanceOwner,
        @Size(max = 64) String releaseOwner,
        // 开发阶段
        Boolean autoAiDev,
        @Size(max = 36) String devAgentId,
        @Size(max = 200) String repoName,
        @Size(max = 200) String branchName,
        @Size(max = 64) String commitSha,
        @Size(max = 500) String mrUrl,
        @Size(max = 4000) String devSummary,
        // 测试阶段（提测三项独立可选自动开关，默认均关闭）
        @Size(max = 64) String testEnvCode,
        Boolean autoAiReview,
        Boolean forceConfirm,
        Boolean autoCreateZentao,
        @Size(max = 500) String zentaoUrl,
        Boolean autoTriggerJenkins,
        @Size(max = 64) String jenkinsBindingId,
        @Size(max = 4000) String testSummary,
        // 验收阶段
        Boolean autoAiAcceptance,
        @Size(max = 36) String acceptanceAgentId,
        @Size(max = 4000) String acceptanceSummary,
        // 上线阶段
        Boolean autoPostReleaseCheck,
        @Size(max = 36) String releaseCheckAgentId,
        @Size(max = 128) String releaseVersion,
        @Size(max = 4000) String releaseSummary,
        // 仅关闭巡检单时显式确认，普通终止、重复单等不停止 ELK。
        Boolean resolveSignal) {
}
