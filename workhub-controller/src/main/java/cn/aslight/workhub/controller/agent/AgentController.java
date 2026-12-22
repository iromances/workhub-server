package cn.aslight.workhub.controller.agent;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.service.agent.AgentConfigurationModelService;
import cn.aslight.workhub.service.agent.AgentOptionsService;
import cn.aslight.workhub.service.agent.AgentOrganizationService;
import cn.aslight.workhub.service.agent.AgentWorkbenchService;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

/** 数字员工接口：员工增删改查与启停、定时（读取/暂停恢复）、轮次详情/停止/报告（REQ-c051a911），组织关系（REQ-2f35ccc2）。 */
@RestController
@RequestMapping("/api/agents")
public class AgentController {
    private final AgentWorkbenchService service;
    private final AgentOptionsService options;
    private final AgentOrganizationService organization;
    private final AgentConfigurationModelService configurationModels;

    public AgentController(AgentWorkbenchService service, AgentOptionsService options, AgentOrganizationService organization,
                           AgentConfigurationModelService configurationModels) {
        this.service = service;
        this.options = options;
        this.organization = organization;
        this.configurationModels = configurationModels;
    }

    /** 员工的上级、下属与近期组织任务；可见性为归属人或 agent:manage（服务内校验）。 */
    @GetMapping("/{id}/organization")
    @PreAuthorize("hasAuthority('agent:view')")
    public ApiResponse<AgentOrganizationResponse> organization(@PathVariable String id, Authentication auth) {
        return ApiResponse.success(organization.organization(id, auth.getName()));
    }

    /** 给员工添加下属；操作人须对两名员工都有管理权（服务内校验）。 */
    @PostMapping("/{id}/subordinates")
    @PreAuthorize("hasAuthority('agent:view')")
    public ApiResponse<AgentRelationView> addSubordinate(@PathVariable String id, @Valid @RequestBody AgentSubordinateRequest request,
                                                         Authentication auth) {
        return ApiResponse.success(organization.addSubordinate(id, request, auth.getName()));
    }

    /** 解除关系：从上级或下属任一侧都可以发起。 */
    @DeleteMapping("/{id}/organization/{relationId}")
    @PreAuthorize("hasAuthority('agent:view')")
    public ApiResponse<Void> removeRelation(@PathVariable String id, @PathVariable String relationId, Authentication auth) {
        organization.remove(id, relationId, auth.getName());
        return ApiResponse.success(null);
    }

    @GetMapping("/options")
    @PreAuthorize("hasAuthority('agent:view')")
    public ApiResponse<AgentOptionsResponse> options(Authentication auth) {
        return ApiResponse.success(options.options(auth.getName()));
    }

    @GetMapping("/configuration-models")
    @PreAuthorize("hasAuthority('agent:view')")
    public ApiResponse<AgentConfigurationModelsResponse> configurationModels(
            @RequestParam(required = false) String agentId,
            @RequestParam(defaultValue = "false") boolean forceRefresh, Authentication auth) {
        return ApiResponse.success(configurationModels.options(agentId, forceRefresh, auth.getName()));
    }

    /** 对话页可选模型与推理强度（REQ-a94537c5，仅 CLI 接入返回可选列表）。 */
    @GetMapping("/{id}/model-options")
    @PreAuthorize("hasAuthority('agent:task:view')")
    public ApiResponse<AgentModelOptionsResponse> modelOptions(@PathVariable String id,
            @RequestParam(defaultValue = "false") boolean forceRefresh, Authentication auth) {
        return ApiResponse.success(options.modelOptions(id, forceRefresh, auth.getName()));
    }

