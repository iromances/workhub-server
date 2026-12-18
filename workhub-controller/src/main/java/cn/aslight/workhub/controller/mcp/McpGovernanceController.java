package cn.aslight.workhub.controller.mcp;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.mcp.McpGovernanceConfigResponse;
import cn.aslight.workhub.model.mcp.McpGovernanceConfigUpdateRequest;
import cn.aslight.workhub.model.mcp.McpOAuthClientResponse;
import cn.aslight.workhub.model.mcp.McpOAuthClientUpdateRequest;
import cn.aslight.workhub.model.mcp.McpOAuthSessionResponse;
import cn.aslight.workhub.model.mcp.McpPersonalTokenContextResponse;
import cn.aslight.workhub.model.mcp.McpPersonalTokenCreateRequest;
import cn.aslight.workhub.model.mcp.McpPersonalTokenCreateResponse;
import cn.aslight.workhub.model.mcp.McpPersonalTokenResponse;
import cn.aslight.workhub.model.mcp.McpPluginBundleResponse;
import cn.aslight.workhub.model.mcp.McpRiskRuleResponse;
import cn.aslight.workhub.model.mcp.McpRiskRuleSaveRequest;
import cn.aslight.workhub.model.mcp.McpRolePolicyResponse;
import cn.aslight.workhub.model.mcp.McpRolePolicySaveRequest;
import cn.aslight.workhub.service.mcp.McpCapabilityCatalog;
import cn.aslight.workhub.service.mcp.McpGovernanceConfigService;
import cn.aslight.workhub.service.mcp.McpOAuthService;
import cn.aslight.workhub.service.mcp.McpPersonalTokenService;
import cn.aslight.workhub.service.mcp.McpPluginBundleService;
import cn.aslight.workhub.service.mcp.McpRiskGovernanceService;
import cn.aslight.workhub.service.mcp.McpRolePolicyService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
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
import java.util.Set;
import java.util.stream.Collectors;

/**
 * MCP 开放治理、角色能力授权、风控规则、OAuth 会话/客户端与一键插件接入中心控制器。
 */
@RestController
@RequestMapping("/api/mcp")
public class McpGovernanceController {

    private final McpGovernanceConfigService governanceConfigService;
    private final McpCapabilityCatalog capabilityCatalog;
    private final McpRolePolicyService rolePolicyService;
    private final McpRiskGovernanceService riskGovernanceService;
    private final McpOAuthService oauthService;
    private final McpPersonalTokenService personalTokenService;
    private final McpPluginBundleService pluginBundleService;

    public McpGovernanceController(McpGovernanceConfigService governanceConfigService,
                                   McpCapabilityCatalog capabilityCatalog,
                                   McpRolePolicyService rolePolicyService,
                                   McpRiskGovernanceService riskGovernanceService,
                                   McpOAuthService oauthService,
                                   McpPersonalTokenService personalTokenService,
                                   McpPluginBundleService pluginBundleService) {
        this.governanceConfigService = governanceConfigService;
        this.capabilityCatalog = capabilityCatalog;
        this.rolePolicyService = rolePolicyService;
        this.riskGovernanceService = riskGovernanceService;
        this.oauthService = oauthService;
        this.personalTokenService = personalTokenService;
        this.pluginBundleService = pluginBundleService;
    }

    @GetMapping("/governance/capabilities")
    @PreAuthorize("hasAuthority('ops:mcp-resource:view') or hasAuthority('ops:mcp-resource:manage') or hasAuthority('ops:mcp-governance:manage') or hasAuthority('system:role:view') or hasAuthority('system:role:manage')")
    public ApiResponse<List<McpPluginBundleResponse.CapabilityGroupSummary>> capabilities() {
        return ApiResponse.success(capabilityCatalog.groupSummaries());
    }

    @GetMapping("/governance/config")
    @PreAuthorize("hasAuthority('ops:mcp-resource:view') or hasAuthority('ops:mcp-resource:manage') or hasAuthority('ops:mcp-governance:manage')")
    public ApiResponse<McpGovernanceConfigResponse> getConfig() {
        return ApiResponse.success(governanceConfigService.getResponse());
    }

