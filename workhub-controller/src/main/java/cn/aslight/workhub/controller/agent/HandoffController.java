package cn.aslight.workhub.controller.agent;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.service.collaboration.PortalWindow;
import cn.aslight.workhub.model.collaboration.Collaboration.*;
import cn.aslight.workhub.service.collaboration.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@PreAuthorize("hasAuthority('agent:view')")
@RequestMapping("/api/agent-collaboration")
public class HandoffController {
    private final CollaborationInbox inbox;
    private final TeamHandoff handoff;
    private final TicketBridge bridge;

    public HandoffController(CollaborationInbox inbox,TeamHandoff handoff,TicketBridge bridge) {
        this.bridge=bridge;
        this.inbox=inbox;
        this.handoff=handoff;
    }

    @GetMapping("/inbox")
    public ApiResponse<?> inbox(Authentication auth,@RequestParam(defaultValue="false") boolean unread,@RequestParam(defaultValue="false") boolean pending,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int size) {
        return ApiResponse.success(inbox.list(Subject.human(auth.getName()),page,size,unread,pending));
    }
    @PostMapping("/inbox/{id}/read")
    public ApiResponse<?> read(Authentication auth,@PathVariable String id,@RequestBody CollaborationInbox.Read body) {
        return ApiResponse.success(inbox.read(Subject.human(auth.getName()),id,body));
    }
    @GetMapping("/assists")
    public ApiResponse<?> pending(Authentication auth,
            @RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int size) { return ApiResponse.success(PortalWindow.read(page,size,w->handoff.pending(Subject.human(auth.getName()),w))); }

    @PostMapping("/items/{id}/assists")
    public ApiResponse<?> assist(Authentication auth,@PathVariable String id,@RequestBody TeamHandoff.Request body) {
        return ApiResponse.success(handoff.request(Subject.human(auth.getName()),id,body));
    }
    @PostMapping("/assists/{id}/decisions")
    public ApiResponse<?> decide(Authentication auth,@PathVariable String id,@RequestBody Action body) {
        return ApiResponse.success(handoff.decide(Subject.human(auth.getName()),id,body));
    }

    @PostMapping("/items/{id}/ticket-evidence")
    public ApiResponse<?> link(Authentication auth,@PathVariable String id,@RequestBody TicketBridge.Link body) {
        return ApiResponse.success(bridge.link(Subject.human(auth.getName()),id,body));
    }
}
