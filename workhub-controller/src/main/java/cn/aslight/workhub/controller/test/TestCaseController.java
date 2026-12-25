package cn.aslight.workhub.controller.test;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.common.api.PageResponse;
import cn.aslight.workhub.model.test.TestCaseBatchLinkRequest;
import cn.aslight.workhub.model.test.TestCaseFilter;
import cn.aslight.workhub.model.test.TestCaseForm;
import cn.aslight.workhub.model.test.TestCaseHistoryResponse;
import cn.aslight.workhub.model.test.TestCaseImportResult;
import cn.aslight.workhub.model.test.TestCaseLinkRequest;
import cn.aslight.workhub.model.test.TestCaseReuseResponse;
import cn.aslight.workhub.model.test.TestCaseResponse;
import cn.aslight.workhub.model.test.TestCaseStatusRequest;
import cn.aslight.workhub.model.test.TestCaseUpdateRequest;
import cn.aslight.workhub.service.test.TestCaseService;
import jakarta.validation.Valid;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;

/**
 * 用例库（REQ-e28a2785，Design 3.3）。看要「用例库」权限，改、导入导出、挂需求要「维护用例」权限。
 *
 * <p>列表按归属筛选：选中模块给 {@code moduleIds}（含下级时把下级编号一起给）；选中系统或业务线时
 * {@code leafLevel=true}，只看直接挂在这一级的用例，{@code systemName} 是系统名或空。</p>
 */
@RestController
@RequestMapping("/api/test/cases")
public class TestCaseController {
    private static final String XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet";
    private static final String VIEW = "hasAuthority('test:case:view')";
    private static final String EDIT = "hasAuthority('test:case:edit')";

    private final TestCaseService service;

    public TestCaseController(TestCaseService service) {
        this.service = service;
    }

    @GetMapping
    @PreAuthorize(VIEW)
    public ApiResponse<PageResponse<TestCaseResponse>> page(
            @RequestParam String businessLineCode,
            @RequestParam(required = false) String systemName,
            @RequestParam(required = false) List<Long> moduleIds,
            @RequestParam(defaultValue = "false") boolean leafLevel,
            @RequestParam(required = false) Long intakeId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String priority,
            @RequestParam(required = false) String caseType,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize) {
        TestCaseService.Page result = service.page(
                TestCaseFilter.of(businessLineCode, systemName, moduleIds, leafLevel, intakeId, status, priority, caseType, keyword, page, pageSize));
        return ApiResponse.success(new PageResponse<>(result.total(), result.items()));
    }

    @GetMapping("/{id}")
    @PreAuthorize(VIEW)
    public ApiResponse<TestCaseResponse> detail(@PathVariable Long id) {
        return ApiResponse.success(service.detail(id));
    }

    @GetMapping("/{id}/history")
    @PreAuthorize(VIEW)
    public ApiResponse<List<TestCaseHistoryResponse>> history(@PathVariable Long id) {
        return ApiResponse.success(service.history(id));
    }

    @PostMapping
    @PreAuthorize(EDIT)
    public ApiResponse<TestCaseResponse> create(@Valid @RequestBody TestCaseForm form, Authentication authentication) {
        return ApiResponse.success(service.create(form, authentication.getName()));
    }

    @PutMapping("/{id}")
    @PreAuthorize(EDIT)
    public ApiResponse<TestCaseResponse> update(@PathVariable Long id,
                                                @Valid @RequestBody TestCaseUpdateRequest request,
                                                Authentication authentication) {
        return ApiResponse.success(service.update(id, request, authentication.getName()));
    }

    @PostMapping("/{id}/status")
    @PreAuthorize(EDIT)
    public ApiResponse<TestCaseResponse> changeStatus(@PathVariable Long id,
                                                      @Valid @RequestBody TestCaseStatusRequest request,
                                                      Authentication authentication) {
        return ApiResponse.success(service.changeStatus(id, request.status(), request.expectedVersion(), authentication.getName()));
    }

    @PostMapping("/{id}/links")
    @PreAuthorize(EDIT)
    public ApiResponse<TestCaseResponse> link(@PathVariable Long id,
                                              @Valid @RequestBody TestCaseLinkRequest request,
                                              Authentication authentication) {
        return ApiResponse.success(service.link(id, request, authentication.getName()));
    }

    @DeleteMapping("/{id}/links/{intakeId}")
    @PreAuthorize(EDIT)
    public ApiResponse<TestCaseResponse> unlink(@PathVariable Long id, @PathVariable Long intakeId, Authentication authentication) {
        return ApiResponse.success(service.unlink(id, intakeId, authentication.getName()));
    }

    /** 「按系统复用」勾选后批量挂到需求上，返回这次新挂上的条数。 */
    @PostMapping("/link-batch")
    @PreAuthorize(EDIT)
    public ApiResponse<Integer> linkBatch(@Valid @RequestBody TestCaseBatchLinkRequest request, Authentication authentication) {
        return ApiResponse.success(service.linkBatch(request, authentication.getName()));
    }

    /** 需求涉及的每个系统下有哪些模块和用例，供「按系统复用」挑选。 */
    @GetMapping("/reuse-candidates")
    @PreAuthorize(VIEW)
    public ApiResponse<TestCaseReuseResponse> reuseCandidates(@RequestParam Long intakeId) {
        return ApiResponse.success(service.reuseCandidates(intakeId));
    }

    /** 左树每个节点的数字：直接挂在该节点下的在用用例数。 */
    @GetMapping("/leaf-counts")
    @PreAuthorize(VIEW)
    public ApiResponse<Map<String, Long>> leafCounts(@RequestParam String businessLineCode) {
        return ApiResponse.success(service.leafCounts(businessLineCode));
    }

    @GetMapping("/export")
    @PreAuthorize(EDIT)
    public ResponseEntity<byte[]> export(
            @RequestParam String businessLineCode,
            @RequestParam(required = false) String systemName,
            @RequestParam(required = false) List<Long> moduleIds,
            @RequestParam(defaultValue = "false") boolean leafLevel,
            @RequestParam(required = false) Long intakeId,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) String priority,
            @RequestParam(required = false) String caseType,
            @RequestParam(required = false) String keyword) throws IOException {
        TestCaseFilter filter = TestCaseFilter.of(businessLineCode, systemName, moduleIds, leafLevel, intakeId, status,
                priority, caseType, keyword, 1, 1).unpaged(5000);
        return attachment(service.export(filter), "用例-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmm")) + ".xlsx");
    }

    @GetMapping("/import-template")
    @PreAuthorize(EDIT)
    public ResponseEntity<byte[]> template() throws IOException {
        return attachment(service.template(), "用例导入模板.xlsx");
    }

    @PostMapping(value = "/import", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @PreAuthorize(EDIT)
    public ApiResponse<TestCaseImportResult> importExcel(@RequestParam("file") MultipartFile file,
                                                         @RequestParam String businessLineCode,
                                                         @RequestParam(required = false) String systemName,
                                                         @RequestParam(required = false) Long moduleId,
                                                         Authentication authentication) throws IOException {
        return ApiResponse.success(service.importExcel(file.getInputStream(), businessLineCode, systemName, moduleId,
                authentication.getName()));
    }

    private static ResponseEntity<byte[]> attachment(byte[] bytes, String fileName) {
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(XLSX))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        ContentDisposition.attachment().filename(fileName, StandardCharsets.UTF_8).build().toString())
                .body(bytes);
    }
}
