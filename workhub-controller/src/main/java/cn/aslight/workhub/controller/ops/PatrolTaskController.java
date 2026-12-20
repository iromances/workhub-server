package cn.aslight.workhub.controller.ops;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels;
import cn.aslight.workhub.service.ops.patrol.PatrolReconcileService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 巡检任务的对账视图（REQ-8537152e）：巡检负责人名下每条业务线在最近一个窗口里应交、已交、缺项、失败与超时的情况。
 * 任务列表在 /api/ops/signal-incidents/tasks。读接口在系统预警的权限之外，另接受「Agent团队」下「信号事件」菜单的权限码（v1.4）。
 */
@RestController
@RequestMapping("/api/ops/patrol-tasks")
public class PatrolTaskController {
    private final PatrolReconcileService service;

    public PatrolTaskController(PatrolReconcileService service) {
        this.service = service;
    }

    /** 有下属的数字员工（巡检负责人）。 */
    @GetMapping("/superiors")
    @PreAuthorize("hasAuthority('ops:system-alert:view') or hasAuthority('ops:system-alert:manage') or hasAuthority('agent:signal-incident:view')")
    public ApiResponse<List<PatrolCheckModels.SuperiorOption>> superiors() {
        return ApiResponse.success(service.superiors());
    }

    /** 负责人的对账；hours 不传取默认对账窗口。 */
    @GetMapping("/reconcile")
    @PreAuthorize("hasAuthority('ops:system-alert:view') or hasAuthority('ops:system-alert:manage') or hasAuthority('agent:signal-incident:view')")
    public ApiResponse<PatrolCheckModels.PatrolReconcileView> reconcile(@RequestParam String agentId,
                                                                        @RequestParam(required = false) Integer hours) {
        return ApiResponse.success(service.view(agentId, hours));
    }
}
