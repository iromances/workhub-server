package cn.aslight.workhub.controller.ops;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.ops.signal.SignalModels;
import cn.aslight.workhub.service.ops.signal.SignalConfigService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 每条业务线的信号配置（REQ-8537152e）：是否启用、巡检员工、直通开关、判定与分发参数。修改写审计，下一次归并扫描生效。 */
@RestController
@RequestMapping("/api/ops/signal-config")
public class SignalConfigController {
    private final SignalConfigService service;

    public SignalConfigController(SignalConfigService service) {
        this.service = service;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('ops:system-alert:view') or hasAuthority('ops:system-alert:manage')")
    public ApiResponse<List<SignalModels.SignalConfigResponse>> list() {
        return ApiResponse.success(service.list());
    }

    @GetMapping("/options")
    @PreAuthorize("hasAuthority('ops:system-alert:view') or hasAuthority('ops:system-alert:manage')")
    public ApiResponse<SignalModels.SignalConfigOptions> options() {
        return ApiResponse.success(service.options());
    }

    @PostMapping
    @PreAuthorize("hasAuthority('ops:system-alert:create') or hasAuthority('ops:system-alert:manage')")
    public ApiResponse<SignalModels.SignalConfigResponse> create(@RequestBody SignalModels.SignalConfigRequest request, Authentication auth) {
        return ApiResponse.success(service.create(request, auth.getName()));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('ops:system-alert:update') or hasAuthority('ops:system-alert:manage')")
    public ApiResponse<SignalModels.SignalConfigResponse> update(@PathVariable Long id, @RequestBody SignalModels.SignalConfigRequest request,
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
