package cn.aslight.workhub.controller.agent;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.agent.AgentMemoryEntryResponse;
import cn.aslight.workhub.service.agent.AgentMemoryService;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * REQ-5e0a9e11 T-06：数字员工记忆接口（Design §3 接口表）。查看需 agent:task:view 且员工可见；
 * 写需为员工归属人或 agent:manage（服务内校验）；有进行中的对话轮次时写操作返回 409。
 */
@RestController
@RequestMapping("/api/agents/{agentId}/memory")
public class AgentMemoryController {
    private final AgentMemoryService service;

    public AgentMemoryController(AgentMemoryService service) {
        this.service = service;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('agent:task:view')")
    public ApiResponse<List<AgentMemoryEntryResponse>> list(@PathVariable String agentId, Authentication auth) {
        return ApiResponse.success(service.list(agentId, auth.getName()));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('agent:task:view')")
    public ApiResponse<AgentMemoryEntryResponse> create(@PathVariable String agentId,
            @Valid @RequestBody AgentMemoryEntryResponse.CreateRequest request, Authentication auth) {
        return ApiResponse.success(service.create(agentId, request, auth.getName()));
    }

    @PutMapping("/{name}")
    @PreAuthorize("hasAuthority('agent:task:view')")
    public ApiResponse<AgentMemoryEntryResponse> update(@PathVariable String agentId, @PathVariable String name,
            @Valid @RequestBody AgentMemoryEntryResponse.UpdateRequest request, Authentication auth) {
        return ApiResponse.success(service.update(agentId, name, request, auth.getName()));
    }

    @DeleteMapping("/{name}")
    @PreAuthorize("hasAuthority('agent:task:view')")
    public ApiResponse<Void> delete(@PathVariable String agentId, @PathVariable String name, Authentication auth) {
        service.delete(agentId, name, auth.getName());
        return ApiResponse.success(null);
    }
}
