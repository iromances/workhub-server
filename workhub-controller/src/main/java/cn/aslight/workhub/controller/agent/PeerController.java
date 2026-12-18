package cn.aslight.workhub.controller.agent;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.service.collaboration.PortalWindow;
import cn.aslight.workhub.model.collaboration.Collaboration.Subject;
import cn.aslight.workhub.service.collaboration.PeerRegistry;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@PreAuthorize("hasAuthority('agent:manage')")
@RequestMapping("/api/agent-collaboration/peers")
public class PeerController {
    private final PeerRegistry peers;
    public PeerController(PeerRegistry peers) { this.peers=peers; }

    @GetMapping public ApiResponse<?> list(Authentication auth,
            @RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int size) { return ApiResponse.success(PortalWindow.read(page,size,w->peers.list(Subject.human(auth.getName()),w))); }

    @PostMapping public ApiResponse<?> create(Authentication auth,@RequestBody PeerRegistry.Change in) {
        return ApiResponse.success(peers.save(Subject.human(auth.getName()),null,in));
    }

    @PutMapping("/{id}") public ApiResponse<?> edit(Authentication auth,@PathVariable String id,@RequestBody PeerRegistry.Change in) {
        return ApiResponse.success(peers.save(Subject.human(auth.getName()),id,in));
    }

    @PostMapping("/{id}/verify") public ApiResponse<?> verify(Authentication auth,@PathVariable String id,@RequestBody PeerRegistry.Change in) {
        return ApiResponse.success(peers.verify(Subject.human(auth.getName()),id,in));
    }
}
