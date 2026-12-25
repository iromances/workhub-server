package cn.aslight.workhub.controller.test;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.test.TestPointCreateRequest;
import cn.aslight.workhub.model.test.TestPointEntity;
import cn.aslight.workhub.model.test.TestPointResponse;
import cn.aslight.workhub.model.test.TestPointStatusRequest;
import cn.aslight.workhub.service.test.TestPointService;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 需求下的测试点（REQ-e28a2785，Design 3.3）。看要「用例库」权限，增改要「维护测试点」权限。
 */
@RestController
@RequestMapping("/api/test/points")
public class TestPointController {
    private static final String VIEW = "hasAuthority('test:case:view')";
    private static final String EDIT = "hasAuthority('test:point:edit')";

    private final TestPointService service;

    public TestPointController(TestPointService service) {
        this.service = service;
    }

    @GetMapping
    @PreAuthorize(VIEW)
    public ApiResponse<List<TestPointResponse>> list(@RequestParam Long intakeId) {
        return ApiResponse.success(service.list(intakeId));
    }

    @GetMapping("/coverage")
    @PreAuthorize(VIEW)
    public ApiResponse<TestPointResponse.Coverage> coverage(@RequestParam Long intakeId) {
        return ApiResponse.success(service.coverage(intakeId));
    }

    @PostMapping
    @PreAuthorize(EDIT)
    public ApiResponse<TestPointResponse> create(@RequestParam Long intakeId,
                                                 @Valid @RequestBody TestPointCreateRequest request,
                                                 Authentication authentication) {
        return ApiResponse.success(service.create(intakeId, request, authentication.getName()));
    }

    /** 确认、忽略、改回待确认；可以一批。 */
    @PostMapping("/status")
    @PreAuthorize(EDIT)
    public ApiResponse<Integer> changeStatus(@RequestParam Long intakeId,
                                             @Valid @RequestBody TestPointStatusRequest request,
                                             Authentication authentication) {
        String summary = switch (request.status()) {
            case TestPointEntity.CONFIRMED -> "确认测试点";
            case TestPointEntity.IGNORED -> "忽略测试点";
            default -> "测试点改回待确认";
        };
        return ApiResponse.success(service.changeStatus(intakeId, request.pointIds(), request.status(), authentication.getName(), summary));
    }
}
