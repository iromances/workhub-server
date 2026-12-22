package cn.aslight.workhub.controller.agent;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.agent.AgentPage;
import cn.aslight.workhub.model.agent.AgentMemoryRequests.*;
import cn.aslight.workhub.service.agent.AgentMemoryGrants;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/agents/{agentId}/memory-grants")
@PreAuthorize("hasAuthority('agent:task:view')")
public class AgentMemoryGrantController {
    private final AgentMemoryGrants grants;

    public AgentMemoryGrantController(AgentMemoryGrants grants) { this.grants = grants; }

    @PostMapping
    public ApiResponse<GrantReceipt> share(@PathVariable String agentId, @Valid @RequestBody Share request, Authentication auth) {
        return ApiResponse.success(grants.create(agentId, request, auth.getName()));
    }

    @GetMapping
    public ApiResponse<AgentPage<AgentMemoryGrants.View>> list(@PathVariable String agentId,
            @RequestParam(required = false) String status, @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize, Authentication auth) {
        return ApiResponse.success(grants.list(agentId, status, page, pageSize, auth.getName()));
    }

    @GetMapping("/{grantId}")
    public ApiResponse<AgentMemoryGrants.View> detail(@PathVariable String agentId,
            @PathVariable String grantId, Authentication auth) {
        return ApiResponse.success(grants.detail(agentId, grantId, auth.getName()));
    }

    @PostMapping("/{grantId}/review")
    public ApiResponse<GrantReceipt> review(@PathVariable String agentId, @PathVariable String grantId,
            @Valid @RequestBody Decision request, Authentication auth) {
        return ApiResponse.success(grants.decide(agentId, grantId, request, false, auth.getName()));
    }

    @PostMapping("/{grantId}/revoke")
    public ApiResponse<GrantReceipt> revoke(@PathVariable String agentId, @PathVariable String grantId,
            @Valid @RequestBody Decision request, Authentication auth) {
        if (request.decision() != null) throw new IllegalArgumentException();
        return ApiResponse.success(grants.decide(agentId, grantId, request, true, auth.getName()));
    }
}
