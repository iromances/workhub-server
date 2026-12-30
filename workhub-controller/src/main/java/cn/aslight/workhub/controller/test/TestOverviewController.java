package cn.aslight.workhub.controller.test;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.test.TestOptionsResponse;
import cn.aslight.workhub.model.test.TestOverviewResponse;
import cn.aslight.workhub.service.test.TestOptionService;
import cn.aslight.workhub.service.test.TestOverviewService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 需求「测试」页签的汇总和测试页面的下拉选项（REQ-e28a2785，Design 3.3）。要有「用例库」权限。 */
@RestController
@RequestMapping("/api/test")
public class TestOverviewController {
    private final TestOverviewService service;
    private final TestOptionService options;

    public TestOverviewController(TestOverviewService service, TestOptionService options) {
        this.service = service;
        this.options = options;
    }

    @GetMapping("/intakes/{intakeId}/overview")
    @PreAuthorize("hasAuthority('test:case:view')")
    public ApiResponse<TestOverviewResponse> overview(@PathVariable Long intakeId) {
        return ApiResponse.success(service.overview(intakeId));
    }

    @GetMapping("/options")
    @PreAuthorize("hasAuthority('test:case:view')")
    public ApiResponse<TestOptionsResponse> options() {
        return ApiResponse.success(options.options());
    }
}
