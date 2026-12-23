package cn.aslight.workhub.controller.intake;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.common.api.PageResponse;
import cn.aslight.workhub.model.intake.IntakeRequestDecisionRequest;
import cn.aslight.workhub.model.intake.IntakeRequestDetailResponse;
import cn.aslight.workhub.model.intake.IntakeRequestForm;
import cn.aslight.workhub.model.intake.IntakeRequestSummaryResponse;
import cn.aslight.workhub.model.intake.IntakeUserRef;
import cn.aslight.workhub.service.attachment.AttachmentService;
import cn.aslight.workhub.service.intake.IntakeRequestService;
import jakarta.validation.Valid;
import org.springframework.core.io.Resource;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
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
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.List;

/**
 * 需求单与立项审批（REQ-d4ba7da5，Design 3.2）：提出人提单、撤回、重新提交，审批人同意、驳回。
 *
 * <p>候选、新建要「新建需求单」权限；列表按范围要「我的需求单」或「待我审批」之一，具体哪一个在服务里查。
 * 详情、附件下载、撤回、重新提交、审批不挂权限码：提出人只有「我的需求单」，挂了会把自己挡住，
 * 能不能做由服务按「提出人、本轮审批人」等规则判断。</p>
 */
@RestController
@RequestMapping("/api/intake-requests")
public class IntakeRequestController {
    private static final String CREATE = "hasAuthority('intake:request:create')";

    private final IntakeRequestService service;

    public IntakeRequestController(IntakeRequestService service) {
        this.service = service;
    }

    @GetMapping("/owner-options")
    @PreAuthorize(CREATE)
    public ApiResponse<List<IntakeUserRef>> ownerOptions() {
        return ApiResponse.success(service.ownerOptions());
    }

    /** 创建并提交。表单是 multipart：文本字段加文件，日期和布尔都按文本传，由这里转成类型。 */
    @PostMapping
    @PreAuthorize(CREATE)
    public ApiResponse<IntakeRequestDetailResponse> create(
            @RequestParam(required = false) String requirementType,
            @RequestParam(required = false) String title,
            @RequestParam(required = false) String summary,
            @RequestParam(required = false) String subsidiary,
            @RequestParam(required = false) String businessLineCode,
            @RequestParam(required = false) String devOwnerUserName,
            @RequestParam(required = false) String qualityOwnerUserName,
            @RequestParam(required = false) String expectedDate,
            @RequestParam(required = false) String estimatedEffort,
            @RequestParam(required = false) String etcBusiness,
            @RequestParam(required = false) String remark,
            @RequestParam(name = "files", required = false) List<MultipartFile> files,
            Authentication authentication) {
        IntakeRequestForm form = new IntakeRequestForm(requirementType, title, summary, subsidiary, businessLineCode,
                devOwnerUserName, qualityOwnerUserName, expectedDate(expectedDate), estimatedEffort,
                etcBusiness(etcBusiness), remark);
        return ApiResponse.success(service.create(form, files, authentication.getName()));
    }

