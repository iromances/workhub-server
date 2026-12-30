package cn.aslight.workhub.controller.im;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.im.ImAccessUpdateRequest;
import cn.aslight.workhub.model.im.ImAgentBindRequest;
import cn.aslight.workhub.model.im.ImAgentBindingResult;
import cn.aslight.workhub.model.im.ImAgentCreateRequest;
import cn.aslight.workhub.model.im.ImAgentCreateResult;
import cn.aslight.workhub.model.im.ImAgentLinkResult;
import cn.aslight.workhub.model.im.ImAgentLinkView;
import cn.aslight.workhub.model.im.ImAgentRenameRequest;
import cn.aslight.workhub.model.im.ImAgentRenameResponse;
import cn.aslight.workhub.model.im.ImAgentStatusResponse;
import cn.aslight.workhub.model.im.ImEmployeesResponse;
import cn.aslight.workhub.model.im.ImLinkRemovedResponse;
import cn.aslight.workhub.model.im.ImLinkRequest;
import cn.aslight.workhub.model.im.ImLinkUpdateRequest;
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

import java.util.List;

/**
 * 接入平台调 WorkHub 的系统间接口（REQ-f28567e3，Design 3.2、3.12），前缀 /api/agent/integration。
 *
 * <p>不走登录：入口由 {@code ImIntegrationTokenFilter} 按约定密钥把关，没有配置密钥时一律拒绝；通过后请求上的主体是固定的系统主体
 * （workhub-agent-integration），不代表任何员工。失败时由 {@link ImExceptionHandler} 按 Design 3.2 的表返回 HTTP 状态和 data.errorCode：
 * {@code ImBindingService.BindingException} 换算成表里的错误码，{@code ImAgentClientException} 自动换算成 422 或 502，
 * 参数不合法是 400。
 *
 * <p>类上的 @PreAuthorize 是第二道锁：这些接口只认过滤器给出的系统身份。请求不是带着这个身份进来的（例如路径写法特殊、
 * 绕过了过滤器），到了这里也不会执行。它不是给员工用的权限码，在接入平台里 @ 数字员工仍然不设权限码。
 *
 * <p>十一个接口都只做参数绑定和转调，规则在 {@link ImBindingService}。任何返回里都不带分身密钥和对方 Agent 给的凭据；
 * 关联凭据（link.credential）只在建立和重发的那一次返回。路径变量 {agentId} 都是接入平台里的 Agent 编号。
 */
@RestController
@RequestMapping("/api/agent/integration")
@PreAuthorize("hasAuthority('ROLE_AGENT_INTEGRATION')")
public class ImIntegrationController {

    private final ImBindingService bindings;

    public ImIntegrationController(ImBindingService bindings) {
        this.bindings = bindings;
    }

    /**
     * 新建并绑定。按 agentId 幂等，重复调用返回第一次的结果。
     * mode 为 CREATE（默认）时单纯创建；CREATE_AND_LINK 时同时关联请求里 link 描述的对方 Agent，关联凭据随 link 返回，只在这一次给。
     */
    @PostMapping("/agents")
    public ApiResponse<ImAgentCreateResult> create(@Valid @RequestBody ImAgentCreateRequest request) {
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

    /** 删除同步：停心跳、停用数字员工、在途任务按失败交回、解除它的全部关联。幂等，本来就没有绑定时也返回 removed=true。 */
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

    // ================= 关联（Design 3.12） =================

    /**
     * 创建之后补关联，请求体就是 link 对象（对方 Agent 的编号、名称、类型、地址、它给的凭据、背后的人）。
     * 返回 {linkId, credential}：凭据只在这时返回一次，由接入平台转交给对方 Agent。同一个对方 Agent 重复关联是幂等的，
     * 返回已有那条、credential 为 null；背后的人对不上启用的账号是 404 AGENT_OWNER_NOT_FOUND。
     */
    @PostMapping("/agents/{agentId}/links")
    public ApiResponse<ImAgentLinkResult> link(@PathVariable String agentId, @Valid @RequestBody ImLinkRequest request) {
        return ApiResponse.success(bindings.link(agentId, request));
    }

    /** 关联清单，含已解除的（带 status），新的在前；没有时是空数组。不带任何凭据。 */
    @GetMapping("/agents/{agentId}/links")
    public ApiResponse<List<ImAgentLinkView>> links(@PathVariable String agentId) {
        return ApiResponse.success(bindings.links(agentId));
    }

    /**
     * 更新对方 Agent 的地址或它给的凭据（不传的保持原值）；rotateCredential 为 true 时重发一张新的关联凭据，旧的立即作废。
     * 只改地址或对方凭据时返回的 credential 为 null。三样都不传是 400。
     */
    @PutMapping("/agents/{agentId}/links/{linkId}")
    public ApiResponse<ImAgentLinkResult> updateLink(@PathVariable String agentId, @PathVariable long linkId,
                                                      @Valid @RequestBody ImLinkUpdateRequest request) {
        return ApiResponse.success(bindings.updateLink(agentId, linkId, request));
    }

    /** 解除关联，幂等：已经解除过时 removed 为 false。 */
    @DeleteMapping("/agents/{agentId}/links/{linkId}")
    public ApiResponse<ImLinkRemovedResponse> revokeLink(@PathVariable String agentId, @PathVariable long linkId) {
        return ApiResponse.success(bindings.revokeLink(agentId, linkId));
    }
}
