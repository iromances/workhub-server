package cn.aslight.workhub.controller.system;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.common.api.PageResponse;
import cn.aslight.workhub.model.system.SysPageResponse;
import cn.aslight.workhub.model.system.SysPasswordResetResponse;
import cn.aslight.workhub.model.system.SysUserCreateResponse;
import cn.aslight.workhub.model.system.SysUserHistoryResponse;
import cn.aslight.workhub.model.system.SysUserPasswordRequest;
import cn.aslight.workhub.model.system.SysUserResponse;
import cn.aslight.workhub.model.system.SysUserRoleRequest;
import cn.aslight.workhub.model.system.SysUserSaveRequest;
import cn.aslight.workhub.model.system.SysUserStatusRequest;
import cn.aslight.workhub.model.system.WecomCandidateResponse;
import cn.aslight.workhub.model.system.WecomLinkRequest;
import cn.aslight.workhub.model.system.WecomLinkResponse;
import cn.aslight.workhub.model.system.WecomSyncResponse;
import cn.aslight.workhub.service.system.UserHistoryService;
import cn.aslight.workhub.service.system.UserManagementService;
import cn.aslight.workhub.service.system.WecomContactSyncService;
import cn.aslight.workhub.service.system.WecomUserLinkService;
import jakarta.servlet.http.HttpServletRequest;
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
 * 系统账号管理控制器。
 */
@RestController
@RequestMapping("/api/system/users")
public class UserManagementController {

    private final UserManagementService userManagementService;
    private final UserHistoryService userHistoryService;
    private final WecomUserLinkService wecomUserLinkService;
    private final WecomContactSyncService wecomContactSyncService;

