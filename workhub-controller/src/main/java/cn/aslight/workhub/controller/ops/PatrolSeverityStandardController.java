package cn.aslight.workhub.controller.ops;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.ops.PatrolSeverityStandard;
import cn.aslight.workhub.service.ops.PatrolSeverityStandardService;
import cn.aslight.workhub.service.ops.grading.PatrolGradingSettings;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 自动判级、复核与试算共用同一标准，运行模式只读，标准编辑沿用通报策略权限。 */
@RestController
@RequestMapping("/api/ops/notify-policy/severity-standard")
public class PatrolSeverityStandardController {
    private final PatrolSeverityStandardService standards;
    private final PatrolGradingSettings settings;

    public record View(int revision, PatrolSeverityStandard.Content content, String mode) {}

    public PatrolSeverityStandardController(PatrolSeverityStandardService standards, PatrolGradingSettings settings) {
        this.standards = standards;
        this.settings = settings;
    }

    private View view(PatrolSeverityStandard standard) {
        return new View(standard.revision(), standard.content(), settings.effectiveMode().name());
    }

    @GetMapping
    @PreAuthorize("hasAnyAuthority('agent:notify-policy:view','agent:signal-incident:view','demand:ticket:view',"
            + "'ops:system-alert:view','ops:system-alert:update','ops:system-alert:manage')")
    public ApiResponse<View> current() {
        return ApiResponse.success(view(standards.current()));
    }

    @PutMapping
    @PreAuthorize("hasAnyAuthority('ops:system-alert:update','ops:system-alert:manage')")
    public ApiResponse<View> update(@RequestBody PatrolSeverityStandard request, Authentication auth) {
        return ApiResponse.success(view(standards.save(request, auth.getName())));
    }
}
