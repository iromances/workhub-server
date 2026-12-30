package cn.aslight.workhub.controller.ops;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.ops.grading.PatrolMetrics;
import cn.aslight.workhub.service.ops.grading.PatrolAction;
import cn.aslight.workhub.service.ops.grading.PatrolEvaluation;
import cn.aslight.workhub.service.ops.grading.PatrolHandlingService;
import cn.aslight.workhub.service.ops.grading.PatrolQueryService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import java.util.List;

/** 原菜单下的处置队列。方法权限校验之后，服务端继续核对业务范围、值班身份、版本和来源。 */
@RestController
@RequestMapping("/api/ops/patrol-assessments")
public class PatrolAssessmentController {
    private static final String READ = "hasAnyAuthority('demand:ticket:view','ops:system-alert:view',"
            + "'ops:system-alert:manage','agent:signal-incident:view')";
    private final PatrolQueryService queries;
    private final PatrolHandlingService actions;

    public PatrolAssessmentController(PatrolQueryService queries, PatrolHandlingService actions) {
        this.queries = queries;
        this.actions = actions;
    }

    @GetMapping
    @PreAuthorize(READ)
    public ApiResponse<PatrolQueryService.Page> list(@RequestParam(required = false) String businessLineCode,
                                                    @RequestParam(required = false) String environmentCode,
                                                    @RequestParam(required = false) String severity,
                                                    @RequestParam(required = false) String handlingStatus,
                                                    @RequestParam(required = false) String nature,
                                                    @RequestParam(defaultValue = "false") boolean mine,
                                                    @RequestParam(defaultValue = "false") boolean includeClosed,
                                                    @RequestParam(defaultValue = "false") boolean overdue,
                                                    @RequestParam(required = false) Long ticketId,
                                                    @RequestParam(required = false) Long incidentId,
                                                    @RequestParam(required = false) String lane,
                                                    @RequestParam(required = false) List<Long> incidentIds,
                                                    @RequestParam(defaultValue = "1") int page,
                                                    @RequestParam(defaultValue = "20") int pageSize, Authentication auth) {
        return ApiResponse.success(queries.page(new PatrolQueryService.Query(businessLineCode, environmentCode, severity,
                handlingStatus, nature, mine, includeClosed, overdue, ticketId, incidentId, page, pageSize, lane, incidentIds), auth.getName()));
    }

    @GetMapping("/ticket-severities")
    @PreAuthorize("hasAuthority('demand:ticket:view')")
    public ApiResponse<List<PatrolQueryService.TicketSeverity>> ticketSeverities(
            @RequestParam List<Long> ticketIds, Authentication auth) {
        return ApiResponse.success(queries.ticketSeverities(ticketIds, auth.getName()));
    }

    @GetMapping("/metrics")
    @PreAuthorize(READ)
    public ApiResponse<List<PatrolMetrics>> metrics(@RequestParam(required = false) String businessLineCode,
                                                                   @RequestParam(required = false) String environmentCode,
                                                                   Authentication auth) {
        return ApiResponse.success(queries.metrics(businessLineCode, environmentCode, auth.getName()));
    }

    @GetMapping("/{id}")
    @PreAuthorize(READ)
    public ApiResponse<PatrolQueryService.Detail> detail(@PathVariable long id,
                                                       @RequestParam(required = false) Long beforeVersion,
                                                       Authentication auth) {
        return ApiResponse.success(queries.detail(id, beforeVersion == null ? Long.MAX_VALUE : beforeVersion, auth.getName()));
    }

    @PostMapping("/preview")
    @PreAuthorize(READ)
    public ApiResponse<PatrolEvaluation.Preview> preview(@RequestBody JsonNode body, Authentication auth) {
        return ApiResponse.success(queries.preview(body, auth.getName()));
    }

    public record Result(long id, long version, String handlingStatus, Long ticketId, Long attemptId, Long restoredId) {}

    @PostMapping("/{id}/actions")
    @PreAuthorize("hasAnyAuthority('demand:ticket:operate','ops:system-alert:update','ops:system-alert:manage')")
    public ApiResponse<Result> execute(@PathVariable long id, @RequestBody JsonNode body, Authentication auth) {
        var a = actions.execute(id, PatrolAction.parse(body), auth.getName());
        return ApiResponse.success(new Result(a.id, a.version, a.handlingStatus.name(), a.ticketId, a.attemptId, a.restoredId));
    }
}
