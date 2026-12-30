package cn.aslight.workhub.controller.mcp;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.common.api.PageResponse;
import cn.aslight.workhub.model.mcp.McpK8sClusterConnectionTestRequest;
import cn.aslight.workhub.model.mcp.McpK8sClusterResponse;
import cn.aslight.workhub.model.mcp.McpK8sClusterSaveRequest;
import cn.aslight.workhub.model.mcp.McpK8sConnectionTestResponse;
import cn.aslight.workhub.model.mcp.McpK8sTargetConnectionTestRequest;
import cn.aslight.workhub.model.mcp.McpK8sTargetResponse;
import cn.aslight.workhub.model.mcp.McpK8sTargetSaveRequest;
import cn.aslight.workhub.service.mcp.McpK8sService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.beans.factory.annotation.Autowired;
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

/** K8s 只读诊断目标的维护入口，与数据库、服务器目标共用 ops:mcp-resource:* 权限。 */
@RestController
@RequestMapping("/api/mcp/k8s")
public class McpK8sController {

    private final McpK8sService k8sService;

    @Autowired
    public McpK8sController(McpK8sService k8sService) {
        this.k8sService = k8sService;
    }

    @GetMapping("/clusters")
    @PreAuthorize("hasAuthority('ops:mcp-resource:view') or hasAuthority('ops:mcp-resource:manage')")
    public ApiResponse<PageResponse<McpK8sClusterResponse>> listClusters() {
        List<McpK8sClusterResponse> items = k8sService.listClusters();
        return ApiResponse.success(new PageResponse<>(items.size(), items));
    }

    @PostMapping("/clusters")
    @PreAuthorize("hasAuthority('ops:mcp-resource:create') or hasAuthority('ops:mcp-resource:manage')")
    public ApiResponse<McpK8sClusterResponse> createCluster(@Valid @RequestBody McpK8sClusterSaveRequest request,
                                                            Authentication authentication,
                                                            HttpServletRequest servletRequest) {
        return ApiResponse.success(k8sService.createCluster(request, operator(authentication), clientIp(servletRequest)));
    }

    @PutMapping("/clusters/{id}")
    @PreAuthorize("hasAuthority('ops:mcp-resource:update') or hasAuthority('ops:mcp-resource:manage')")
    public ApiResponse<McpK8sClusterResponse> updateCluster(@PathVariable Long id,
                                                            @Valid @RequestBody McpK8sClusterSaveRequest request,
                                                            Authentication authentication,
                                                            HttpServletRequest servletRequest) {
        return ApiResponse.success(k8sService.updateCluster(id, request, operator(authentication), clientIp(servletRequest)));
    }

    @DeleteMapping("/clusters/{id}")
    @PreAuthorize("hasAuthority('ops:mcp-resource:delete') or hasAuthority('ops:mcp-resource:manage')")
    public ApiResponse<Void> deleteCluster(@PathVariable Long id,
                                           Authentication authentication,
                                           HttpServletRequest servletRequest) {
        k8sService.deleteCluster(id, operator(authentication), clientIp(servletRequest));
        return ApiResponse.success(null);
    }

    @PostMapping("/clusters/test-connection")
    @PreAuthorize("""
            (#request.id == null and (
                hasAuthority('ops:mcp-resource:create') or hasAuthority('ops:mcp-resource:manage')
            )) or
            (#request.id != null and (
                hasAuthority('ops:mcp-resource:update') or hasAuthority('ops:mcp-resource:manage')
            ))
            """)
    public ApiResponse<McpK8sConnectionTestResponse> testClusterConnection(
            @Valid @RequestBody McpK8sClusterConnectionTestRequest request,
            Authentication authentication,
            HttpServletRequest servletRequest) {
        return ApiResponse.success(k8sService.testClusterConnection(
                request, operator(authentication), clientIp(servletRequest)));
    }

    @GetMapping("/targets")
    @PreAuthorize("hasAuthority('ops:mcp-resource:view') or hasAuthority('ops:mcp-resource:manage')")
    public ApiResponse<PageResponse<McpK8sTargetResponse>> listTargets(@RequestParam(required = false) String businessLineCode,
                                                                        @RequestParam(required = false) String environmentCode,
                                                                        @RequestParam(defaultValue = "false") boolean enabledOnly) {
        List<McpK8sTargetResponse> items = k8sService.listTargets(businessLineCode, environmentCode, enabledOnly);
        return ApiResponse.success(new PageResponse<>(items.size(), items));
    }

    @PostMapping("/targets")
    @PreAuthorize("hasAuthority('ops:mcp-resource:create') or hasAuthority('ops:mcp-resource:manage')")
    public ApiResponse<McpK8sTargetResponse> createTarget(@Valid @RequestBody McpK8sTargetSaveRequest request,
                                                          Authentication authentication,
                                                          HttpServletRequest servletRequest) {
        return ApiResponse.success(k8sService.createTarget(request, operator(authentication), clientIp(servletRequest)));
    }

    @PutMapping("/targets/{id}")
    @PreAuthorize("hasAuthority('ops:mcp-resource:update') or hasAuthority('ops:mcp-resource:manage')")
    public ApiResponse<McpK8sTargetResponse> updateTarget(@PathVariable Long id,
                                                          @Valid @RequestBody McpK8sTargetSaveRequest request,
                                                          Authentication authentication,
                                                          HttpServletRequest servletRequest) {
        return ApiResponse.success(k8sService.updateTarget(id, request, operator(authentication), clientIp(servletRequest)));
    }

    @DeleteMapping("/targets/{id}")
    @PreAuthorize("hasAuthority('ops:mcp-resource:delete') or hasAuthority('ops:mcp-resource:manage')")
    public ApiResponse<Void> deleteTarget(@PathVariable Long id,
                                          Authentication authentication,
                                          HttpServletRequest servletRequest) {
        k8sService.deleteTarget(id, operator(authentication), clientIp(servletRequest));
        return ApiResponse.success(null);
    }

    /** 只针对已保存的目标：核对命名空间可读、已登记的工作负载都存在。 */
    @PostMapping("/targets/test-connection")
    @PreAuthorize("hasAuthority('ops:mcp-resource:update') or hasAuthority('ops:mcp-resource:manage')")
    public ApiResponse<McpK8sConnectionTestResponse> testTargetConnection(
            @Valid @RequestBody McpK8sTargetConnectionTestRequest request,
            Authentication authentication,
            HttpServletRequest servletRequest) {
        return ApiResponse.success(k8sService.testTargetConnection(
                request, operator(authentication), clientIp(servletRequest)));
    }

    private static String operator(Authentication authentication) {
        return authentication == null ? null : authentication.getName();
    }

    private String clientIp(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }
}
