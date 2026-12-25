package cn.aslight.workhub.controller.im;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.im.ImAgentLinkView;
import cn.aslight.workhub.model.im.ImBindingListResponse;
import cn.aslight.workhub.model.im.ImIdentityBindRequest;
import cn.aslight.workhub.model.im.ImIdentityListResponse;
import cn.aslight.workhub.model.im.ImIdentityUnbindResponse;
import cn.aslight.workhub.model.im.ImIdentityView;
import cn.aslight.workhub.service.im.ImBindingService;
import cn.aslight.workhub.service.im.ImIdentityService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Agent 接入管理的登录态接口（REQ-f28567e3，Design 3.4、3.12），前缀 /api/agents/integration，权限 agent:integration:manage。
 * 每个方法各自写 @PreAuthorize：员工设置页的「开放给接入平台」等只要求 agent:view，不能在类上统一限定。
 *
 * <p>账号对应（T-04）、绑定列表（T-05）和关联清单在这里。按数字员工访问的那组接口（绑定状态、开放给接入平台、手工绑定、平台任务列表、
 * 关联清单与解除）在 {@link AgentImController}，路径是 /api/agents/{agentId}/integration/...。
 * 本类的 /links 是字面路径，与它的 /{agentId}/integration/links 并存时 Spring 按更具体的那个匹配，不冲突。
 */
@RestController
@RequestMapping("/api/agents/integration")
public class ImAdminController {

    private final ImIdentityService identityService;
    private final ImBindingService bindingService;

    public ImAdminController(ImIdentityService identityService, ImBindingService bindingService) {
        this.identityService = identityService;
        this.bindingService = bindingService;
    }

    // ================= 绑定 =================

    /** 全部绑定，新的在前。每项带 agentEnabled（数字员工自己的启停）。 */
    @GetMapping("/bindings")
    @PreAuthorize("hasAuthority('agent:integration:manage')")
    public ApiResponse<ImBindingListResponse> bindings() {
        return ApiResponse.success(new ImBindingListResponse(bindingService.listBindings()));
    }

    // ================= 关联（Design 3.12） =================

    /** 全部启用中的关联，新的在前（Agent 接入管理页的关联清单）。不带员工名：页面拿 agentId 去绑定列表里对。 */
    @GetMapping("/links")
    @PreAuthorize("hasAuthority('agent:integration:manage')")
    public ApiResponse<List<ImAgentLinkView>> links() {
        return ApiResponse.success(bindingService.activeLinks());
    }

    // ================= 账号对应 =================

    /** 已对应和待对应的平台用户。 */
    @GetMapping("/identities")
    @PreAuthorize("hasAuthority('agent:integration:manage')")
    public ApiResponse<ImIdentityListResponse> identities() {
        return ApiResponse.success(new ImIdentityListResponse(identityService.listBound(), identityService.listUnmapped()));
    }

    /** 把平台用户对应到 WorkHub 账号。该平台用户或该账号已经对应过返回 409；账号不存在或已停用返回 400。 */
    @PutMapping("/identities/{userId}")
    @PreAuthorize("hasAuthority('agent:integration:manage')")
    public ApiResponse<ImIdentityView> bindIdentity(@PathVariable String userId,
                                                    @Valid @RequestBody ImIdentityBindRequest request,
                                                    Authentication authentication,
                                                    HttpServletRequest httpRequest) {
        return ApiResponse.success(identityService.bindByAdmin(userId, request.username(),
                authentication == null ? null : authentication.getName(), clientIp(httpRequest)));
    }

    /** 取消对应；这个平台用户本来就没有对应时 removed 为 false。 */
    @DeleteMapping("/identities/{userId}")
    @PreAuthorize("hasAuthority('agent:integration:manage')")
    public ApiResponse<ImIdentityUnbindResponse> unbindIdentity(@PathVariable String userId,
                                                                Authentication authentication,
                                                                HttpServletRequest httpRequest) {
        return ApiResponse.success(new ImIdentityUnbindResponse(identityService.unbind(userId,
                authentication == null ? null : authentication.getName(), clientIp(httpRequest))));
    }

    private String clientIp(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        String forwardedFor = request.getHeader("X-Forwarded-For");
        if (forwardedFor != null && !forwardedFor.isBlank()) {
            return forwardedFor.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }
}