    public UserManagementController(UserManagementService userManagementService,
                                    UserHistoryService userHistoryService,
                                    WecomUserLinkService wecomUserLinkService,
                                    WecomContactSyncService wecomContactSyncService) {
        this.userManagementService = userManagementService;
        this.userHistoryService = userHistoryService;
        this.wecomUserLinkService = wecomUserLinkService;
        this.wecomContactSyncService = wecomContactSyncService;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('system:user:view') or hasAuthority('system:user:manage')")
    public ApiResponse<PageResponse<SysUserResponse>> list(@RequestParam(required = false) String keyword,
                                                           @RequestParam(required = false) String status,
                                                           @RequestParam(defaultValue = "false") boolean wecomUnlinked,
                                                           @RequestParam(defaultValue = "1") int page,
                                                           @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResponse.success(toPage(userManagementService.list(keyword, status, wecomUnlinked, page, pageSize)));
    }

    /** 只补当前页已关联、尚未同步到本地的在职成员资料，不执行通讯录同步。 */
    @GetMapping("/wecom-profiles")
    @PreAuthorize("hasAuthority('system:user:view') or hasAuthority('system:user:manage')")
    public ApiResponse<List<WecomCandidateResponse>> wecomProfiles(@RequestParam List<Long> ids) {
        return ApiResponse.success(wecomUserLinkService.linkedProfiles(ids));
    }

    /** 手动同步企微通讯录。dryRun=true 只返回计划（将建号、将停用、建议关联），不写库、不写审计。 */
    @PostMapping("/wecom-sync")
    @PreAuthorize("hasAuthority('system:user:manage')")
    public ApiResponse<WecomSyncResponse> wecomSync(@RequestParam(defaultValue = "false") boolean dryRun) {
        return ApiResponse.success(wecomContactSyncService.sync(dryRun));
    }

    /** 可以关联到这个账号的企微成员候选，只读；供编辑弹窗在没有关联时提示一键关联。 */
    @GetMapping("/{id}/wecom-candidates")
    @PreAuthorize("hasAuthority('system:user:update') or hasAuthority('system:user:manage')")
    public ApiResponse<List<WecomCandidateResponse>> wecomCandidates(@PathVariable Long id) {
        return ApiResponse.success(userManagementService.wecomCandidates(id));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('system:user:create') or hasAuthority('system:user:manage')")
    public ApiResponse<SysUserCreateResponse> create(@Valid @RequestBody SysUserSaveRequest request,
                                                     Authentication authentication,
                                                     HttpServletRequest httpRequest) {
        return ApiResponse.success(userManagementService.create(request, authentication.getName(), clientIp(httpRequest)));
    }

    @PutMapping("/{id}")
    @PreAuthorize("hasAuthority('system:user:update') or hasAuthority('system:user:manage')")
    public ApiResponse<SysUserResponse> update(@PathVariable Long id,
                                               @Valid @RequestBody SysUserSaveRequest request,
                                               Authentication authentication,
                                               HttpServletRequest httpRequest) {
        return ApiResponse.success(userManagementService.update(id, request, authentication.getName(), clientIp(httpRequest)));
    }

    @PostMapping("/{id}/status")
    @PreAuthorize("hasAuthority('system:user:status') or hasAuthority('system:user:manage')")
    public ApiResponse<SysUserResponse> updateStatus(@PathVariable Long id,
                                                     @Valid @RequestBody SysUserStatusRequest request,
                                                     Authentication authentication,
                                                     HttpServletRequest httpRequest) {
        return ApiResponse.success(userManagementService.updateStatus(id, request, authentication.getName(), clientIp(httpRequest)));
    }

    @PostMapping("/{id}/password/reset")
    @PreAuthorize("hasAuthority('system:user:reset-password') or hasAuthority('system:user:manage')")
    public ApiResponse<SysPasswordResetResponse> resetPassword(@PathVariable Long id,
                                                               Authentication authentication,
                                                               HttpServletRequest httpRequest) {
        return ApiResponse.success(userManagementService.resetPassword(id, authentication.getName(), clientIp(httpRequest)));
    }

    /** 管理员为指定账号设置新密码；与重置密码同一权限。 */
    @PostMapping("/{id}/password")
    @PreAuthorize("hasAuthority('system:user:reset-password') or hasAuthority('system:user:manage')")
    public ApiResponse<Void> changePassword(@PathVariable Long id,
                                            @Valid @RequestBody SysUserPasswordRequest request,
                                            Authentication authentication,
                                            HttpServletRequest httpRequest) {
        userManagementService.changePassword(id, request, authentication.getName(), clientIp(httpRequest));
        return ApiResponse.success();
    }

    /** 按手机号或邮箱解析企业微信 userid，只读不写库；供账号弹窗的「同步」与新建保存前的自动关联使用。 */
    @PostMapping("/wecom-link/resolve")
    @PreAuthorize("hasAuthority('system:user:create') or hasAuthority('system:user:update') or hasAuthority('system:user:manage')")
    public ApiResponse<WecomLinkResponse> resolveWecomLink(@RequestBody WecomLinkRequest request) {
        return ApiResponse.success(wecomUserLinkService.resolve(request.getUserId(), request.getMobile(), request.getEmail()));
    }

    @GetMapping("/{id}/history")
    @PreAuthorize("hasAuthority('system:user:view') or hasAuthority('system:user:manage')")
    public ApiResponse<PageResponse<SysUserHistoryResponse>> history(@PathVariable Long id,
                                                                     @RequestParam(defaultValue = "ALL") String category,
                                                                     @RequestParam(defaultValue = "1") int page,
                                                                     @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResponse.success(toPage(userHistoryService.history(id, category, page, pageSize)));
    }

    @GetMapping("/{id}/roles")
    @PreAuthorize("hasAuthority('system:user:view') or hasAuthority('system:user:manage')")
    public ApiResponse<List<Long>> roles(@PathVariable Long id) {
        return ApiResponse.success(userManagementService.roleIds(id));
    }

    @PutMapping("/{id}/roles")
    @PreAuthorize("hasAuthority('system:user:assign-role') or hasAuthority('system:user:manage')")
    public ApiResponse<List<Long>> updateRoles(@PathVariable Long id,
                                               @RequestBody SysUserRoleRequest request,
                                               Authentication authentication,
                                               HttpServletRequest httpRequest) {
        return ApiResponse.success(userManagementService.updateRoles(id, request, authentication.getName(), clientIp(httpRequest)));
    }

    private static <T> PageResponse<T> toPage(SysPageResponse<T> page) {
        return new PageResponse<>(page.total(), page.items());
    }

    private String clientIp(HttpServletRequest request) {
        String forwardedFor = request.getHeader("X-Forwarded-For");
        if (forwardedFor != null && !forwardedFor.isBlank()) {
            return forwardedFor.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }
}
