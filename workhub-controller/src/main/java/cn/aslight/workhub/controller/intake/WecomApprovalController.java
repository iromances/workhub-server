package cn.aslight.workhub.controller.intake;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.intake.IntakeDetailResponse;
import cn.aslight.workhub.model.intake.WecomApproval;
import cn.aslight.workhub.service.intake.WecomApprovalService;
import cn.aslight.workhub.service.intake.WecomApprovalSyncService;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 从授权的企业微信原生审批单录入待整理需求。 */
@RestController
@RequestMapping("/api/intake/wecom-approvals")
@PreAuthorize("hasAuthority('intake:record:create')")
public class WecomApprovalController {
    private final WecomApprovalService service;
    private final WecomApprovalSyncService syncService;

    public WecomApprovalController(WecomApprovalService service, WecomApprovalSyncService syncService) {
        this.service = service;
        this.syncService = syncService;
    }

    @PostMapping("/search")
    public ApiResponse<WecomApproval.Page> search(@Valid @RequestBody WecomApproval.Search request,
                                                 Authentication authentication) {
        return ApiResponse.success(service.search(request, authentication.getName()));
    }

    /** 立即同步一轮增量；已有一轮在跑或刚同步过时返回 skipped，不重复执行。 */
    @PostMapping("/sync")
    public ApiResponse<WecomApproval.SyncResult> sync(Authentication authentication) {
        return ApiResponse.success(syncService.runManual(authentication.getName()));
    }

    @PostMapping("/preview")
    public ApiResponse<WecomApproval.Preview> preview(@Valid @RequestBody WecomApproval.Lookup request,
                                                     Authentication authentication) {
        return ApiResponse.success(service.preview(request.approvalCode(), authentication.getName()));
    }

    @PostMapping("/import")
    public ApiResponse<IntakeDetailResponse> importApproval(@Valid @RequestBody WecomApproval.Import request,
                                                          Authentication authentication) {
        return ApiResponse.success(service.importApproval(request, authentication.getName()));
    }
}
