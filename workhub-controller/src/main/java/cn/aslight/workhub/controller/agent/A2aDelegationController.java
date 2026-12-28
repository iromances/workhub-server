package cn.aslight.workhub.controller.agent;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.model.collaboration.A2a;
import cn.aslight.workhub.model.collaboration.Collaboration.Page;
import cn.aslight.workhub.model.collaboration.Collaboration.Subject;
import cn.aslight.workhub.service.collaboration.A2aDelegationGrants;
import cn.aslight.workhub.service.collaboration.A2aDelegations;
import jakarta.validation.Valid;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * REQ-79894896（契约 §7）：委派授权与委派记录的管理接口，均使用登录态，响应套 ApiResponse。
 * 类级只要求 agent:view，持该权限的人可以查看；建立、修改、删除、确认与找回由服务层要求协作管理员
 * （agent:view、agent:task:operate、agent:manage），受托的数字员工身份一律拒绝。
 * 对端的“允许数字员工委派”随 PUT /api/agent-collaboration/peers/{peerId} 保存（见 {@link PeerController}）。
 */
@RestController
@RequestMapping("/api/agent-collaboration")
@PreAuthorize("hasAuthority('agent:view')")
public class A2aDelegationController {
    private final A2aDelegationGrants grants;
    private final A2aDelegations delegations;

    public A2aDelegationController(A2aDelegationGrants grants, A2aDelegations delegations) {
        this.grants = grants;
        this.delegations = delegations;
    }

    private static Subject actor(Authentication auth) { return Subject.human(auth.getName()); }

    @GetMapping("/peers/{peerId}/delegation-grants")
    public ApiResponse<List<A2a.GrantView>> grants(Authentication auth, @PathVariable String peerId) {
        return ApiResponse.success(grants.list(actor(auth), peerId));
    }

    @PostMapping("/peers/{peerId}/delegation-grants")
    public ApiResponse<List<A2a.GrantView>> create(Authentication auth, @PathVariable String peerId,
                                                   @Valid @RequestBody A2a.GrantInput in) {
        return ApiResponse.success(grants.save(actor(auth), peerId, null, in));
    }

    @PutMapping("/peers/{peerId}/delegation-grants/{gid}")
    public ApiResponse<List<A2a.GrantView>> update(Authentication auth, @PathVariable String peerId, @PathVariable String gid,
                                                   @Valid @RequestBody A2a.GrantInput in) {
        return ApiResponse.success(grants.save(actor(auth), peerId, gid, in));
    }

    @DeleteMapping("/peers/{peerId}/delegation-grants/{gid}")
    public ApiResponse<List<A2a.GrantView>> delete(Authentication auth, @PathVariable String peerId, @PathVariable String gid,
                                                   @Valid @RequestBody A2a.VersionInput in) {
        return ApiResponse.success(grants.delete(actor(auth), peerId, gid, in));
    }

    @PostMapping("/peers/{peerId}/delegation-grants/{gid}/confirm")
    public ApiResponse<List<A2a.GrantView>> confirm(Authentication auth, @PathVariable String peerId, @PathVariable String gid,
                                                    @Valid @RequestBody A2a.VersionInput in) {
        return ApiResponse.success(grants.confirm(actor(auth), peerId, gid, in));
    }

    @GetMapping("/a2a/delegations")
    public ApiResponse<Page<A2a.DelegationView>> delegations(Authentication auth, @RequestParam(defaultValue = "1") int page,
                                                             @RequestParam(defaultValue = "20") int size,
                                                             @RequestParam(required = false) String status) {
        return ApiResponse.success(delegations.page(actor(auth), page, size, status));
    }

    @PostMapping("/a2a/delegations/{id}/recover")
    public ApiResponse<A2a.DelegationView> recover(Authentication auth, @PathVariable String id,
                                                   @Valid @RequestBody A2a.RecoverInput in) {
        return ApiResponse.success(delegations.recover(actor(auth), id, in));
    }
}