    @PutMapping("/governance/config")
    @PreAuthorize("hasAuthority('ops:mcp-governance:manage') or hasAuthority('ops:mcp-resource:manage')")
    public ApiResponse<McpGovernanceConfigResponse> updateConfig(@RequestBody McpGovernanceConfigUpdateRequest request,
                                                                 Authentication authentication,
                                                                 HttpServletRequest httpRequest) {
        return ApiResponse.success(governanceConfigService.update(request, operator(authentication), clientIp(httpRequest)));
    }

    @GetMapping("/governance/role-policies")
    @PreAuthorize("hasAuthority('system:role:view') or hasAuthority('system:role:manage') or hasAuthority('ops:mcp-governance:manage') or hasAuthority('ops:mcp-resource:view')")
    public ApiResponse<List<McpRolePolicyResponse>> listRolePolicies() {
        return ApiResponse.success(rolePolicyService.listAllRolePolicies());
    }

    @GetMapping("/governance/role-policies/{roleId}")
    @PreAuthorize("hasAuthority('system:role:view') or hasAuthority('system:role:manage') or hasAuthority('ops:mcp-governance:manage') or hasAuthority('ops:mcp-resource:view')")
    public ApiResponse<McpRolePolicyResponse> getRolePolicy(@PathVariable Long roleId) {
        return ApiResponse.success(rolePolicyService.getRolePolicy(roleId));
    }

    @PutMapping("/governance/role-policies/{roleId}")
    @PreAuthorize("hasAuthority('system:role:assign-permission') or hasAuthority('system:role:manage') or hasAuthority('ops:mcp-governance:manage') or hasAuthority('ops:mcp-resource:manage')")
    public ApiResponse<McpRolePolicyResponse> saveRolePolicy(@PathVariable Long roleId,
                                                             @RequestBody McpRolePolicySaveRequest request,
                                                             Authentication authentication,
                                                             HttpServletRequest httpRequest) {
        return ApiResponse.success(rolePolicyService.saveRolePolicy(roleId, request, operator(authentication), clientIp(httpRequest)));
    }

    @GetMapping("/governance/risk-rules")
    @PreAuthorize("hasAuthority('ops:mcp-resource:view') or hasAuthority('ops:mcp-governance:manage') or hasAuthority('ops:mcp-resource:manage')")
    public ApiResponse<List<McpRiskRuleResponse>> listRiskRules() {
        return ApiResponse.success(riskGovernanceService.listRules());
    }

    @PostMapping("/governance/risk-rules")
    @PreAuthorize("hasAuthority('ops:mcp-governance:manage') or hasAuthority('ops:mcp-resource:manage')")
    public ApiResponse<McpRiskRuleResponse> createRiskRule(@RequestBody McpRiskRuleSaveRequest request,
                                                           Authentication authentication,
                                                           HttpServletRequest httpRequest) {
        return ApiResponse.success(riskGovernanceService.createRule(request, operator(authentication), clientIp(httpRequest)));
    }

    @PutMapping("/governance/risk-rules/{id}")
    @PreAuthorize("hasAuthority('ops:mcp-governance:manage') or hasAuthority('ops:mcp-resource:manage')")
    public ApiResponse<McpRiskRuleResponse> updateRiskRule(@PathVariable Long id,
                                                           @RequestBody McpRiskRuleSaveRequest request,
                                                           Authentication authentication,
                                                           HttpServletRequest httpRequest) {
        return ApiResponse.success(riskGovernanceService.updateRule(id, request, operator(authentication), clientIp(httpRequest)));
    }

    @DeleteMapping("/governance/risk-rules/{id}")
    @PreAuthorize("hasAuthority('ops:mcp-governance:manage') or hasAuthority('ops:mcp-resource:manage')")
    public ApiResponse<Void> deleteRiskRule(@PathVariable Long id,
                                            Authentication authentication,
                                            HttpServletRequest httpRequest) {
        riskGovernanceService.deleteRule(id, operator(authentication), clientIp(httpRequest));
        return ApiResponse.success();
    }

