package cn.aslight.workhub.controller.system;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.system.PermissionMatrixResponse;
import cn.aslight.workhub.model.system.SysPermissionResponse;
import cn.aslight.workhub.model.system.SysPermissionSaveRequest;
import cn.aslight.workhub.model.system.SysPermissionSortRequest;
import cn.aslight.workhub.model.system.SysPermissionStatusRequest;
import cn.aslight.workhub.model.system.SysRolePermissionGrantRequest;
import cn.aslight.workhub.model.system.SysRolePermissionRequest;
import cn.aslight.workhub.model.system.SysRolePermissionResponse;
import cn.aslight.workhub.service.system.PermissionManagementService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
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

import java.util.List;

/**
 * 权限管理控制器：权限树、权限矩阵、角色授权的写入，以及目录 / 菜单 / 按钮的维护。
 */
@RestController
@RequestMapping("/api/system")
public class PermissionManagementController {

    private final PermissionManagementService permissionManagementService;

    public PermissionManagementController(PermissionManagementService permissionManagementService) {
        this.permissionManagementService = permissionManagementService;
    }

    @GetMapping("/permission-matrix")
    @PreAuthorize("hasAuthority('system:permission:view') or hasAuthority('system:role:view') or hasAuthority('system:role:manage')")
    public ApiResponse<PermissionMatrixResponse> matrix(@RequestParam(required = false, defaultValue = "false") boolean includeDisabled) {
        return ApiResponse.success(permissionManagementService.matrix(includeDisabled));
    }

    @GetMapping("/permissions")
    @PreAuthorize("hasAuthority('system:permission:view') or hasAuthority('system:permission:manage') "
            + "or hasAuthority('system:role:view') or hasAuthority('system:role:manage')")
    public ApiResponse<List<SysPermissionResponse>> permissions(@RequestParam(required = false, defaultValue = "false") boolean includeDisabled) {
        return ApiResponse.success(permissionManagementService.permissionTree(includeDisabled));
    }

    @PostMapping("/permissions")
    @PreAuthorize("hasAuthority('system:permission:manage')")
    public ApiResponse<SysPermissionResponse> create(@Valid @RequestBody SysPermissionSaveRequest request,
                                                     Authentication authentication,
                                                     HttpServletRequest httpRequest) {
        return ApiResponse.success(permissionManagementService.create(request, authentication.getName(), clientIp(httpRequest)));
    }

    @PutMapping("/permissions/sort-order")
    @PreAuthorize("hasAuthority('system:permission:manage')")
    public ApiResponse<Void> updateSortOrder(@RequestBody SysPermissionSortRequest request,
                                             Authentication authentication,
                                             HttpServletRequest httpRequest) {
        permissionManagementService.updateSortOrder(request.getOrders(), authentication.getName(), clientIp(httpRequest));
        return ApiResponse.success();
    }

    @PutMapping("/permissions/{permissionCode}/status")
    @PreAuthorize("hasAuthority('system:permission:manage')")
    public ApiResponse<SysPermissionResponse> updateStatus(@PathVariable String permissionCode,
                                                           @RequestBody SysPermissionStatusRequest request,
                                                           Authentication authentication,
                                                           HttpServletRequest httpRequest) {
        return ApiResponse.success(permissionManagementService.updateStatus(permissionCode,
                request.getEnabled() != null && request.getEnabled(), authentication.getName(), clientIp(httpRequest)));
    }

    @PutMapping("/permissions/{permissionCode}")
    @PreAuthorize("hasAuthority('system:permission:manage')")
    public ApiResponse<SysPermissionResponse> update(@PathVariable String permissionCode,
                                                     @Valid @RequestBody SysPermissionSaveRequest request,
                                                     Authentication authentication,
                                                     HttpServletRequest httpRequest) {
        return ApiResponse.success(permissionManagementService.update(permissionCode, request, authentication.getName(), clientIp(httpRequest)));
    }

    @DeleteMapping("/permissions/{permissionCode}")
    @PreAuthorize("hasAuthority('system:permission:manage')")
    public ApiResponse<Void> delete(@PathVariable String permissionCode,
                                    Authentication authentication,
                                    HttpServletRequest httpRequest) {
        permissionManagementService.delete(permissionCode, authentication.getName(), clientIp(httpRequest));
        return ApiResponse.success();
    }

    /** 改矩阵里的一个单元格。 */
    @PutMapping("/roles/{roleId}/permissions/{permissionCode}")
    @PreAuthorize("hasAuthority('system:role:assign-permission') or hasAuthority('system:role:manage')")
    public ApiResponse<SysRolePermissionResponse> grant(@PathVariable Long roleId,
                                                        @PathVariable String permissionCode,
                                                        @RequestBody SysRolePermissionGrantRequest request,
                                                        Authentication authentication,
                                                        HttpServletRequest httpRequest) {
        boolean granted = request.getGranted() != null && request.getGranted();
        return ApiResponse.success(new SysRolePermissionResponse(permissionManagementService.grantCell(
                roleId, permissionCode, granted, authentication.getName(), clientIp(httpRequest))));
    }

    /** 按角色全量替换，供列头的批量操作使用；响应沿用既有的启用权限码数组，只发布后端时旧前端照常工作。 */
    @PutMapping("/roles/{roleId}/permissions")
    @PreAuthorize("hasAuthority('system:role:assign-permission') or hasAuthority('system:role:manage')")
    public ApiResponse<List<String>> replaceRolePermissions(@PathVariable Long roleId,
                                                            @RequestBody SysRolePermissionRequest request,
                                                            Authentication authentication,
                                                            HttpServletRequest httpRequest) {
        return ApiResponse.success(permissionManagementService.replaceRolePermissions(
                roleId, request.getPermissionCodes(), authentication.getName(), clientIp(httpRequest)));
    }

    private String clientIp(HttpServletRequest request) {
        String forwardedFor = request.getHeader("X-Forwarded-For");
        if (forwardedFor != null && !forwardedFor.isBlank()) {
            return forwardedFor.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }
}
