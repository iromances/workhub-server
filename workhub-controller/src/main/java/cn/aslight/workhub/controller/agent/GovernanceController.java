package cn.aslight.workhub.controller.agent;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.service.collaboration.PortalWindow;
import cn.aslight.workhub.model.collaboration.Collaboration.Subject;
import cn.aslight.workhub.service.collaboration.*;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/agent-collaboration")
@PreAuthorize("hasAuthority('agent:view')")
public class GovernanceController {
    private final Governance governance;
    private final QualitySamples samples;
    private final CollaborationAudit audit;

    public GovernanceController(Governance governance,CollaborationAudit audit,QualitySamples samples) {
        this.samples=samples;
        this.governance=governance;
        this.audit=audit;
    }

    @GetMapping("/approvals/{id}")
    public ApiResponse<?> approval(Authentication auth,@PathVariable String id) {
        return ApiResponse.success(governance.approval(Subject.human(auth.getName()),id));
    }

    @PutMapping("/policies/{id}")
    public ApiResponse<?> update(Authentication auth,@PathVariable String id,@RequestBody Governance.Rule rule) {
        if(!id.equals(rule.teamId()) || rule.expectedVersion()==null || rule.expectedVersion()<1) throw CollaborationRules.invalid("策略版本无效");
        return policy(auth,rule);
    }

    @GetMapping("/changes")
    public ApiResponse<?> changes(Authentication auth,@RequestParam String teamId,
            @RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int size) {
        return ApiResponse.success(PortalWindow.read(page,size,w->governance.changes().list(Subject.human(auth.getName()),teamId,w)));
    }

    @PostMapping("/changes")
    public ApiResponse<?> request(Authentication auth,@RequestBody OrganizationChanges.Request body) {
        return ApiResponse.success(governance.changes().request(Subject.human(auth.getName()),body));
    }

    @PostMapping("/changes/{id}/decisions")
    public ApiResponse<?> vote(Authentication auth,@PathVariable String id,@RequestBody OrganizationChanges.Vote body) {
        return ApiResponse.success(governance.changes().vote(Subject.human(auth.getName()),id,body));
    }

    @GetMapping("/policies")
    public ApiResponse<?> policies(Authentication auth,
            @RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int size) {
        return ApiResponse.success(PortalWindow.read(page,size,w->governance.policies(Subject.human(auth.getName()),w)));
    }

    @PostMapping("/policies")
    public ApiResponse<?> policy(Authentication auth,@RequestBody Governance.Rule rule) {
        return ApiResponse.success(governance.publish(Subject.human(auth.getName()),rule));
    }

    @GetMapping("/approvals")
    public ApiResponse<?> approvals(Authentication auth,
            @RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int size) {return ApiResponse.success(PortalWindow.read(page,size,w->governance.approvals(Subject.human(auth.getName()),w)));}

    @PostMapping("/approvals/{id}/decisions")
    public ApiResponse<?> decide(Authentication auth,@PathVariable String id,@RequestBody Governance.Decision in) {
        return ApiResponse.success(governance.decide(Subject.human(auth.getName()),id,in));
    }

    @GetMapping("/quality")
    public ApiResponse<?> quality(Authentication auth,@RequestParam String teamId) {
        return ApiResponse.success(audit.quality(Subject.human(auth.getName()),teamId));
    }

    @GetMapping("/audit")
    public ResponseEntity<?> report(Authentication auth,@RequestParam(defaultValue="json") String format,
            @RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int size) {
        var who=Subject.human(auth.getName());
        if (format.equals("csv")) return ResponseEntity.ok().header("Content-Type","text/csv; charset=utf-8")
                .header("Content-Disposition","attachment; filename=audit.csv").body(audit.csv(who));
        if (!format.equals("json")) throw CollaborationRules.invalid("格式无效");
        return ResponseEntity.ok(ApiResponse.success(audit.report(who,false,page,size)));
    }

    @PostMapping("/samples/batches")
    public ApiResponse<?> batch(Authentication auth,@RequestBody QualitySamples.Batch body) {
        return ApiResponse.success(samples.batch(Subject.human(auth.getName()),body));
    }

    @GetMapping("/samples/impact")
    public ApiResponse<?> impact(Authentication auth,
            @RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int size) {
        return ApiResponse.success(PortalWindow.read(page,size,w->samples.impact(Subject.human(auth.getName()),w)));
    }

    @GetMapping("/samples")
    public ApiResponse<?> samples(Authentication auth,
            @RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int size) {
        return ApiResponse.success(PortalWindow.read(page,size,w->samples.list(Subject.human(auth.getName()),w)));
    }

    @PostMapping("/samples/{id}/decisions")
    public ApiResponse<?> sample(Authentication auth,@PathVariable String id,@RequestBody QualitySamples.Decision body) {
        return ApiResponse.success(samples.decide(Subject.human(auth.getName()),id,body));
    }
}
