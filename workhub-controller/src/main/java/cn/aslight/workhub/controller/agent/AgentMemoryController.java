package cn.aslight.workhub.controller.agent;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.model.agent.AgentMemoryRequests.*;
import cn.aslight.workhub.service.agent.*;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import org.springframework.util.MultiValueMap;

/** 兼容旧页面的私有条目。范围、写入预期版本和幂等键独立于正文。 */
@RestController
@RequestMapping("/api/agents/{agentId}")
@PreAuthorize("hasAuthority('agent:task:view')")
public class AgentMemoryController {
    private final AgentMemoryService service;

    public AgentMemoryController(AgentMemoryService service) { this.service = service; }

    private static AgentScope scope(MultiValueMap<String, String> query) {
        if (query.size() > 2 || query.values().stream().anyMatch(values -> values.size() != 1)
                || !List.of("businessLineCode", "environmentCode").containsAll(query.keySet())) {
            throw AgentMemoryException.invalidScope();
        }
        String businessLineCode = query.getFirst("businessLineCode");
        String environmentCode = query.getFirst("environmentCode");
        if (businessLineCode == null && environmentCode == null) return null;
        if (businessLineCode == null || environmentCode == null
                || businessLineCode.isBlank() || environmentCode.isBlank()
                || businessLineCode.length() > 32 || environmentCode.length() > 64
                || businessLineCode.contains("*") || environmentCode.contains("*")) {
            throw AgentMemoryException.invalidScope();
        }
        return new AgentScope(businessLineCode, environmentCode);
    }

    private static Long generation(String value) {
        if (value == null) return null;
        if (value.matches("\"[0-9]+\"")) value = value.substring(1, value.length() - 1);
        if (!value.matches("[0-9]+")) throw new IllegalArgumentException();
        return Long.parseLong(value);
    }

    @GetMapping("/memory")
    public ApiResponse<List<AgentMemoryEntryResponse>> list(@PathVariable String agentId,
            @RequestParam MultiValueMap<String, String> query, Authentication auth) {
        return ApiResponse.success(service.list(agentId, auth.getName(), scope(query)));
    }

    @GetMapping("/memory-state")
    public ApiResponse<AgentMemoryService.State> state(@PathVariable String agentId, @RequestParam MultiValueMap<String, String> query,
            Authentication auth) {
        return ApiResponse.success(service.state(agentId, auth.getName(), scope(query)));
    }

    @PostMapping("/memory")
    public ApiResponse<AgentMemoryEntryResponse> create(@PathVariable String agentId,
            @Valid @RequestBody AgentMemoryEntryResponse.CreateRequest request, @RequestParam MultiValueMap<String, String> query,
            @RequestHeader(name = "If-Match", required = false) String expected,
            @RequestHeader(name = "Idempotency-Key", required = false) String key, Authentication auth) {
        return ApiResponse.success(service.create(agentId, request, auth.getName(), scope(query), generation(expected), key));
    }

    @PutMapping("/memory/{name}")
    public ApiResponse<AgentMemoryEntryResponse> update(@PathVariable String agentId, @PathVariable String name,
            @Valid @RequestBody AgentMemoryEntryResponse.UpdateRequest request, @RequestParam MultiValueMap<String, String> query,
            @RequestHeader(name = "If-Match", required = false) String expected,
            @RequestHeader(name = "Idempotency-Key", required = false) String key, Authentication auth) {
        return ApiResponse.success(service.update(agentId, name, request, auth.getName(), scope(query), generation(expected), key));
    }

    @DeleteMapping("/memory/{name}")
    public ApiResponse<Void> delete(@PathVariable String agentId, @PathVariable String name, @RequestParam MultiValueMap<String, String> query,
            @RequestHeader(name = "If-Match", required = false) String expected,
            @RequestHeader(name = "Idempotency-Key", required = false) String key, Authentication auth) {
        service.delete(agentId, name, auth.getName(), scope(query), generation(expected), key);
        return ApiResponse.success();
    }

    @PostMapping("/conversations/{conversationId}/memory-saves")
    public ApiResponse<Receipt> save(@PathVariable String agentId, @PathVariable String conversationId,
            @Valid @RequestBody Save request, Authentication auth) {
        return ApiResponse.success(service.saveMessage(agentId, conversationId, request, auth.getName()));
    }

    @GetMapping("/memory-entries/{entryId}/versions")
    public ApiResponse<AgentPage<AgentMemoryService.Revision>> history(@PathVariable String agentId,
            @PathVariable String entryId, @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int pageSize, Authentication auth) {
        return ApiResponse.success(service.history(agentId, entryId, page, pageSize, auth.getName()));
    }

    @PostMapping("/memory-entries/{entryId}/restore")
    public ApiResponse<Receipt> restore(@PathVariable String agentId, @PathVariable String entryId,
            @Valid @RequestBody Restore request, Authentication auth) {
        return ApiResponse.success(service.restore(agentId, entryId, request, auth.getName()));
    }
}
