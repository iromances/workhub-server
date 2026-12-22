package cn.aslight.workhub.model.ticket;

import java.time.LocalDateTime;

/**
 * 迭代工单的闭环信息（REQ-8537152e）：确认、响应与解决时限、升级、关闭时间。
 * 没有配置通报策略的工单没有到期时间，升级级别恒为 0。
 */
public record TicketSlaInfo(
        LocalDateTime acknowledgedAt,
        String acknowledgedBy,
        LocalDateTime respondDueAt,
        LocalDateTime resolveDueAt,
        /** 0 未升级；1 响应超时，已通知备值班与业务负责人；2 解决超时，已通知平台负责人。 */
        int escalationLevel,
        LocalDateTime lastEscalatedAt,
        LocalDateTime closedAt,
        LocalDateTime firstSeenAt,
        String firstSeenSource,
        String initialSeverity,
        String peakSeverity, Long assessmentId) {
}
