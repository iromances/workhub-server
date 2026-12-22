package cn.aslight.workhub.model.ticket;

import java.util.List;
import java.util.Map;

/** 迭代工单分页列表响应（附各状态聚合计数）。 */
public record IterationTicketPageResponse(
        long total,
        int page,
        int pageSize,
        List<IterationTicketResponse> items,
        Map<String, Long> statusCounts,
        java.time.LocalDateTime asOf, String timeZone, String scopeVersion) {
    public IterationTicketPageResponse(long total, int page, int pageSize, List<IterationTicketResponse> items,
                                       Map<String, Long> statusCounts) {
        this(total, page, pageSize, items, statusCounts, null, IterationTicketFilter.ZONE, IterationTicketFilter.SCOPE_VERSION);
    }
}
