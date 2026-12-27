package cn.aslight.workhub.controller.ops;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.ops.PatrolSeverityStandard;
import cn.aslight.workhub.service.ops.PatrolSeverityStandardService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 三个页面共享一份生产复核标准，编辑与修改通报策略使用同一权限。 */
@RestController
@RequestMapping("/api/ops/notify-policy/severity-standard")
public class PatrolSeverityStandardController {
    private final PatrolSeverityStandardService standards;

    public PatrolSeverityStandardController(PatrolSeverityStandardService standards) {
        this.standards = standards;
    }

    @GetMapping
    @PreAuthorize("hasAnyAuthority('agent:notify-policy:view','agent:signal-incident:view','demand:ticket:view',"
            + "'ops:system-alert:view','ops:system-alert:update','ops:system-alert:manage')")
    public ApiResponse<PatrolSeverityStandard> current() {
        return ApiResponse.success(standards.current());
    }

    @PutMapping
    @PreAuthorize("hasAnyAuthority('ops:system-alert:update','ops:system-alert:manage')")
    public ApiResponse<PatrolSeverityStandard> update(@RequestBody PatrolSeverityStandard request, Authentication auth) {
        return ApiResponse.success(standards.save(request, auth.getName()));
    }
}