    @GetMapping
    @PreAuthorize("hasAuthority('agent:view')")
    public ApiResponse<AgentPage<AgentDefinitionResponse>> list(Authentication auth,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResponse.success(service.list(auth.getName(), page, pageSize));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('agent:view')")
    public ApiResponse<AgentDefinitionResponse> detail(@PathVariable String id, Authentication auth) {
        return ApiResponse.success(service.detail(id, auth.getName()));
    }

    @PostMapping
    // 人人可创建归属自己的数字员工，创建入口为 agent:view（归属人固定为创建者）。
    @PreAuthorize("hasAuthority('agent:view')")
    public ApiResponse<AgentDefinitionResponse> create(@Valid @RequestBody AgentSaveRequest request, Authentication auth) {
        return ApiResponse.success(service.create(request, auth.getName()));
    }

    @PutMapping("/{id}")
    // 归属人可修改自己的员工（服务内 requireAgent 限定归属人或 agent:manage）。
    @PreAuthorize("hasAuthority('agent:view')")
    public ApiResponse<AgentDefinitionResponse> update(@PathVariable String id,
            @Valid @RequestBody AgentSaveRequest request, Authentication auth) {
        return ApiResponse.success(service.update(id, request, auth.getName()));
    }

    @PostMapping("/{id}/enable")
    // 归属人可启停自己的员工（停用级联请求停止未结束轮次）。
    @PreAuthorize("hasAuthority('agent:view')")
    public ApiResponse<AgentDefinitionResponse> enable(@PathVariable String id,
            @Valid @RequestBody AgentVersionRequest request, Authentication auth) {
        return ApiResponse.success(service.setEnabled(id, request.expectedVersion(), true, auth.getName()));
    }

    @PostMapping("/{id}/disable")
    // 归属人可启停自己的员工。
    @PreAuthorize("hasAuthority('agent:view')")
    public ApiResponse<AgentDefinitionResponse> disable(@PathVariable String id,
            @Valid @RequestBody AgentVersionRequest request, Authentication auth) {
        return ApiResponse.success(service.setEnabled(id, request.expectedVersion(), false, auth.getName()));
    }

    @DeleteMapping("/{id}")
    // 归属人可删除自己的员工（“删除须先停用、无定时、无未结束轮次”等校验在服务内）。
    @PreAuthorize("hasAuthority('agent:view')")
    public ApiResponse<Void> delete(@PathVariable String id, @RequestParam long expectedVersion, Authentication auth) {
        service.deleteAgent(id, expectedVersion, auth.getName());
        return ApiResponse.success(null);
    }

    @GetMapping("/{id}/schedule")
    @PreAuthorize("hasAuthority('agent:task:view')")
    public ApiResponse<AgentScheduleResponse> schedule(@PathVariable String id, Authentication auth) {
        return ApiResponse.success(service.schedule(id, auth.getName()));
    }

    /** 页面只用于暂停与恢复定时；周期与指令的内容修改在对话里经 update_schedule 工具进行。 */
    @PutMapping("/{id}/schedule")
    @PreAuthorize("hasAuthority('agent:task:operate')")
    public ApiResponse<AgentScheduleResponse> setScheduleEnabled(@PathVariable String id,
            @Valid @RequestBody AgentScheduleUpdateRequest request, Authentication auth) {
        return ApiResponse.success(service.setScheduleEnabled(id, request, auth.getName()));
    }

    /** 轮次详情（过程明细）：运行、配置快照、范围快照、通道绑定与事件。 */
    @GetMapping("/{id}/runs/{runId}")
    @PreAuthorize("hasAuthority('agent:task:view')")
    public ApiResponse<AgentRunDetailResponse> runDetail(@PathVariable String id, @PathVariable String runId, Authentication auth) {
        return ApiResponse.success(service.runDetail(id, runId, auth.getName()));
    }

    /** 请求停止一轮对话：排队中的直接取消，执行中的在 CLI 进程树停止后收尾。 */
    @PostMapping("/{id}/runs/{runId}/cancel")
    @PreAuthorize("hasAuthority('agent:task:operate')")
    public ApiResponse<AgentRunResponse> cancel(@PathVariable String id, @PathVariable String runId,
            @Valid @RequestBody AgentVersionRequest request, Authentication auth) {
        return ApiResponse.success(service.cancel(id, runId, request.expectedVersion(), auth.getName()));
    }

    @GetMapping("/{id}/runs/{runId}/report")
    @PreAuthorize("hasAuthority('agent:task:view')")
    public ApiResponse<java.util.Map<String, Object>> report(@PathVariable String id, @PathVariable String runId, Authentication auth) {
        return ApiResponse.success(service.report(id, runId, auth.getName()));
    }

    /** 交付物内容下载（权限为员工归属人或 agent:manage，服务内校验）。 */
    @GetMapping("/{id}/runs/{runId}/deliverables/{deliverableId}/content")
    @PreAuthorize("hasAuthority('agent:task:view')")
    public ResponseEntity<byte[]> deliverableContent(@PathVariable String id, @PathVariable String runId,
            @PathVariable String deliverableId, Authentication auth) {
        var deliverable = service.deliverableContent(id, runId, deliverableId, auth.getName());
        return ResponseEntity.ok()
                .header("Content-Disposition", "attachment; filename=\"" + deliverable.filename().replace("\"", "_") + "\"")
                .header("Content-Type", deliverable.contentType() == null ? "application/octet-stream" : deliverable.contentType())
                .body(deliverable.content());
    }
}
