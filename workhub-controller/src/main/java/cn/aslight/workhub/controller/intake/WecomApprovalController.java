package cn.aslight.workhub.controller.intake;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.intake.IntakeDetailResponse;
import cn.aslight.workhub.model.intake.WecomApproval;
import cn.aslight.workhub.service.intake.WecomApprovalService;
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

    public WecomApprovalController(WecomApprovalService service) {
        this.service = service;
    }

    @PostMapping("/search")
    public ApiResponse<WecomApproval.Page> search(@Valid @RequestBody WecomApproval.Search request,
                                                 Authentication authentication) {
        return ApiResponse.success(service.search(request, authentication.getName()));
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
