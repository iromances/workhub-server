package cn.aslight.workhub.controller.ops;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels;
import cn.aslight.workhub.model.ops.signal.PatrolRequiredCheckEntity;
import cn.aslight.workhub.service.ops.patrol.PatrolCheckService;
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
 * 应检清单（REQ-8537152e）：每条业务线（或全部业务线）在每个环境（或全部环境）下必须检查的项目，
 * 以及从已关闭工单回流、等人确认的提议。读接口在系统预警的权限之外，另接受「Agent团队」下「信号事件」菜单的权限码（v1.4）；
 * 写接口仍用系统预警的权限码。
 */
@RestController
@RequestMapping("/api/ops/patrol-checks")
public class PatrolCheckController {
    private final PatrolCheckService service;

    public PatrolCheckController(PatrolCheckService service) {
        this.service = service;
    }

    /** pendingOnly 为真时只看回流的待确认提议。 */
    @GetMapping
    @PreAuthorize("hasAuthority('ops:system-alert:view') or hasAuthority('ops:system-alert:manage') or hasAuthority('agent:signal-incident:view')")
    public ApiResponse<List<PatrolRequiredCheckEntity>> list(@RequestParam(required = false) String businessLineCode,
                                                              @RequestParam(required = false) String environmentCode,
                                                              @RequestParam(required = false, defaultValue = "false") boolean pendingOnly) {
        return ApiResponse.success(service.list(businessLineCode, environmentCode, pendingOnly));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('ops:system-alert:create') or hasAuthority('ops:system-alert:manage')")
    public ApiResponse<PatrolRequiredCheckEntity> create(@RequestBody PatrolCheckModels.PatrolCheckRequest request, Authentication auth) {
        return ApiResponse.success(service.create(request, auth.getName()));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('ops:system-alert:update') or hasAuthority('ops:system-alert:manage')")
    public ApiResponse<PatrolRequiredCheckEntity> update(@PathVariable long id, @RequestBody PatrolCheckModels.PatrolCheckRequest request,
                                                          Authentication auth) {
        return ApiResponse.success(service.update(id, request, auth.getName()));
    }

    /** 确认回流的提议：启用它，之后的巡检任务把它计入应检清单。 */
    @PostMapping("/{id}/confirm")
    @PreAuthorize("hasAuthority('ops:system-alert:update') or hasAuthority('ops:system-alert:manage')")
    public ApiResponse<PatrolRequiredCheckEntity> confirm(@PathVariable long id, Authentication auth) {
        return ApiResponse.success(service.confirm(id, auth.getName()));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('ops:system-alert:delete') or hasAuthority('ops:system-alert:manage')")
    public ApiResponse<Void> delete(@PathVariable long id, Authentication auth) {
        service.delete(id, auth.getName());
        return ApiResponse.success(null);
    }
}
