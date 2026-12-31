package cn.aslight.workhub.controller.intake;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.intake.IntakeDetailResponse;
import cn.aslight.workhub.model.intake.WecomApproval;
import cn.aslight.workhub.service.intake.WecomApprovalService;
import cn.aslight.workhub.service.intake.WecomApprovalSyncService;
import jakarta.validation.Valid;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;

/**
 * 从授权的企业微信原生审批单录入待整理需求。
 * 查询与预览登录即可（REQ-d4ba7da5）：是审批人就能看自己的单，没有需求录入权限的人只能看「我」；
 * 立即同步与收录仍要求需求录入权限。
 */
@RestController
@RequestMapping("/api/intake/wecom-approvals")
public class WecomApprovalController {
    private static final String CREATE_PERMISSION = "intake:record:create";

    private final WecomApprovalService service;
    private final WecomApprovalSyncService syncService;

    public WecomApprovalController(WecomApprovalService service, WecomApprovalSyncService syncService) {
        this.service = service;
        this.syncService = syncService;
    }

    @PostMapping("/search")
    public ApiResponse<WecomApproval.Page> search(@Valid @RequestBody WecomApproval.Search request,
                                                 Authentication authentication) {
        return ApiResponse.success(service.search(request, authentication.getName(), canCreate(authentication)));
    }

    /** 立即同步一轮增量；已有一轮在跑或刚同步过时返回 skipped，不重复执行。 */
    @PostMapping("/sync")
    @PreAuthorize("hasAuthority('intake:record:create')")
    public ApiResponse<WecomApproval.SyncResult> sync(Authentication authentication) {
        return ApiResponse.success(syncService.runManual(authentication.getName()));
    }

    /** 预览实时读企微原单。有需求录入权限的人不按账号设限；没有的人只能看自己是审批人的单。 */
    @PostMapping("/preview")
    public ApiResponse<WecomApproval.Preview> preview(@Valid @RequestBody WecomApproval.Lookup request,
                                                     Authentication authentication) {
        return ApiResponse.success(service.preview(request.approvalCode(), authentication.getName(),
                canCreate(authentication)));
    }

    @PostMapping("/attachment")
    public ResponseEntity<byte[]> attachment(@Valid @RequestBody WecomApproval.AttachmentLookup request,
                                             Authentication authentication) {
        var file = service.attachment(request, authentication.getName(), canCreate(authentication));
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .header("X-Content-Type-Options", "nosniff")
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(file.filename(), StandardCharsets.UTF_8).build().toString())
                .contentType(MediaType.parseMediaType(file.contentType()))
                .contentLength(file.bytes().length)
                .body(file.bytes());
    }

    @PostMapping("/import")
    @PreAuthorize("hasAuthority('intake:record:create')")
    public ApiResponse<IntakeDetailResponse> importApproval(@Valid @RequestBody WecomApproval.Import request,
                                                          Authentication authentication) {
        return ApiResponse.success(service.importApproval(request, authentication.getName()));
    }

    private static boolean canCreate(Authentication authentication) {
        return authentication != null && authentication.getAuthorities() != null
                && authentication.getAuthorities().contains(new SimpleGrantedAuthority(CREATE_PERMISSION));
    }
}