    @GetMapping("/governance/oauth-clients")
    @PreAuthorize("hasAuthority('ops:mcp-resource:view') or hasAuthority('ops:mcp-governance:manage') or hasAuthority('ops:mcp-resource:manage')")
    public ApiResponse<List<McpOAuthClientResponse>> listOAuthClients() {
        return ApiResponse.success(oauthService.listClients());
    }

    @PutMapping("/governance/oauth-clients/{id}")
    @PreAuthorize("hasAuthority('ops:mcp-governance:manage') or hasAuthority('ops:mcp-resource:manage')")
    public ApiResponse<McpOAuthClientResponse> updateOAuthClient(@PathVariable Long id,
                                                                 @RequestBody McpOAuthClientUpdateRequest request,
                                                                 Authentication authentication,
                                                                 HttpServletRequest httpRequest) {
        return ApiResponse.success(oauthService.updateClient(id, request, operator(authentication), clientIp(httpRequest)));
    }

    @GetMapping("/governance/oauth-sessions")
    @PreAuthorize("hasAuthority('ops:mcp-resource:view') or hasAuthority('ops:mcp-governance:manage') or hasAuthority('ops:mcp-resource:manage')")
    public ApiResponse<List<McpOAuthSessionResponse>> listOAuthSessions(
            @RequestParam(required = false) String userName,
            @RequestParam(defaultValue = "false") boolean activeOnly) {
        return ApiResponse.success(oauthService.listSessions(userName, activeOnly));
    }

    @PostMapping("/governance/oauth-sessions/{id}/revoke")
    @PreAuthorize("hasAuthority('ops:mcp-governance:manage') or hasAuthority('ops:mcp-resource:manage')")
    public ApiResponse<Void> revokeOAuthSession(@PathVariable Long id,
                                                Authentication authentication,
                                                HttpServletRequest httpRequest) {
        oauthService.revokeSession(id, operator(authentication), clientIp(httpRequest));
        return ApiResponse.success();
    }

    @GetMapping("/personal-tokens/context")
    public ApiResponse<McpPersonalTokenContextResponse> myPersonalTokenContext(
            Authentication authentication, HttpServletRequest httpRequest) {
        return ApiResponse.success(personalTokenService.myContext(operator(authentication), httpRequest));
    }

    @GetMapping("/personal-tokens")
    public ApiResponse<List<McpPersonalTokenResponse>> listMyPersonalTokens(Authentication authentication) {
        return ApiResponse.success(personalTokenService.listMyTokens(operator(authentication)));
    }

    @PostMapping("/personal-tokens")
    public ApiResponse<McpPersonalTokenCreateResponse> createMyPersonalToken(
            @RequestBody(required = false) McpPersonalTokenCreateRequest request,
            Authentication authentication,
            HttpServletRequest httpRequest) {
        return ApiResponse.success(personalTokenService.createToken(operator(authentication), request, clientIp(httpRequest)));
    }

    @PostMapping("/personal-tokens/{id}/revoke")
    public ApiResponse<Void> revokeMyPersonalToken(@PathVariable Long id,
                                                   Authentication authentication,
                                                   HttpServletRequest httpRequest) {
        Set<String> perms = permissions(authentication);
        boolean isAdmin = perms.contains("ops:mcp-governance:manage") || perms.contains("ops:mcp-resource:manage");
        personalTokenService.revokeMyToken(operator(authentication), id, isAdmin, clientIp(httpRequest));
        return ApiResponse.success();
    }

    @GetMapping("/access/plugin-bundle")
    public ApiResponse<McpPluginBundleResponse> pluginBundle(HttpServletRequest httpRequest) {
        return ApiResponse.success(pluginBundleService.buildBundle(httpRequest));
    }

    private String operator(Authentication authentication) {
        return authentication == null ? null : authentication.getName();
    }

    private Set<String> permissions(Authentication authentication) {
        if (authentication == null) {
            return Set.of();
        }
        return authentication.getAuthorities().stream()
                .map(GrantedAuthority::getAuthority)
                .collect(Collectors.toSet());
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
