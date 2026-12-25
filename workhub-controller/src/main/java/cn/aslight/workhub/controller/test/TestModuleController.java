package cn.aslight.workhub.controller.test;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.test.TestModuleCreateRequest;
import cn.aslight.workhub.model.test.TestModuleImportResult;
import cn.aslight.workhub.model.test.TestModuleMoveRequest;
import cn.aslight.workhub.model.test.TestModuleResponse;
import cn.aslight.workhub.model.test.TestModuleStatusRequest;
import cn.aslight.workhub.model.test.TestModuleUpdateRequest;
import cn.aslight.workhub.service.test.TestModuleService;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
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
 * 测试模块树（REQ-e28a2785，Design 3.3）。看树要「用例库」权限，增改停用要「维护模块树」权限。
 */
@RestController
@RequestMapping("/api/test/modules")
public class TestModuleController {
    private static final String VIEW = "hasAuthority('test:case:view')";
    private static final String MANAGE = "hasAuthority('test:module:manage')";

    private final TestModuleService service;

    public TestModuleController(TestModuleService service) {
        this.service = service;
    }

    /** 某个业务线的全部模块树；给了系统名就只取那一棵。 */
    @GetMapping
    @PreAuthorize(VIEW)
    public ApiResponse<List<TestModuleResponse>> tree(@RequestParam String businessLineCode,
                                                      @RequestParam(required = false) String systemName,
                                                      @RequestParam(defaultValue = "false") boolean includeDisabled) {
        return ApiResponse.success(service.tree(businessLineCode, systemName, includeDisabled));
    }

    /** 可以作为用例归属的系统。 */
    @GetMapping("/systems")
    @PreAuthorize(VIEW)
    public ApiResponse<List<String>> systems(@RequestParam String businessLineCode) {
        return ApiResponse.success(service.systems(businessLineCode));
    }

    @PostMapping
    @PreAuthorize(MANAGE)
    public ApiResponse<TestModuleResponse> create(@Valid @RequestBody TestModuleCreateRequest request,
                                                  Authentication authentication) {
        return ApiResponse.success(service.create(request, authentication.getName()));
    }

    @PutMapping("/{id}")
    @PreAuthorize(MANAGE)
    public ApiResponse<TestModuleResponse> rename(@PathVariable Long id,
                                                  @Valid @RequestBody TestModuleUpdateRequest request,
                                                  Authentication authentication) {
        return ApiResponse.success(service.rename(id, request, authentication.getName()));
    }

    @PostMapping("/{id}/move")
    @PreAuthorize(MANAGE)
    public ApiResponse<TestModuleResponse> move(@PathVariable Long id,
                                                @Valid @RequestBody TestModuleMoveRequest request,
                                                Authentication authentication) {
        return ApiResponse.success(service.move(id, request, authentication.getName()));
    }

    @PostMapping("/{id}/disable")
    @PreAuthorize(MANAGE)
    public ApiResponse<TestModuleResponse> disable(@PathVariable Long id,
                                                   @Valid @RequestBody TestModuleStatusRequest request,
                                                   Authentication authentication) {
        return ApiResponse.success(service.disable(id, request.expectedVersion(), authentication.getName()));
    }

    @PostMapping("/{id}/enable")
    @PreAuthorize(MANAGE)
    public ApiResponse<TestModuleResponse> enable(@PathVariable Long id,
                                                  @Valid @RequestBody TestModuleStatusRequest request,
                                                  Authentication authentication) {
        return ApiResponse.success(service.enable(id, request.expectedVersion(), authentication.getName()));
    }

    /** 把需求研发任务里填的模块名导入成各涉及系统的顶层模块。 */
    @PostMapping("/import-from-intake/{intakeId}")
    @PreAuthorize(MANAGE)
    public ApiResponse<TestModuleImportResult> importFromIntake(@PathVariable Long intakeId, Authentication authentication) {
        return ApiResponse.success(service.importFromIntake(intakeId, authentication.getName()));
    }
}
