package cn.aslight.workhub.controller.ticket;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.ticket.TicketDashboardOverview;
import cn.aslight.workhub.model.ticket.TicketDashboardTrend;
import cn.aslight.workhub.service.ticket.TicketDashboardService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 问题驾驶舱（REQ-8537152e）：统计口径是迭代工单，沿用工单的查看权限。 */
@RestController
@RequestMapping("/api/iteration-tickets/dashboard")
public class TicketDashboardController {
    private final TicketDashboardService service;

    public TicketDashboardController(TicketDashboardService service) {
        this.service = service;
    }

    /** 当前未关闭工单按级别的数量与超时数量；includeReleased=true 时把已上线的工单也算作未关闭。 */
    @GetMapping("/overview")
    @PreAuthorize("hasAuthority('demand:ticket:view')")
    public ApiResponse<TicketDashboardOverview> overview(
            @RequestParam(required = false) String businessLineCode,
            @RequestParam(required = false) String environmentCode,
            @RequestParam(required = false) String sourceType,
            @RequestParam(defaultValue = "false") boolean includeReleased) {
        return ApiResponse.success(service.overview(businessLineCode, environmentCode, sourceType, includeReleased));
    }

    /** 近 N 天（默认 30，最多 90）每日新增、关闭、日末未关闭的工单数。 */
    @GetMapping("/trend")
    @PreAuthorize("hasAuthority('demand:ticket:view')")
    public ApiResponse<TicketDashboardTrend> trend(
            @RequestParam(defaultValue = "30") int days,
            @RequestParam(required = false) String businessLineCode,
            @RequestParam(required = false) String environmentCode,
            @RequestParam(required = false) String sourceType) {
        return ApiResponse.success(service.trend(days, businessLineCode, environmentCode, sourceType));
    }
}
