package cn.aslight.workhub.controller.agent;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.collaboration.A2a.*;
import cn.aslight.workhub.model.collaboration.Collaboration.Page;
import cn.aslight.workhub.service.agent.A2aTasks;
import cn.aslight.workhub.service.collaboration.A2aServices;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

/**
 * REQ-79894896：员工 A2A 服务的管理接口。写操作限员工的归属人或持 agent:manage，由服务层逐个核对；
 * 这里只要求能查看员工。失败原因由 {@link A2aErrors} 按服务端给出的原因回给页面。
 */
@RestController
@PreAuthorize("hasAuthority('agent:view')")
@RequestMapping("/api/agents/{id}/a2a")
public class A2aServiceController {
    private final A2aServices services;
    private final A2aTasks tasks;

    public A2aServiceController(A2aServices services, A2aTasks tasks) {
        this.services = services;
        this.tasks = tasks;
    }

    @GetMapping
    public ApiResponse<ServiceView> view(@PathVariable String id, Authentication auth, HttpServletRequest request) {
        return ApiResponse.success(services.view(id, auth.getName(), request));
    }

    @PutMapping
    public ApiResponse<ServiceView> save(@PathVariable String id, Authentication auth, @Valid @RequestBody ServiceInput body,
                                         HttpServletRequest request) {
        return ApiResponse.success(services.save(id, body, auth.getName(), request, request.getRemoteAddr()));
    }

    @PostMapping("/enable")
    public ApiResponse<ServiceView> enable(@PathVariable String id, Authentication auth, @Valid @RequestBody VersionInput body,
                                           HttpServletRequest request) {
        return ApiResponse.success(services.setEnabled(id, body, true, auth.getName(), request, request.getRemoteAddr()));
    }

    @PostMapping("/disable")
    public ApiResponse<ServiceView> disable(@PathVariable String id, Authentication auth, @Valid @RequestBody VersionInput body,
                                            HttpServletRequest request) {
        return ApiResponse.success(services.setEnabled(id, body, false, auth.getName(), request, request.getRemoteAddr()));
    }

    @GetMapping("/skills")
    public ApiResponse<?> skills(@PathVariable String id, Authentication auth) {
        return ApiResponse.success(services.skills(id, auth.getName()));
    }

    @PostMapping("/skills")
    public ApiResponse<?> createSkill(@PathVariable String id, Authentication auth, @Valid @RequestBody SkillInput body,
                                      HttpServletRequest request) {
        return ApiResponse.success(services.createSkill(id, body, auth.getName(), request.getRemoteAddr()));
    }

    @PutMapping("/skills/{skillId}")
    public ApiResponse<?> updateSkill(@PathVariable String id, @PathVariable String skillId, Authentication auth,
                                      @Valid @RequestBody SkillInput body, HttpServletRequest request) {
        return ApiResponse.success(services.updateSkill(id, skillId, body, auth.getName(), request.getRemoteAddr()));
    }

    @DeleteMapping("/skills/{skillId}")
    public ApiResponse<?> deleteSkill(@PathVariable String id, @PathVariable String skillId, Authentication auth,
                                      @Valid @RequestBody VersionInput body, HttpServletRequest request) {
        return ApiResponse.success(services.deleteSkill(id, skillId, body, auth.getName(), request.getRemoteAddr()));
    }

    @GetMapping("/credentials")
    public ApiResponse<?> credentials(@PathVariable String id, Authentication auth) {
        return ApiResponse.success(services.credentials(id, auth.getName()));
    }

    @PostMapping("/credentials")
    public ApiResponse<?> createCredential(@PathVariable String id, Authentication auth, @Valid @RequestBody CredentialInput body,
                                           HttpServletRequest request) {
        return ApiResponse.success(services.createCredential(id, body, auth.getName(), request.getRemoteAddr()));
    }

    @PostMapping("/credentials/{credentialId}/revoke")
    public ApiResponse<?> revokeCredential(@PathVariable String id, @PathVariable String credentialId, Authentication auth,
                                           @Valid @RequestBody KeyInput body, HttpServletRequest request) {
        return ApiResponse.success(services.revokeCredential(id, credentialId, body, auth.getName(), request.getRemoteAddr()));
    }

    @GetMapping("/tasks")
    public ApiResponse<?> tasks(@PathVariable String id, Authentication auth,
                                @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "10") int size) {
        Page<TaskView> tasks = this.tasks.page(services.service(id, auth.getName()).id(), page, size);
        return ApiResponse.success(tasks);
    }

    @GetMapping("/tasks/{taskId}")
    public ApiResponse<?> task(@PathVariable String id, @PathVariable String taskId, Authentication auth) {
        return ApiResponse.success(tasks.detail(services.service(id, auth.getName()).id(), taskId));
    }
}
