package cn.aslight.workhub.controller.ticket;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.ops.signal.PatrolRequiredCheckEntity;
import cn.aslight.workhub.model.ticket.TicketRecheckModels.RecheckView;
import cn.aslight.workhub.model.ticket.TicketRecheckModels.TriggerRequest;
import cn.aslight.workhub.service.ticket.TicketRecheckService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 工单复查与基线回流（REQ-8537152e，T-12）：一张工单的复查情况、手动发起复查、把已关闭工单的签名提议为应检项。
 * 查看与发起复查沿用工单的权限，提议应检项沿用系统预警的权限，都不新增权限码。
 */
@RestController
@RequestMapping("/api/iteration-tickets")
public class TicketRecheckController {
    private final TicketRecheckService service;

    public TicketRecheckController(TicketRecheckService service) {
        this.service = service;
    }

    /** 一张工单的复查情况：轮次、通过与恢复时间、每一轮的结论，以及结案后的应检项提议有没有起草。 */
    @GetMapping("/{id}/rechecks")
    @PreAuthorize("hasAuthority('demand:ticket:view')")
    public ApiResponse<RecheckView> rechecks(@PathVariable Long id) {
        return ApiResponse.success(service.view(id));
    }

    /** 手动发起一轮复查：上一回因为没有可用的巡检员工没起来的，配好之后可以再试；其余情况同一触发点只起一次。 */
    @PostMapping("/{id}/rechecks")
    @PreAuthorize("hasAuthority('demand:ticket:operate')")
    public ApiResponse<?> trigger(@PathVariable Long id, @RequestBody(required = false) TriggerRequest request,
                                  Authentication auth) {
        if (request != null && request.expectedVersion() != null) {
            return ApiResponse.success(service.triggerManaged(id, request, auth.getName()));
        }
        return ApiResponse.success(service.triggerManually(id, request));
    }

    /** 把已上线、已关闭的巡检工单的签名提议为应检项：一律停用，等人在应检清单里确认后才生效。 */
    @PostMapping("/{id}/propose-check")
    @PreAuthorize("hasAuthority('ops:system-alert:create') or hasAuthority('ops:system-alert:manage')")
    public ApiResponse<PatrolRequiredCheckEntity> propose(@PathVariable Long id, Authentication auth) {
        return ApiResponse.success(service.backflow(id, auth.getName()));
    }
}
