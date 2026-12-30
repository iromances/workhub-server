package cn.aslight.workhub.controller.im;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.common.api.PageResponse;
import cn.aslight.workhub.model.im.ImAgentImView;
import cn.aslight.workhub.model.im.ImAgentLinkView;
import cn.aslight.workhub.model.im.ImLinkRemovedResponse;
import cn.aslight.workhub.model.im.ImManualBindRequest;
import cn.aslight.workhub.model.im.ImSharedRequest;
import cn.aslight.workhub.model.im.ImTaskView;
import cn.aslight.workhub.service.im.ImBindingService;
import cn.aslight.workhub.service.im.ImTaskService;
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
 * 数字员工的 Agent 接入相关的登录态接口（REQ-f28567e3，Design 3.4、3.12）。按员工访问的六个在这里：
 * 绑定状态、「开放给接入平台」、试点期手工绑定、平台任务列表、关联清单、解除关联；按 Agent 接入管理访问的四个在 {@link ImAdminController}。
 * 权限注解写在每个方法上；「是不是这个员工的归属人」在服务里按数字员工的口径判断（归属人或 agent:manage）。
 * 放在本包（controller.im）里，失败时由 {@link ImExceptionHandler} 带上 errorCode。
 */
@RestController
@RequestMapping("/api/agents")
public class AgentImController {

    private final ImBindingService bindings;
    private final ImTaskService tasks;

    public AgentImController(ImBindingService bindings, ImTaskService tasks) {
        this.bindings = bindings;
        this.tasks = tasks;
    }

    /** 绑定状态。没有绑定时照常返回 bound=false、binding=null，不返回 404（前端用 404 判断「后端还没升级」）。 */
    @GetMapping("/{agentId}/integration")
    @PreAuthorize("hasAuthority('agent:view')")
    public ApiResponse<ImAgentImView> im(@PathVariable String agentId, Authentication auth) {
        return ApiResponse.success(bindings.agentIm(agentId, auth.getName()));
    }

    /** 开放或关闭给接入平台。归属人或持 agent:integration:manage 的人可改。 */
    @PutMapping("/{agentId}/integration/shared")
    @PreAuthorize("hasAuthority('agent:view')")
    public ApiResponse<ImAgentImView> shared(@PathVariable String agentId,
                                            @Valid @RequestBody ImSharedRequest request,
                                            Authentication auth) {
        return ApiResponse.success(bindings.setShared(agentId, Boolean.TRUE.equals(request.shared()), auth.getName()));
    }

    /** 试点期手工绑定，请求 {gateway, token}。EXT-01 上线后停用。 */
    @PostMapping("/{agentId}/integration/bind-manual")
    @PreAuthorize("hasAuthority('agent:integration:manage')")
    public ApiResponse<ImAgentImView> bindManual(@PathVariable String agentId,
                                                 @Valid @RequestBody ImManualBindRequest request,
                                                 Authentication auth) {
        return ApiResponse.success(bindings.bindManual(agentId, request.gateway(), request.token(), auth.getName()));
    }

    /** 该员工的平台任务，新的在前；page 从 1 起，返回工程现有的分页结构。 */
    @GetMapping("/{agentId}/integration/tasks")
    @PreAuthorize("hasAuthority('agent:task:view')")
    public ApiResponse<PageResponse<ImTaskView>> tasks(@PathVariable String agentId,
                                                       @RequestParam(defaultValue = "1") int page,
                                                       @RequestParam(defaultValue = "20") int size,
                                                       Authentication auth) {
        var result = tasks.listTasks(agentId, auth.getName(), page, size);
        return ApiResponse.success(new PageResponse<>(result.total(), result.items()));
    }

    // ================= 关联（Design 3.12） =================

    /**
     * 这个数字员工的关联（含已解除的，带 status），新的在前，给设置页接入区显示「已关联的对方 Agent」用。
     * 只要求 agent:view：「是不是归属人」在服务里按数字员工的口径判断（归属人或持 agent:manage），不是的照数字员工接口的规矩 403。
     */
    @GetMapping("/{agentId}/integration/links")
    @PreAuthorize("hasAuthority('agent:view')")
    public ApiResponse<List<ImAgentLinkView>> links(@PathVariable String agentId, Authentication auth) {
        return ApiResponse.success(bindings.agentLinks(agentId, auth.getName()));
    }

    /**
     * 解除关联，幂等（已经解除过时 removed 为 false）。路径里的 agentId 是 WorkHub 数字员工编号，本类的路径都按数字员工走。
     * 权限是 agent:integration:manage 而不是归属人：关联决定另一个 Agent 以谁的身份行事，和手工绑定一样由接入管理员操作。
     */
    @DeleteMapping("/{agentId}/integration/links/{linkId}")
    @PreAuthorize("hasAuthority('agent:integration:manage')")
    public ApiResponse<ImLinkRemovedResponse> revokeLink(@PathVariable String agentId, @PathVariable long linkId,
                                                          Authentication auth) {
        return ApiResponse.success(bindings.revokeLinkByAdmin(agentId, linkId, auth.getName()));
    }
}
