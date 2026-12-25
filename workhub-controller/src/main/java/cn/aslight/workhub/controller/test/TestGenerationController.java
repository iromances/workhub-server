package cn.aslight.workhub.controller.test;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.test.TestGenerationModels;
import cn.aslight.workhub.service.test.TestGenerationService;
import cn.aslight.workhub.service.test.TestHubImportService;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * AI 生成与 TestHub 桥接导入（REQ-e28a2785，Design 3.5 ③⑤）。出测试点要「维护测试点」，出用例和桥接导入要
 * 「维护用例」；这里按两者任一放行，具体哪一种由任务类型决定，页面上按各自的权限码显示入口。
 * TestHub 的账号密码只在请求体里走一次，后端不落库、不写日志。
 */
@RestController
@RequestMapping("/api/test")
public class TestGenerationController {
    private static final String GENERATE = "hasAnyAuthority('test:point:edit','test:case:edit')";
    private static final String IMPORT = "hasAuthority('test:case:edit')";

    private final TestGenerationService generations;
    private final TestHubImportService imports;

    public TestGenerationController(TestGenerationService generations, TestHubImportService imports) {
        this.generations = generations;
        this.imports = imports;
    }

    /** 某个需求某一类型最近的一次生成任务，页面打开时接着上次看；没有就是空。 */
    @GetMapping("/generations/latest")
    @PreAuthorize(GENERATE)
    public ApiResponse<TestGenerationModels.TaskResponse> latest(@RequestParam Long intakeId, @RequestParam String taskType,
                                                                 Authentication authentication) {
        return ApiResponse.success(generations.latest(intakeId, taskType, authentication.getName()));
    }

    @GetMapping("/generations/{id}")
    @PreAuthorize(GENERATE)
    public ApiResponse<TestGenerationModels.TaskResponse> detail(@PathVariable Long id, Authentication authentication) {
        return ApiResponse.success(generations.detail(id, authentication.getName()));
    }

    /** 发起生成；同一需求同一类型有未结束的任务时返回那条。 */
    @PostMapping("/generations")
    @PreAuthorize(GENERATE)
    public ApiResponse<TestGenerationModels.TaskResponse> start(@Valid @RequestBody TestGenerationModels.StartRequest request,
                                                                Authentication authentication) {
        return ApiResponse.success(generations.start(request, authentication.getName()));
    }

    /** 确认采用选中的条目：只有选中的落库。 */
    @PostMapping("/generations/{id}/confirm")
    @PreAuthorize(GENERATE)
    public ApiResponse<TestGenerationModels.ConfirmResult> confirm(@PathVariable Long id,
                                                                   @Valid @RequestBody TestGenerationModels.ConfirmRequest request,
                                                                   Authentication authentication) {
        return ApiResponse.success(generations.confirm(id, request, authentication.getName()));
    }

    /** 从 TestHub 一次性导入 AI 用例；{@code previewOnly} 为真只预览。 */
    @PostMapping("/imports/testhub")
    @PreAuthorize(IMPORT)
    public ApiResponse<TestGenerationModels.ImportResult> importFromTestHub(
            @Valid @RequestBody TestGenerationModels.TestHubImportRequest request, Authentication authentication) {
        return ApiResponse.success(imports.importCases(request, authentication.getName()));
    }
}
