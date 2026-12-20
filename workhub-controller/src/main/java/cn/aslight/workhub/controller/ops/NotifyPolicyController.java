package cn.aslight.workhub.controller.ops;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.ops.NotifyPolicyRequest;
import cn.aslight.workhub.model.ops.NotifyPolicyResponse;
import cn.aslight.workhub.service.ops.NotifyPolicyService;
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
 * 通报策略（REQ-8537152e）：按业务线（或全部业务线）、环境（或全部环境）、级别配置通报渠道与时限。
 * 读接口在系统预警的权限之外，另接受「Agent团队」下对应菜单的权限码（v1.4）；写接口仍用系统预警的权限码。
 */
@RestController
@RequestMapping("/api/ops/notify-policy")
public class NotifyPolicyController {
    private final NotifyPolicyService service;

    public NotifyPolicyController(NotifyPolicyService service) {
        this.service = service;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('ops:system-alert:view') or hasAuthority('ops:system-alert:manage') or hasAuthority('agent:notify-policy:view')")
    public ApiResponse<List<NotifyPolicyResponse>> list(@RequestParam(required = false) String businessLineCode) {
        return ApiResponse.success(service.list(businessLineCode));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('ops:system-alert:create') or hasAuthority('ops:system-alert:manage')")
    public ApiResponse<NotifyPolicyResponse> create(@Valid @RequestBody NotifyPolicyRequest request, Authentication auth) {
        return ApiResponse.success(service.create(request, auth.getName()));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('ops:system-alert:update') or hasAuthority('ops:system-alert:manage')")
    public ApiResponse<NotifyPolicyResponse> update(@PathVariable Long id,
                                                    @Valid @RequestBody NotifyPolicyRequest request,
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