    /** 三个范围：我提的（可按状态、提交时间筛）、待我审批、我已处理的。 */
    @GetMapping
    @PreAuthorize("hasAuthority('intake:request:view') or hasAuthority('intake:approval:view')")
    public ApiResponse<PageResponse<IntakeRequestSummaryResponse>> page(
            @RequestParam(required = false) String scope,
            @RequestParam(required = false) String status,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) LocalDateTime to,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "10") int pageSize,
            Authentication authentication) {
        IntakeRequestService.Page result = service.page(scope, status, from, to, page, pageSize, authentication.getName());
        return ApiResponse.success(new PageResponse<>(result.total(), result.items()));
    }

    @GetMapping("/{id}")
    public ApiResponse<IntakeRequestDetailResponse> detail(@PathVariable Long id, Authentication authentication) {
        return ApiResponse.success(service.detail(id, authentication.getName()));
    }

    /**
     * 下载需求单附件。不走通用附件接口：那个接口要求需求查看权限，提出人没有。
     * 文件名可能带中文，用 RFC 5987 的 filename* 传，浏览器才能还原。
     */
    @GetMapping("/{id}/attachments/{attachmentId}")
    public ResponseEntity<Resource> download(@PathVariable Long id,
                                             @PathVariable Long attachmentId,
                                             Authentication authentication) {
        AttachmentService.AttachmentResource attachment = service.loadAttachment(id, attachmentId, authentication.getName());
        String contentType = attachment.entity().getContentType() == null
                ? MediaType.APPLICATION_OCTET_STREAM_VALUE
                : attachment.entity().getContentType();
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, contentType)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(attachment.entity().getFileName(), StandardCharsets.UTF_8)
                        .build()
                        .toString())
                .body(attachment.resource());
    }

    @PostMapping("/{id}/withdraw")
    public ApiResponse<IntakeRequestDetailResponse> withdraw(@PathVariable Long id, Authentication authentication) {
        return ApiResponse.success(service.withdraw(id, authentication.getName()));
    }

    /** 已驳回、已撤回的单修改后重新提交。字段同创建，另带要保留的旧附件 id。 */
    @PutMapping("/{id}/resubmit")
    public ApiResponse<IntakeRequestDetailResponse> resubmit(
            @PathVariable Long id,
            @RequestParam(required = false) String requirementType,
            @RequestParam(required = false) String title,
            @RequestParam(required = false) String summary,
            @RequestParam(required = false) String subsidiary,
            @RequestParam(required = false) String businessLineCode,
            @RequestParam(required = false) String devOwnerUserName,
            @RequestParam(required = false) String qualityOwnerUserName,
            @RequestParam(required = false) String expectedDate,
            @RequestParam(required = false) String estimatedEffort,
            @RequestParam(required = false) String etcBusiness,
            @RequestParam(required = false) String remark,
            @RequestParam(name = "keepAttachmentIds", required = false) List<Long> keepAttachmentIds,
            @RequestParam(name = "files", required = false) List<MultipartFile> files,
            Authentication authentication) {
        IntakeRequestForm form = new IntakeRequestForm(requirementType, title, summary, subsidiary, businessLineCode,
                devOwnerUserName, qualityOwnerUserName, expectedDate(expectedDate), estimatedEffort,
                etcBusiness(etcBusiness), remark);
        return ApiResponse.success(service.resubmit(id, form, keepAttachmentIds, files, authentication.getName()));
    }

    /** 审批人处理当前节点：同意，或驳回（驳回必须填意见，由服务校验）。 */
    @PostMapping("/{id}/decisions")
    public ApiResponse<IntakeRequestDetailResponse> decide(@PathVariable Long id,
                                                           @Valid @RequestBody IntakeRequestDecisionRequest request,
                                                           Authentication authentication) {
        return ApiResponse.success(service.decide(id, request.action(), request.opinion(), authentication.getName()));
    }

    /** 预估时间按 yyyy-MM-dd 传；格式不对时给一句能看懂的话，不用框架的「格式不正确」。 */
    private static LocalDate expectedDate(String raw) {
        String value = raw == null || raw.isBlank() ? null : raw.trim();
        if (value == null) {
            return null;
        }
        try {
            return LocalDate.parse(value, DateTimeFormatter.ISO_LOCAL_DATE);
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException("预估时间的格式应为 yyyy-MM-dd");
        }
    }

    /** 是否属 ETC 业务按文本 true / false 传。 */
    private static Boolean etcBusiness(String raw) {
        String value = raw == null || raw.isBlank() ? null : raw.trim();
        if (value == null) {
            return null;
        }
        if ("true".equalsIgnoreCase(value)) {
            return Boolean.TRUE;
        }
        if ("false".equalsIgnoreCase(value)) {
            return Boolean.FALSE;
        }
        throw new IllegalArgumentException("是否属 ETC 业务只能填 true 或 false");
    }
}
