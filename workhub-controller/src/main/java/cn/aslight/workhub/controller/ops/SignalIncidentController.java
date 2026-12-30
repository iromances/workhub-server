package cn.aslight.workhub.controller.ops;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.common.api.PageResponse;
import cn.aslight.workhub.dao.ops.signal.MonitorStatusTransitionMapper;
import cn.aslight.workhub.model.ops.signal.MonitorStatusTransitionEntity;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels.PatrolTaskResponse;
import cn.aslight.workhub.model.ops.signal.SignalFingerprintEntity;
import cn.aslight.workhub.model.ops.signal.SignalMergeRuleEntity;
import cn.aslight.workhub.model.ops.signal.SignalModels;
import cn.aslight.workhub.service.ops.signal.SignalQueryService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 信号事件（REQ-8537152e）：事件列表与详情、批次、巡检任务、指纹字典、归并特例、翻转流水。
 * 读接口在系统预警的权限之外，另接受「Agent团队」下「信号事件」菜单的权限码（v1.4）；写接口沿用系统预警的权限码，
 * 用 update、create、delete（有 manage 的都可以）。
 */
@RestController
@RequestMapping("/api/ops/signal-incidents")
public class SignalIncidentController {
    private final SignalQueryService service;
    private final MonitorStatusTransitionMapper transitions;

