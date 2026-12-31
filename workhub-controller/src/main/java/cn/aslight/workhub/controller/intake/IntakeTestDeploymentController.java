package cn.aslight.workhub.controller.intake;

import cn.aslight.workhub.model.intake.IntakeTestDeployment.*;
import cn.aslight.workhub.service.intake.IntakeTestDeploymentService;
import cn.aslight.workhub.service.intake.IntakeZentaoReceiptService;
import cn.aslight.workhub.common.api.ApiResponse;
import org.springframework.web.bind.annotation.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import java.util.List;

/** 需求测试发布与合测入口，生产发布不经过此控制器。 */
@RestController
@RequestMapping("/api/intake/{id}/test-deployments")
public class IntakeTestDeploymentController {
    private final IntakeTestDeploymentService service;
    private final IntakeZentaoReceiptService receipts;

    public IntakeTestDeploymentController(IntakeTestDeploymentService service, IntakeZentaoReceiptService receipts) {
        this.service = service;
        this.receipts = receipts;
    }

    @GetMapping("/catalog")
    @PreAuthorize("hasAuthority('intake:record:detail')")
    public ApiResponse<Catalog> catalog(@PathVariable Long id) {
        return ApiResponse.success(service.catalog(id));
    }

    @GetMapping("/board")
    @PreAuthorize("hasAuthority('intake:record:detail')")
    public ApiResponse<Board> board(@PathVariable Long id) {
        return ApiResponse.success(service.board(id));
    }

    @PostMapping("/batch")
    @PreAuthorize("hasAuthority('intake:stage:operate')")
    public ApiResponse<List<View>> batch(@PathVariable Long id, @RequestBody BatchRequest request,
                                         Authentication authentication) {
        return ApiResponse.success(service.submitBatch(id, request.deployments(), authentication.getName()));
    }

    @PostMapping("/{deploymentId}/health")
    @PreAuthorize("hasAuthority('intake:stage:operate')")
    public ApiResponse<Board> health(@PathVariable Long id, @PathVariable String deploymentId,
                                     @RequestBody HealthRequest request, Authentication authentication) {
        return ApiResponse.success(service.confirmHealth(id, deploymentId, request, authentication.getName()));
    }

    @GetMapping("/zentao-receipt")
    @PreAuthorize("hasAuthority('intake:record:detail')")
    public ApiResponse<Receipt> receipt(@PathVariable Long id) {
        return ApiResponse.success(receipts.detail(id));
    }

    @PostMapping("/zentao-receipt")
    @PreAuthorize("hasAuthority('intake:stage:operate')")
    public ApiResponse<Receipt> reconcile(@PathVariable Long id, @RequestBody Reconciliation request,
                                          Authentication authentication) {
        return ApiResponse.success(receipts.reconcile(id, request, authentication.getName()));
    }

    @GetMapping("/bindings")
    @PreAuthorize("hasAuthority('intake:record:detail')")
    public cn.aslight.workhub.common.api.ApiResponse<List<Binding>> bindings(@PathVariable Long id) {
        return cn.aslight.workhub.common.api.ApiResponse.success(service.bindings(id));
    }
    @GetMapping
    @PreAuthorize("hasAuthority('intake:record:detail')")
    public ApiResponse<List<View>> history(@PathVariable Long id, @RequestParam(defaultValue = "1") int page) {
        return ApiResponse.success(service.history(id, page));
    }
    @PostMapping
    @PreAuthorize("hasAuthority('intake:stage:operate')")
    public cn.aslight.workhub.common.api.ApiResponse<View> submit(@PathVariable Long id, @RequestBody Request request,
            Authentication authentication) {
        return cn.aslight.workhub.common.api.ApiResponse.success(service.submit(id, request, authentication.getName()));
    }
}
