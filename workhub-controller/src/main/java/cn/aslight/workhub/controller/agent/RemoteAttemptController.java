package cn.aslight.workhub.controller.agent;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.collaboration.Collaboration.Subject;
import cn.aslight.workhub.service.collaboration.PeerRegistry;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@PreAuthorize("hasAuthority('agent:view')")
@RequestMapping("/api/agent-collaboration")
public class RemoteAttemptController {
    private final PeerRegistry peers;
    public RemoteAttemptController(PeerRegistry peers) { this.peers=peers; }

    @PostMapping("/items/{id}/remote-attempts")
    public ApiResponse<?> start(Authentication auth,@PathVariable String id,@RequestBody PeerRegistry.Remote body) {
        return ApiResponse.success(peers.remote(Subject.human(auth.getName()),id,"remote-attempts",body));
    }

    @PostMapping("/attempts/{id}/{op:input|recover|reconcile|cancel}")
    public ApiResponse<?> act(Authentication auth,@PathVariable String id,@PathVariable String op,@RequestBody PeerRegistry.Remote body) {
        return ApiResponse.success(peers.remote(Subject.human(auth.getName()),id,op,body));
    }
}
