package cn.aslight.workhub.controller.im;

import cn.aslight.workhub.common.api.ApiResponse;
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

/**
 * IM 接入管理的登录态接口（REQ-f28567e3，Design 3.4），前缀 /api/agents/im，权限 agent:im:manage。
 * 每个方法各自写 @PreAuthorize：员工设置页的「开放到 IM」等只要求 agent:view，不能在类上统一限定。
 *
 * <p>账号对应（T-04）和绑定列表（T-05）在这里。按数字员工访问的那组接口（绑定状态、开放到 IM、手工绑定、IM 任务列表）
 * 在 {@link AgentImController}，路径是 /api/agents/{agentId}/im/...，与本类不冲突。
 */
@RestController
@RequestMapping("/api/agents/im")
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
    @PreAuthorize("hasAuthority('agent:im:manage')")
    public ApiResponse<ImBindingListResponse> bindings() {
        return ApiResponse.success(new ImBindingListResponse(bindingService.listBindings()));
    }

    // ================= 账号对应 =================

    /** 已对应和待对应的 IM 用户。 */
    @GetMapping("/identities")
    @PreAuthorize("hasAuthority('agent:im:manage')")
    public ApiResponse<ImIdentityListResponse> identities() {
        return ApiResponse.success(new ImIdentityListResponse(identityService.listBound(), identityService.listUnmapped()));
    }

    /** 把 IM 用户对应到 WorkHub 账号。该 IM 用户或该账号已经对应过返回 409；账号不存在或已停用返回 400。 */
    @PutMapping("/identities/{imUserId}")
    @PreAuthorize("hasAuthority('agent:im:manage')")
    public ApiResponse<ImIdentityView> bindIdentity(@PathVariable String imUserId,
                                                    @Valid @RequestBody ImIdentityBindRequest request,
                                                    Authentication authentication,
                                                    HttpServletRequest httpRequest) {
        return ApiResponse.success(identityService.bindByAdmin(imUserId, request.username(),
                authentication == null ? null : authentication.getName(), clientIp(httpRequest)));
    }

    /** 取消对应；这个 IM 用户本来就没有对应时 removed 为 false。 */
    @DeleteMapping("/identities/{imUserId}")
    @PreAuthorize("hasAuthority('agent:im:manage')")
    public ApiResponse<ImIdentityUnbindResponse> unbindIdentity(@PathVariable String imUserId,
                                                                Authentication authentication,
                                                                HttpServletRequest httpRequest) {
        return ApiResponse.success(new ImIdentityUnbindResponse(identityService.unbind(imUserId,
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
