package cn.aslight.workhub.controller.ops;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.ops.signal.SignalModels;
import cn.aslight.workhub.model.ops.signal.SignalSourceEntity;
import cn.aslight.workhub.service.ops.signal.SignalSourceService;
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

/**
 * 信号源登记（REQ-8537152e）。平台已有采集器的来源（ELK、xxljob）编码固定；新来源按信号接入契约登记后经统一入口写入。
 * 读接口在系统预警的权限之外，另接受「Agent团队」下「信号配置」菜单的权限码（v1.4）；写接口仍用系统预警的权限码。
 */
@RestController
@RequestMapping("/api/ops/signal-sources")
public class SignalSourceController {
    private final SignalSourceService service;

    public SignalSourceController(SignalSourceService service) {
        this.service = service;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('ops:system-alert:view') or hasAuthority('ops:system-alert:manage') or hasAuthority('agent:signal-config:view')")
    public ApiResponse<List<SignalSourceEntity>> list() {
        return ApiResponse.success(service.list());
    }

    /** 统一入口自启动以来的计数：每个来源的写入、被唯一键拒绝、校验不通过。 */
    @GetMapping("/stats")
    @PreAuthorize("hasAuthority('ops:system-alert:view') or hasAuthority('ops:system-alert:manage') or hasAuthority('agent:signal-config:view')")
    public ApiResponse<List<SignalSourceService.Stats>> stats() {
        return ApiResponse.success(service.stats());
    }

    @PostMapping("/{code}")
    @PreAuthorize("hasAuthority('ops:system-alert:create') or hasAuthority('ops:system-alert:manage')")
    public ApiResponse<SignalSourceEntity> create(@PathVariable String code, @RequestBody SignalModels.SignalSourceRequest request, Authentication auth) {
        return ApiResponse.success(service.create(code, request, auth.getName()));
    }

    @PutMapping("/{code}")
    @PreAuthorize("hasAuthority('ops:system-alert:update') or hasAuthority('ops:system-alert:manage')")
    public ApiResponse<SignalSourceEntity> update(@PathVariable String code, @RequestBody SignalModels.SignalSourceRequest request, Authentication auth) {
        return ApiResponse.success(service.update(code, request, auth.getName()));
    }

    @DeleteMapping("/{code}")
    @PreAuthorize("hasAuthority('ops:system-alert:delete') or hasAuthority('ops:system-alert:manage')")
    public ApiResponse<Void> delete(@PathVariable String code, Authentication auth) {
        service.delete(code, auth.getName());
        return ApiResponse.success(null);
    }
}
