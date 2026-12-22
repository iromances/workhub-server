package cn.aslight.workhub.controller.ticket;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.ticket.IterationTicketFilter;
import cn.aslight.workhub.model.ticket.TicketDashboardOverview;
import cn.aslight.workhub.model.ticket.TicketDashboardTrend;
import cn.aslight.workhub.service.ticket.TicketDashboardService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 巡检中心（REQ-8537152e，v1.16 前叫问题驾驶舱）：统计口径是迭代工单。
 * 读接口在工单中心的查看权限之外，另接受「Agent团队」下「巡检中心」菜单的权限码（v1.16）。
 */
@RestController
@RequestMapping("/api/iteration-tickets/dashboard")
public class TicketDashboardController {
    private final TicketDashboardService service;

    public TicketDashboardController(TicketDashboardService service) {
        this.service = service;
    }

    /** 当前未关闭工单按级别的数量与超时数量；includeReleased=true 时把已上线的工单也算作未关闭。 */
    @GetMapping("/overview")
    @PreAuthorize("hasAuthority('demand:ticket:view') or hasAuthority('agent:patrol-center:view')")
    public ApiResponse<TicketDashboardOverview> overview(
            @RequestParam(required = false) String businessLineCode,
            @RequestParam(required = false) String environmentCode,
            @RequestParam(required = false) String sourceType,
            @RequestParam(defaultValue = "false") boolean includeReleased,
            @RequestParam(required = false) String nature,
            @RequestParam(required = false) String handlingStatus,
            @RequestParam(defaultValue = "false") boolean overdue,
            @RequestParam(required = false) java.time.LocalDateTime asOf) {
        return ApiResponse.success(service.overview(IterationTicketFilter
                .dashboard(businessLineCode, environmentCode, sourceType, true, includeReleased)
                .withHandling(nature, handlingStatus, overdue, asOf)));
    }

    /** 近 N 天（默认 30，最多 90）每日新增、关闭、日末未关闭的工单数。 */
    @GetMapping("/trend")
    @PreAuthorize("hasAuthority('demand:ticket:view') or hasAuthority('agent:patrol-center:view')")
    public ApiResponse<TicketDashboardTrend> trend(
            @RequestParam(defaultValue = "30") int days,
            @RequestParam(required = false) String businessLineCode,
            @RequestParam(required = false) String environmentCode,
            @RequestParam(required = false) String sourceType,
            @RequestParam(defaultValue = "true") boolean includeReleased,
            @RequestParam(required = false) String nature,
            @RequestParam(required = false) String handlingStatus,
            @RequestParam(defaultValue = "false") boolean overdue,
            @RequestParam(required = false) java.time.LocalDateTime asOf) {
        return ApiResponse.success(service.trend(days, IterationTicketFilter
                .dashboard(businessLineCode, environmentCode, sourceType, false, includeReleased)
                .withHandling(nature, handlingStatus, overdue, asOf)));
    }
}
