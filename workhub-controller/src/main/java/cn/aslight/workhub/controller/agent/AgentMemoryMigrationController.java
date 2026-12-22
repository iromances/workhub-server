package cn.aslight.workhub.controller.agent;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.agent.AgentMemoryRequests.*;
import cn.aslight.workhub.service.agent.AgentMemoryMigrations;
import cn.aslight.workhub.service.agent.AgentMemoryMigrations.*;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/agents/{agentId}/memory-migrations")
@PreAuthorize("hasAuthority('agent:manage') and hasAuthority('agent:task:view')")
public class AgentMemoryMigrationController {
    private final AgentMemoryMigrations migrations;

    public AgentMemoryMigrationController(AgentMemoryMigrations migrations) { this.migrations = migrations; }

    @PostMapping("/preview")
    public ApiResponse<View> preview(@PathVariable String agentId, @Valid @RequestBody Preview request, Authentication auth) {
        return ApiResponse.success(migrations.preview(agentId, request, auth.getName()));
    }

    @GetMapping("/{planId}")
    public ApiResponse<View> detail(@PathVariable String agentId, @PathVariable String planId, Authentication auth) {
        return ApiResponse.success(migrations.detail(agentId, planId, auth.getName()));
    }

    @GetMapping("/{planId}/pending")
    @PreAuthorize("hasAuthority('agent:task:operate') and hasAuthority('agent:task:view')")
    public ApiResponse<Pending> pending(@PathVariable String agentId, @PathVariable String planId, Authentication auth) {
        return ApiResponse.success(migrations.pending(agentId, planId, auth.getName()));
    }

    @PostMapping("/{planId}/classify")
    @PreAuthorize("hasAuthority('agent:task:operate') and hasAuthority('agent:task:view')")
    public ApiResponse<View> classify(@PathVariable String agentId, @PathVariable String planId,
            @Valid @RequestBody Classify request, Authentication auth) {
        return ApiResponse.success(migrations.classify(agentId, planId, request, auth.getName()));
    }

    @PostMapping("/{planId}/apply")
    public ApiResponse<Result> apply(@PathVariable String agentId, @PathVariable String planId,
            @Valid @RequestBody Apply request, Authentication auth) {
        return ApiResponse.success(migrations.apply(agentId, planId, request, auth.getName()));
    }

    @PostMapping("/{planId}/rollback")
    public ApiResponse<Result> rollback(@PathVariable String agentId, @PathVariable String planId,
            @Valid @RequestBody Rollback request, Authentication auth) {
        return ApiResponse.success(migrations.rollback(agentId, planId, request, auth.getName()));
    }
}
