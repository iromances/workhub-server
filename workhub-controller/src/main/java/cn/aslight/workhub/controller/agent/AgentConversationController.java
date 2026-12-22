package cn.aslight.workhub.controller.agent;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.service.agent.AgentConversationService;
import cn.aslight.workhub.service.agent.AgentProcessStream;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

/** 数字员工会话与消息接口（REQ-5e0a9e11，Design §3 接口表）；停止与过程明细复用既有运行接口。 */
@RestController
@RequestMapping("/api/agents/{agentId}/conversations")
public class AgentConversationController {
    private final AgentConversationService service;
    private final AgentProcessStream process;
    private final cn.aslight.workhub.service.agent.AgentChatStreamService streams;

    public AgentConversationController(AgentConversationService service, AgentProcessStream process,
                                       cn.aslight.workhub.service.agent.AgentChatStreamService streams) {
        this.service = service;
        this.process = process;
        this.streams = streams;
    }

    @GetMapping
    @PreAuthorize("hasAuthority('agent:task:view')")
    public ApiResponse<AgentPage<AgentConversationSummaryResponse>> list(@PathVariable String agentId, Authentication auth,
            @RequestParam(required = false) String keyword,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int pageSize) {
        return ApiResponse.success(service.list(agentId, keyword, page, pageSize, auth.getName()));
    }

    @PostMapping
    @PreAuthorize("hasAuthority('agent:task:operate')")
    public ApiResponse<AgentConversationDetailResponse> create(@PathVariable String agentId,
            @Valid @RequestBody(required = false) AgentConversationCreateRequest request, Authentication auth) {
        return ApiResponse.success(service.create(agentId, request, auth.getName()));
    }

    @GetMapping("/{id}")
    @PreAuthorize("hasAuthority('agent:task:view')")
    public ApiResponse<AgentConversationDetailResponse> detail(@PathVariable String agentId, @PathVariable String id,
            Authentication auth, @RequestParam(required = false) Integer beforeOrdinal,
            @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.success(service.detail(agentId, id, beforeOrdinal, size, auth.getName()));
    }

    @DeleteMapping("/{id}")
    @PreAuthorize("hasAuthority('agent:task:operate')")
    public ApiResponse<Void> delete(@PathVariable String agentId, @PathVariable String id,
            @RequestParam long expectedVersion, Authentication auth) {
        service.delete(agentId, id, expectedVersion, auth.getName());
        return ApiResponse.success(null);
    }

    /** 设置当前会话的模型与推理档位覆盖（REQ-a94537c5，仅 CLI 接入有效）。 */
    @PutMapping("/{id}/model")
    @PreAuthorize("hasAuthority('agent:task:operate')")
    public ApiResponse<AgentConversationModelResponse> updateModel(@PathVariable String agentId, @PathVariable String id,
            @Valid @RequestBody(required = false) AgentConversationModelRequest request, Authentication auth) {
        return ApiResponse.success(service.updateModel(agentId, id, request, auth.getName()));
    }

    @PostMapping("/{id}/messages")
    @PreAuthorize("hasAuthority('agent:task:operate')")
    public ApiResponse<AgentConversationTurnResponse> send(@PathVariable String agentId, @PathVariable String id,
            @Valid @RequestBody AgentMessageSendRequest request, Authentication auth) {
        return ApiResponse.success(service.send(agentId, id, request, auth.getName()));
    }

    @PostMapping("/{id}/messages/{messageId}/retry")
    @PreAuthorize("hasAuthority('agent:task:operate')")
    public ApiResponse<AgentConversationTurnResponse> retry(@PathVariable String agentId, @PathVariable String id,
            @PathVariable String messageId, @Valid @RequestBody AgentMessageRetryRequest request, Authentication auth) {
        return ApiResponse.success(service.retry(agentId, id, messageId, request, auth.getName()));
    }

    /** REQ-5e0a9e11 T-05：对话轮次事件流（SseEmitter，前端用 fetch 读取流）；runId 缺省跟随该会话进行中的轮次。 */
    @GetMapping("/{id}/stream")
    @PreAuthorize("hasAuthority('agent:task:view')")
    public org.springframework.web.servlet.mvc.method.annotation.SseEmitter stream(@PathVariable String agentId,
            @PathVariable String id, Authentication auth, @RequestParam(required = false) String runId,
            @RequestParam(defaultValue = "1") int processVersion, @RequestParam(defaultValue = "0") long after) {
        if (processVersion == 2) return process.stream(agentId, id, runId, auth.getName(), after);
        return streams.stream(agentId, id, runId, auth.getName());
    }

    @GetMapping("/{id}/process")
    @PreAuthorize("hasAuthority('agent:task:view')")
    public ApiResponse<AgentChatProcess.Page> process(@PathVariable String agentId, @PathVariable String id,
            Authentication auth, @RequestParam String runId, @RequestParam(defaultValue = "0") long after,
            @RequestParam(defaultValue = "50") int limit, @RequestParam(required = false) Long through) {
        return ApiResponse.success(process.page(agentId, id, runId, auth.getName(), after, limit, through));
    }
}