    public SignalIncidentController(SignalQueryService service, MonitorStatusTransitionMapper transitions) {
        this.service = service;
        this.transitions = transitions;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('ops:system-alert:view') or hasAuthority('ops:system-alert:manage') or hasAuthority('agent:signal-incident:view')")
    public ApiResponse<PageResponse<SignalModels.SignalIncidentResponse>> incidents(@RequestParam(required = false) String businessLineCode,
                                                                                     @RequestParam(required = false) String environmentCode,
                                                                                     @RequestParam(required = false) String status,
                                                                                     @RequestParam(required = false) String reason,
                                                                                     @RequestParam(required = false) String serviceName,
                                                                                     @RequestParam(required = false) String keyword,
                                                                                     @RequestParam(defaultValue = "1") int page,
                                                                                     @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResponse.success(page(service.incidents(businessLineCode, environmentCode, status, reason, serviceName, keyword, page, pageSize)));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('ops:system-alert:view') or hasAuthority('ops:system-alert:manage') or hasAuthority('agent:signal-incident:view')")
    public ApiResponse<SignalModels.SignalIncidentDetail> incident(@PathVariable long id) {
        return ApiResponse.success(service.incident(id));
    }

    @GetMapping("/{id}/trend")
    @PreAuthorize("hasAuthority('ops:system-alert:view') or hasAuthority('ops:system-alert:manage') or hasAuthority('agent:signal-incident:view')")
    public ApiResponse<SignalModels.IncidentTrend> trend(@PathVariable long id) {
        return ApiResponse.success(service.trend(id));
    }

    @GetMapping("/{id}/history")
    @PreAuthorize("hasAuthority('ops:system-alert:view') or hasAuthority('ops:system-alert:manage') or hasAuthority('agent:signal-incident:view')")
    public ApiResponse<PageResponse<SignalModels.SignalIncidentResponse>> history(@PathVariable long id,
                                                                                  @RequestParam(defaultValue = "1") int page) {
        return ApiResponse.success(page(service.history(id, page)));
    }

    @PostMapping("/{id}/resolve")
    @PreAuthorize("hasAuthority('ops:system-alert:update') or hasAuthority('ops:system-alert:manage')")
    public ApiResponse<SignalModels.SignalIncidentResponse> resolve(@PathVariable long id,
                                                                    @RequestBody SignalModels.SignalResolveRequest request,
                                                                    Authentication auth) {
        return ApiResponse.success(service.resolve(id, request.reason(), auth.getName()));
    }

    /** 标为噪声：同一指纹的新信号不再生成事件。 */
    @PostMapping("/{id}/dismiss")
    @PreAuthorize("hasAuthority('ops:system-alert:update') or hasAuthority('ops:system-alert:manage')")
    public ApiResponse<SignalModels.SignalIncidentResponse> dismiss(@PathVariable long id, @RequestBody(required = false) SignalModels.SignalDismissRequest request,
                                                                    Authentication auth) {
        return ApiResponse.success(service.dismiss(id, request == null ? null : request.reason(), auth.getName()));
    }

    /** 人工反馈：与另一个事件是同一个问题（MERGE），或这里混了两个问题（SPLIT）。反馈落到归并特例表。 */
    @PostMapping("/{id}/feedback")
    @PreAuthorize("hasAuthority('ops:system-alert:update') or hasAuthority('ops:system-alert:manage')")
    public ApiResponse<SignalMergeRuleEntity> feedback(@PathVariable long id, @RequestBody SignalModels.SignalFeedback feedback, Authentication auth) {
        return ApiResponse.success(service.feedback(id, feedback, auth.getName()));
    }

    @GetMapping("/batches")
    @PreAuthorize("hasAuthority('ops:system-alert:view') or hasAuthority('ops:system-alert:manage') or hasAuthority('agent:signal-incident:view')")
    public ApiResponse<PageResponse<SignalModels.SignalBatchResponse>> batches(@RequestParam(required = false) String businessLineCode,
                                                                                @RequestParam(required = false) String environmentCode,
                                                                                @RequestParam(required = false) String status,
                                                                                @RequestParam(defaultValue = "1") int page,
                                                                                @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResponse.success(page(service.batches(businessLineCode, environmentCode, status, page, pageSize)));
    }

    @GetMapping("/batches/{id}")
    @PreAuthorize("hasAuthority('ops:system-alert:view') or hasAuthority('ops:system-alert:manage') or hasAuthority('agent:signal-incident:view')")
    public ApiResponse<SignalModels.SignalBatchResponse> batch(@PathVariable long id) {
        return ApiResponse.success(service.batch(id));
    }

    @GetMapping("/tasks")
    @PreAuthorize("hasAuthority('ops:system-alert:view') or hasAuthority('ops:system-alert:manage') or hasAuthority('agent:signal-incident:view')")
    public ApiResponse<PageResponse<PatrolTaskResponse>> tasks(@RequestParam(required = false) String triggerType,
                                                              @RequestParam(required = false) String businessLineCode,
                                                              @RequestParam(required = false) String environmentCode,
                                                              @RequestParam(required = false) String status,
                                                              @RequestParam(defaultValue = "1") int page,
                                                              @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResponse.success(page(service.tasks(triggerType, businessLineCode, environmentCode, status, page, pageSize)));
    }

    @GetMapping("/fingerprints")
    @PreAuthorize("hasAuthority('ops:system-alert:view') or hasAuthority('ops:system-alert:manage') or hasAuthority('agent:signal-incident:view')")
    public ApiResponse<PageResponse<SignalFingerprintEntity>> fingerprints(@RequestParam(required = false) String businessLineCode,
                                                                            @RequestParam(required = false) String environmentCode,
                                                                            @RequestParam(required = false) String category,
                                                                            @RequestParam(required = false) String keyword,
                                                                            @RequestParam(defaultValue = "1") int page,
                                                                            @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResponse.success(page(service.dictionary(businessLineCode, environmentCode, category, keyword, page, pageSize)));
    }

    /** 改字典的归类与处置说明。 */
    @PutMapping("/fingerprints/{id}")
    @PreAuthorize("hasAuthority('ops:system-alert:update') or hasAuthority('ops:system-alert:manage')")
    public ApiResponse<SignalFingerprintEntity> categorize(@PathVariable long id, @RequestBody SignalModels.SignalCategoryRequest request, Authentication auth) {
        return ApiResponse.success(service.categorize(id, request, auth.getName()));
    }

    @GetMapping("/merge-rules")
    @PreAuthorize("hasAuthority('ops:system-alert:view') or hasAuthority('ops:system-alert:manage') or hasAuthority('agent:signal-incident:view')")
    public ApiResponse<List<SignalMergeRuleEntity>> rules() {
        return ApiResponse.success(service.rules());
    }

    @PostMapping("/merge-rules")
    @PreAuthorize("hasAuthority('ops:system-alert:create') or hasAuthority('ops:system-alert:manage')")
    public ApiResponse<SignalMergeRuleEntity> createRule(@RequestBody SignalModels.SignalMergeRuleRequest request, Authentication auth) {
        return ApiResponse.success(service.createRule(request, auth.getName()));
    }

    @PutMapping("/merge-rules/{id}")
    @PreAuthorize("hasAuthority('ops:system-alert:update') or hasAuthority('ops:system-alert:manage')")
    public ApiResponse<SignalMergeRuleEntity> updateRule(@PathVariable long id, @RequestBody SignalModels.SignalMergeRuleRequest request, Authentication auth) {
        return ApiResponse.success(service.updateRule(id, request, auth.getName()));
    }

    @DeleteMapping("/merge-rules/{id}")
    @PreAuthorize("hasAuthority('ops:system-alert:delete') or hasAuthority('ops:system-alert:manage')")
    public ApiResponse<Void> deleteRule(@PathVariable long id, Authentication auth) {
        service.deleteRule(id, auth.getName());
        return ApiResponse.success(null);
    }

    @GetMapping("/transitions")
    @PreAuthorize("hasAuthority('ops:system-alert:view') or hasAuthority('ops:system-alert:manage') or hasAuthority('agent:signal-incident:view')")
    public ApiResponse<List<MonitorStatusTransitionEntity>> transitions(@RequestParam(required = false) String monitorType,
                                                                        @RequestParam(required = false) String businessLineCode,
                                                                        @RequestParam(required = false) String environmentCode,
                                                                        @RequestParam(defaultValue = "50") int limit) {
        return ApiResponse.success(transitions.listRecent(monitorType, businessLineCode, environmentCode, Math.max(1, Math.min(limit, 200))));
    }

    private static <T> PageResponse<T> page(SignalModels.Page<T> page) {
        return new PageResponse<>(page.total(), page.items());
    }
}
