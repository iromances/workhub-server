package cn.aslight.workhub.controller.intake;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.intake.IntakeFlowConfigResponse;
import cn.aslight.workhub.model.intake.IntakeFlowSaveRequest;
import cn.aslight.workhub.model.intake.IntakeStageHandlerSaveRequest;
import cn.aslight.workhub.model.intake.IntakeUserRef;
import cn.aslight.workhub.service.intake.IntakeFlowService;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 立项审批流程配置（REQ-d4ba7da5，Design 3.3）：按需求类型维护审批节点链和阶段处理人。
 * 路径里的 typeCode 是类型码 DEVELOPMENT（研发需求）、OPERATIONS（数据提取/运维）。
 *
 * <p>读取放开给有「我的需求单」权限的人：提出人提单前能看出会经过哪些节点。其余接口都要流程管理权限。</p>
 */
@RestController
@RequestMapping("/api/intake-flows")
public class IntakeFlowController {
    private static final String MANAGE = "hasAuthority('intake:flow:manage')";

    private final IntakeFlowService service;

    public IntakeFlowController(IntakeFlowService service) {
        this.service = service;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('intake:flow:manage') or hasAuthority('intake:request:view')")
    public ApiResponse<List<IntakeFlowConfigResponse>> listAll() {
        return ApiResponse.success(service.listAll());
    }

    @GetMapping("/approver-options")
    @PreAuthorize(MANAGE)
    public ApiResponse<List<IntakeUserRef>> approverOptions() {
        return ApiResponse.success(service.approverOptions());
    }

    /** 保存节点链：产生新版本并启用，旧版本停用。顺序即审批顺序。 */
    @PutMapping("/{typeCode}/nodes")
    @PreAuthorize(MANAGE)
    public ApiResponse<IntakeFlowConfigResponse> saveNodes(@PathVariable String typeCode,
                                                           @Valid @RequestBody IntakeFlowSaveRequest request,
                                                           Authentication authentication) {
        return ApiResponse.success(service.saveNodes(typeCode, request, authentication.getName()));
    }

    @PostMapping("/{typeCode}/disable")
    @PreAuthorize(MANAGE)
    public ApiResponse<IntakeFlowConfigResponse> disable(@PathVariable String typeCode, Authentication authentication) {
        return ApiResponse.success(service.disable(typeCode, authentication.getName()));
    }

    /** 保存阶段处理人：必须覆盖该类型的全部阶段动作。 */
    @PutMapping("/{typeCode}/stage-handlers")
    @PreAuthorize(MANAGE)
    public ApiResponse<IntakeFlowConfigResponse> saveStageHandlers(@PathVariable String typeCode,
                                                                   @Valid @RequestBody IntakeStageHandlerSaveRequest request,
                                                                   Authentication authentication) {
        return ApiResponse.success(service.saveStageHandlers(typeCode, request, authentication.getName()));
    }
}
