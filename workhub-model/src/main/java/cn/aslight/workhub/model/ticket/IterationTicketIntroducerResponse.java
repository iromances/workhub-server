package cn.aslight.workhub.model.ticket;

/**
 * 迭代工单的「问题引入人」线索与核实结果（REQ-2c66af44 v2.2，巡检自动建单）。
 * 线索来自巡检报告问题的 introducer；带提交时平台经 GitLab 复核作者与提交时间并覆盖同名线索字段。
 */
public record IterationTicketIntroducerResponse(
        String repository,
        String file,
        Integer line,
        String commit,
        String committedAt,
        String authorName,
        String authorEmail,
        String relatedRequirement,
        String basis,
        /** 核实状态：VERIFIED（提交经 GitLab 复核）/ REPORTED（仅有报告值，未能复核）/ NONE（没有线索）。 */
        String attributionStatus,
        /** 作者对上的 WorkHub 账号；对不上为 null（此时工单不指派，只显示疑似引入人）。 */
        String matchedUserName,
        String matchedDisplayName) {
}
