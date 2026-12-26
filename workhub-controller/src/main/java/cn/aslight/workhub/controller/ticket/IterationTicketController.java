package cn.aslight.workhub.controller.ticket;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.ticket.*;
import cn.aslight.workhub.service.ticket.IterationTicketService;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.Map;

/**
 * 需求管理 · 迭代工单控制器（REQ-2c66af44）。
 * 统一管理来自数字员工会话按需建单与页面手工建单的迭代工单全流程（开发/测试/验收/上线）。
 */
@RestController
@RequestMapping("/api/iteration-tickets")
public class IterationTicketController {
    private final IterationTicketService service;

    public IterationTicketController(IterationTicketService service) {
        this.service = service;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('demand:ticket:view')")
    public ApiResponse<IterationTicketPageResponse> list(
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String businessLineCode,
            @RequestParam(required = false) String environmentCode,
            @RequestParam(required = false) String systemName,
            @RequestParam(required = false) String severity,
            @RequestParam(required = false) String sourceType,
            @RequestParam(required = false) String owner,
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String devOwner,
            @RequestParam(required = false) Boolean devUnassigned,
            @RequestParam(defaultValue = "false") boolean openOnly,
            @RequestParam(defaultValue = "false") boolean includeReleased,
            @RequestParam(required = false) String nature,
            @RequestParam(required = false) String handlingStatus,
            @RequestParam(defaultValue = "false") boolean overdue,
            @RequestParam(required = false) java.time.LocalDateTime asOf,
            @RequestParam(required = false) Long ticketId,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        var filter = new IterationTicketFilter(businessLineCode, environmentCode, systemName, severity, sourceType,
                owner, keyword, devOwner, Boolean.TRUE.equals(devUnassigned), openOnly, includeReleased)
                .withHandling(nature, handlingStatus, overdue, asOf);
        return ApiResponse.success(service.list(status, filter, ticketId, page, pageSize));
    }

    @GetMapping("/dashboard/options")
    @PreAuthorize("hasAuthority('demand:ticket:view') or hasAuthority('agent:patrol-center:view')")
    public ApiResponse<TicketDashboardOptions> dashboardOptions() {
        return ApiResponse.success(service.dashboardOptions());
    }

    @GetMapping("/options")
    @PreAuthorize("hasAuthority('demand:ticket:view')")
    public ApiResponse<IterationTicketOptionsResponse> options() {
        return ApiResponse.success(service.options());
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('demand:ticket:view')")
    public ApiResponse<IterationTicketResponse> detail(@PathVariable Long id) {
        return ApiResponse.success(service.detail(id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('demand:ticket:create')")
    public ApiResponse<IterationTicketResponse> create(@Valid @RequestBody IterationTicketCreateRequest request,
                                                       Authentication auth) {
        return ApiResponse.success(service.createManual(request, auth.getName()));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('demand:ticket:operate')")
    public ApiResponse<IterationTicketResponse> update(@PathVariable Long id,
                                                       @Valid @RequestBody IterationTicketUpdateRequest request,
                                                       Authentication auth) {
        return ApiResponse.success(service.update(id, request, auth.getName()));
    }

    @PostMapping("/{id}/transition")
    @PreAuthorize("hasAuthority('demand:ticket:operate')")
    public ApiResponse<IterationTicketResponse> transition(@PathVariable Long id,
                                                           @Valid @RequestBody IterationTicketTransitionRequest request,
                                                           Authentication auth) {
        return ApiResponse.success(service.transition(id, request, auth.getName()));
    }

    /** REQ-8537152e：确认工单。确认不改变主状态，只记录确认时间与人，响应超时的升级到此为止。 */
    @PostMapping("/{id}/acknowledge")
    @PreAuthorize("hasAuthority('demand:ticket:operate')")
    public ApiResponse<IterationTicketResponse> acknowledge(@PathVariable Long id,
                                                            @Valid @RequestBody TicketAcknowledgementRequest body,
                                                            Authentication auth) {
        if (body.assessmentVersion() == null && body.requestId() == null && body.nextAction() == null && body.nextUpdateAt() == null) {
            return ApiResponse.success(service.acknowledge(id, body.expectedVersion().longValue(), auth.getName()));
        }
        return ApiResponse.success(service.acknowledgeManaged(id, body, auth.getName()));
    }

    @PostMapping("/{id}/submit-test/review")
    @PreAuthorize("hasAuthority('demand:ticket:operate')")
    public ApiResponse<IterationTicketResponse> submitTestReview(@PathVariable Long id,
                                                                 @RequestBody Map<String, Long> body,
                                                                 Authentication auth) {
        Long version = body == null ? null : body.get("expectedVersion");
        if (version == null) throw new IllegalArgumentException("版本号不能为空");
        return ApiResponse.success(service.runSubmitTestReview(id, version, auth.getName()));
    }

    @PostMapping("/{id}/ai-trigger")
    @PreAuthorize("hasAuthority('demand:ticket:operate')")
    public ApiResponse<IterationTicketResponse> triggerAiStage(@PathVariable Long id,
                                                               @Valid @RequestBody IterationTicketAiTriggerRequest request,
                                                               Authentication auth) {
        return ApiResponse.success(service.triggerAiStage(id, request, auth.getName()));
    }
}
