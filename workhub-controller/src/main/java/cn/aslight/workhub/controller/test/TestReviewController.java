package cn.aslight.workhub.controller.test;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.common.api.PageResponse;
import cn.aslight.workhub.model.test.TestReviewCommentRequest;
import cn.aslight.workhub.model.test.TestReviewConclusionRequest;
import cn.aslight.workhub.model.test.TestReviewCreateRequest;
import cn.aslight.workhub.model.test.TestReviewModels;
import cn.aslight.workhub.service.test.TestReviewService;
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
 * 用例评审（REQ-e28a2785，Design 3.3）。看要「用例库」权限，发起、给结论、结束要「用例评审」权限；
 * 谁能给结论、谁能结束由服务按「评审人、发起人」判断。
 */
@RestController
@RequestMapping("/api/test/reviews")
public class TestReviewController {
    private static final String VIEW = "hasAuthority('test:case:view')";
    private static final String REVIEW = "hasAuthority('test:case:review')";

    private final TestReviewService service;

    public TestReviewController(TestReviewService service) {
        this.service = service;
    }

    @GetMapping
    @PreAuthorize(VIEW)
    public ApiResponse<PageResponse<TestReviewModels.Summary>> page(
            @RequestParam(required = false) String keyword,
            @RequestParam(required = false) String status,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "10") int pageSize) {
        TestReviewService.Page result = service.page(keyword, status, page, pageSize);
        return ApiResponse.success(new PageResponse<>(result.total(), result.items()));
    }

    @GetMapping("/{id}")
    @PreAuthorize(VIEW)
    public ApiResponse<TestReviewModels.Detail> detail(@PathVariable Long id) {
        return ApiResponse.success(service.detail(id));
    }

    @PostMapping
    @PreAuthorize(REVIEW)
    public ApiResponse<TestReviewModels.Summary> create(@Valid @RequestBody TestReviewCreateRequest request,
                                                        Authentication authentication) {
        return ApiResponse.success(service.create(request, authentication.getName()));
    }

    @PostMapping("/{id}/items/{caseId}/conclusion")
    @PreAuthorize(REVIEW)
    public ApiResponse<Void> conclude(@PathVariable Long id,
                                     @PathVariable Long caseId,
                                     @Valid @RequestBody TestReviewConclusionRequest request,
                                     Authentication authentication) {
        service.conclude(id, caseId, request, authentication.getName());
        return ApiResponse.success(null);
    }

    @PostMapping("/{id}/comments")
    @PreAuthorize(REVIEW)
    public ApiResponse<Void> comment(@PathVariable Long id,
                                    @Valid @RequestBody TestReviewCommentRequest request,
                                    Authentication authentication) {
        service.comment(id, request.caseId(), request.content(), authentication.getName());
        return ApiResponse.success(null);
    }

    @PostMapping("/{id}/close")
    @PreAuthorize(REVIEW)
    public ApiResponse<TestReviewModels.Detail> close(@PathVariable Long id, Authentication authentication) {
        return ApiResponse.success(service.close(id, authentication.getName()));
    }
}
