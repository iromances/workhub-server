package cn.aslight.workhub.model.ticket;

import java.time.LocalDateTime;
import java.util.List;

/** 巡检中心概览（REQ-8537152e，v1.16 前叫问题驾驶舱）：当前未关闭工单按级别的数量，以及其中响应超时、解决超时的数量。 */
public record TicketDashboardOverview(
        List<Severity> severities,
        long openTotal,
        long respondOverdueTotal,
        long resolveOverdueTotal,
        LocalDateTime asOf, String timeZone, String scopeVersion) {
    public TicketDashboardOverview(List<Severity> severities, long openTotal, long respondOverdueTotal,
                                   long resolveOverdueTotal, LocalDateTime asOf) {
        this(severities, openTotal, respondOverdueTotal, resolveOverdueTotal, asOf,
                IterationTicketFilter.ZONE, IterationTicketFilter.SCOPE_VERSION);
    }

    public record Severity(String severity, long openCount, long respondOverdue, long resolveOverdue) {
    }
}
