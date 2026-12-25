package cn.aslight.workhub.controller.im;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.im.ImAccessUpdateRequest;
import cn.aslight.workhub.model.im.ImAgentBindRequest;
import cn.aslight.workhub.model.im.ImAgentBindingResult;
import cn.aslight.workhub.model.im.ImAgentCreateRequest;
import cn.aslight.workhub.model.im.ImAgentRenameRequest;
import cn.aslight.workhub.model.im.ImAgentRenameResponse;
import cn.aslight.workhub.model.im.ImAgentStatusResponse;
import cn.aslight.workhub.model.im.ImEmployeesResponse;
import cn.aslight.workhub.model.im.ImRemovedResponse;
import cn.aslight.workhub.service.im.ImBindingService;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 接入平台调 WorkHub 的系统间接口（REQ-f28567e3，Design 3.2），前缀 /api/agent/integration。
 *
 * <p>不走登录：入口由 {@code ImIntegrationTokenFilter} 按约定密钥把关，没有配置密钥时一律拒绝；通过后请求上的主体是固定的系统主体
 * （workhub-agent-integration），不代表任何员工。失败时由 {@link ImExceptionHandler} 按 Design 3.2 的表返回 HTTP 状态和 data.errorCode：
 * {@code ImBindingService.BindingException} 换算成表里的错误码，{@code ImAgentClientException} 自动换算成 422 或 502，
 * 参数不合法是 400。
 *
 * <p>类上的 @PreAuthorize 是第二道锁：这些接口只认过滤器给出的系统身份。请求不是带着这个身份进来的（例如路径写法特殊、
 * 绕过了过滤器），到了这里也不会执行。它不是给员工用的权限码，在接入平台里 @ 数字员工仍然不设权限码。
 *
 * <p>七个接口都只做参数绑定和转调，规则在 {@link ImBindingService}。任何返回里都不带分身密钥。
 */
@RestController
@RequestMapping("/api/agent/integration")
@PreAuthorize("hasAuthority('ROLE_AGENT_INTEGRATION')")
public class ImIntegrationController {

    private final ImBindingService bindings;

    public ImIntegrationController(ImBindingService bindings) {
        this.bindings = bindings;
    }

    /** 新建并绑定。按 agentId 幂等，重复调用返回第一次的结果。 */
    @PostMapping("/agents")
    public ApiResponse<ImAgentBindingResult> create(@Valid @RequestBody ImAgentCreateRequest request) {
        return ApiResponse.success(bindings.createAndBind(request));
    }

    /** 绑定已有数字员工。非公共员工要求 owner 就是归属人；公共员工任何已对应的平台用户都可以发起。 */
    @PostMapping("/agents/{agentId}/bind")
    public ApiResponse<ImAgentBindingResult> bind(@PathVariable String agentId,
                                                  @Valid @RequestBody ImAgentBindRequest request) {
        return ApiResponse.success(bindings.bindExisting(agentId, request));
    }

    /** 改名，只改接入平台侧显示名。 */
    @PutMapping("/agents/{agentId}")
    public ApiResponse<ImAgentRenameResponse> rename(@PathVariable String agentId,
                                                     @Valid @RequestBody ImAgentRenameRequest request) {
        return ApiResponse.success(bindings.rename(agentId, request));
    }

    /**
     * 更新接入密钥（T-21）。先用新密钥调平台 /me 核对，通过才保存：被拒或编号对不上是 422 AGENT_TOKEN_INVALID，调不通是 502 AGENT_UNREACHABLE。
     * 密钥失效的绑定回到启用；传入与现有相同的值也返回 200。
     */
    @PutMapping("/agents/{agentId}/access")
    public ApiResponse<ImAgentBindingResult> updateAccess(@PathVariable String agentId,
                                                          @Valid @RequestBody ImAccessUpdateRequest request) {
        return ApiResponse.success(bindings.updateAccess(agentId, request));
    }

    /** 状态。 */
    @GetMapping("/agents/{agentId}")
    public ApiResponse<ImAgentStatusResponse> state(@PathVariable String agentId) {
        return ApiResponse.success(bindings.state(agentId));
    }

    /** 删除同步：停心跳、停用数字员工、在途任务按失败交回。幂等，本来就没有绑定时也返回 removed=true。 */
    @DeleteMapping("/agents/{agentId}")
    public ApiResponse<ImRemovedResponse> remove(@PathVariable String agentId) {
        return ApiResponse.success(bindings.remove(agentId));
    }

    /** 可用员工清单。userId 与 email 至少给一个。 */
    @GetMapping("/employees")
    public ApiResponse<ImEmployeesResponse> employees(@RequestParam(required = false) String userId,
                                                      @RequestParam(required = false) String email) {
        return ApiResponse.success(bindings.employees(userId, email));
    }
}
