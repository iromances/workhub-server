package cn.aslight.workhub.controller.mcp;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.mcp.McpApprovalDecisionRequest;
import cn.aslight.workhub.model.mcp.McpApprovalResponse;
import cn.aslight.workhub.service.mcp.McpApprovalService;
import cn.aslight.workhub.service.mcp.McpGovernanceConfigService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * MCP 高风险调用人工二次授权审批控制器。
 */
@RestController
@RequestMapping("/api/mcp/approvals")
public class McpApprovalController {

    private final McpApprovalService approvalService;
    private final McpGovernanceConfigService governanceConfigService;

    public McpApprovalController(McpApprovalService approvalService,
                                 McpGovernanceConfigService governanceConfigService) {
        this.approvalService = approvalService;
        this.governanceConfigService = governanceConfigService;
    }

    @GetMapping
    public ApiResponse<List<McpApprovalResponse>> list(@RequestParam(required = false) String status,
                                                       Authentication authentication,
                                                       HttpServletRequest request) {
        return ApiResponse.success(approvalService.listForUser(
                status,
                operator(authentication),
                canViewAll(authentication),
                governanceConfigService.resolveBaseUrl(request)
        ));
    }

    @GetMapping("/{approvalNo}")
    public ApiResponse<McpApprovalResponse> detail(@PathVariable String approvalNo,
                                                   Authentication authentication,
                                                   HttpServletRequest request) {
        return ApiResponse.success(approvalService.getDetail(
                approvalNo,
                operator(authentication),
                canViewAll(authentication),
                governanceConfigService.resolveBaseUrl(request)
        ));
    }

    @PostMapping("/{approvalNo}/approve")
    public ApiResponse<McpApprovalResponse> approve(@PathVariable String approvalNo,
                                                    @RequestBody(required = false) McpApprovalDecisionRequest body,
                                                    Authentication authentication,
                                                    HttpServletRequest request) {
        return ApiResponse.success(approvalService.approve(
                approvalNo,
                operator(authentication),
                body == null ? null : body.comment(),
                governanceConfigService.resolveBaseUrl(request),
                clientIp(request)
        ));
    }

    @PostMapping("/{approvalNo}/reject")
    public ApiResponse<McpApprovalResponse> reject(@PathVariable String approvalNo,
                                                   @RequestBody(required = false) McpApprovalDecisionRequest body,
                                                   Authentication authentication,
                                                   HttpServletRequest request) {
        return ApiResponse.success(approvalService.reject(
                approvalNo,
                operator(authentication),
                body == null ? null : body.comment(),
                governanceConfigService.resolveBaseUrl(request),
                clientIp(request)
        ));
    }

    private String operator(Authentication authentication) {
        return authentication == null ? null : authentication.getName();
    }

    private boolean canViewAll(Authentication authentication) {
        if (authentication == null) {
            return false;
        }
        Set<String> perms = authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .collect(Collectors.toSet());
        return perms.contains("ops:mcp-approval:view")
                || perms.contains("ops:mcp-approval:approve")
                || perms.contains("ops:mcp-governance:manage")
                || perms.contains("ops:mcp-resource:manage");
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
