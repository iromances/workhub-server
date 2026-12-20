package cn.aslight.workhub.controller.ops;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.ops.OncallRosterRequest;
import cn.aslight.workhub.model.ops.OncallRosterResponse;
import cn.aslight.workhub.model.ops.PatrolConfigOptions;
import cn.aslight.workhub.service.ops.OncallRosterService;
import jakarta.validation.Valid;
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
 * 值班与责任表（REQ-8537152e）：按业务线（或全部业务线）、环境（或全部环境）配置值班人与负责人。
 * 读接口在系统预警的权限之外，另接受「Agent团队」下对应菜单的权限码（v1.4）；写接口仍用系统预警的权限码。
 */
@RestController
@RequestMapping("/api/ops/oncall-roster")
public class OncallRosterController {
    private final OncallRosterService service;

    public OncallRosterController(OncallRosterService service) {
        this.service = service;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('ops:system-alert:view') or hasAuthority('ops:system-alert:manage') or hasAuthority('agent:oncall:view')")
    public ApiResponse<List<OncallRosterResponse>> list(@RequestParam(required = false) String businessLineCode) {
        return ApiResponse.success(service.list(businessLineCode));
    }

    /** 值班表与通报策略表单共用的下拉选项。 */
    @GetMapping("/options")
    @PreAuthorize("hasAuthority('ops:system-alert:view') or hasAuthority('ops:system-alert:manage') or hasAuthority('agent:oncall:view') or hasAuthority('agent:notify-policy:view') or hasAuthority('agent:signal-incident:view') or hasAuthority('agent:signal-config:view')")
    public ApiResponse<PatrolConfigOptions> options() {
        return ApiResponse.success(service.options());
    }

    @PostMapping
    @PreAuthorize("hasAuthority('ops:system-alert:create') or hasAuthority('ops:system-alert:manage')")
    public ApiResponse<OncallRosterResponse> create(@Valid @RequestBody OncallRosterRequest request, Authentication auth) {
        return ApiResponse.success(service.create(request, auth.getName()));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('ops:system-alert:update') or hasAuthority('ops:system-alert:manage')")
    public ApiResponse<OncallRosterResponse> update(@PathVariable Long id,
                                                    @Valid @RequestBody OncallRosterRequest.Update request,
                                                    Authentication auth) {
        return ApiResponse.success(service.update(id, request, auth.getName()));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('ops:system-alert:delete') or hasAuthority('ops:system-alert:manage')")
    public ApiResponse<Void> delete(@PathVariable Long id, Authentication auth) {
        service.delete(id, auth.getName());
        return ApiResponse.success(null);
    }
}
