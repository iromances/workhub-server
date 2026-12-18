package cn.aslight.workhub.controller.agent;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.service.collaboration.PortalWindow;
import cn.aslight.workhub.model.collaboration.Collaboration.*;
import cn.aslight.workhub.service.collaboration.*;
import jakarta.validation.Valid;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import java.util.*;

@RestController
@RequestMapping("/api/agent-collaboration")
@PreAuthorize("hasAuthority('agent:view')")
public class CollaborationController {
    private final CollaborationTeams teams;
    private final PatrolPlans plans;
    private final PatrolItems items;
    private final PatrolQueries queries;

    public CollaborationController(CollaborationTeams teams, PatrolPlans plans, PatrolItems items, PatrolQueries queries) {
        this.teams=teams;
        this.plans=plans;
        this.items=items;
        this.queries=queries;
    }

    private Subject actor(Authentication auth) { return Subject.human(auth.getName()); }

    @GetMapping("/capabilities")
    public ApiResponse<?> capabilities(Authentication auth) { return ApiResponse.success(teams.capabilities(actor(auth))); }

    @GetMapping("/teams")
    public ApiResponse<?> teams(Authentication auth,@RequestParam(defaultValue="false") boolean mine,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int size) {
        return ApiResponse.success(teams.list(actor(auth),page,size,mine));
    }

    @PostMapping("/teams")
    public ApiResponse<?> createTeam(Authentication auth,@RequestBody @Valid TeamInput body) {
        return ApiResponse.success(teams.save(actor(auth),null,body));
    }

    @GetMapping("/teams/{id}/impact")
    public ApiResponse<?> previewTeam(Authentication auth,@PathVariable String id) {
        return ApiResponse.success(teams.preview(actor(auth),id));
    }

    @PutMapping("/teams/{id}")
    public ApiResponse<?> editTeam(Authentication auth,@PathVariable String id,@RequestHeader(value="X-Impact-Key",required=false) String impact,@RequestBody @Valid TeamInput body) {
        return ApiResponse.success(teams.save(actor(auth),id,body,impact==null?"":impact));
    }

    @GetMapping("/plans")
    public ApiResponse<?> plans(Authentication auth,
            @RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int size) { return ApiResponse.success(PortalWindow.read(page,size,w->plans.list(actor(auth),w))); }

    @PostMapping("/plans")
    public ApiResponse<?> createPlan(Authentication auth,@RequestBody @Valid PlanInput body) {
        return ApiResponse.success(plans.save(actor(auth),null,body));
    }

    @GetMapping("/plans/{id}/impact")
    public ApiResponse<?> previewPlan(Authentication auth,@PathVariable String id) {
        return ApiResponse.success(plans.preview(actor(auth),id));
    }

    @PutMapping("/plans/{id}")
    public ApiResponse<?> editPlan(Authentication auth,@PathVariable String id,@RequestHeader(value="X-Impact-Key",required=false) String impact,@RequestBody @Valid PlanInput body) {
        return ApiResponse.success(plans.save(actor(auth),id,body,impact==null?"":impact));
    }

    @GetMapping("/overview")
    public ApiResponse<?> overview(Authentication auth,@RequestParam(required=false) String teamId,
            @RequestParam(required=false) java.time.Instant from,@RequestParam(required=false) java.time.Instant to) {
        return ApiResponse.success(queries.overview(actor(auth),teamId,from,to));
    }

    @GetMapping("/items")
    public ApiResponse<?> items(Authentication auth,@RequestParam(required=false) String teamId,
            @RequestParam(required=false) String status,@RequestParam Map<String,String> filters,@RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int size) {
        return ApiResponse.success(queries.list(actor(auth),teamId,status,page,size,filters));
    }

    @GetMapping("/tickets/{id}/items")
    public ApiResponse<?> ticketItems(Authentication auth,@PathVariable long id,
            @RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int size) {
        return ApiResponse.success(PortalWindow.read(page,size,w->queries.ticketLinks(actor(auth),id,w)));
    }

    @GetMapping("/items/{id}")
    public ApiResponse<?> detail(Authentication auth,@PathVariable String id) {
        return ApiResponse.success(queries.detail(actor(auth),id));
    }

    @PostMapping("/items")
    public ResponseEntity<ApiResponse<Result>> create(Authentication auth,@RequestBody @Valid NewItem body) {
        return ResponseEntity.accepted().body(ApiResponse.success(items.create(actor(auth),body)));
    }

    @PostMapping("/items/{id}/{operation:reviews|cancel|escalations|takeover|resolutions|assignments}")
    public ApiResponse<?> act(Authentication auth,@PathVariable String id,@PathVariable String operation,@RequestBody @Valid Action body) {
        return ApiResponse.success(items.act(actor(auth),id,operation,body));
    }

    @PostMapping("/items/{id}/hold")
    public ApiResponse<?> hold(Authentication auth,@PathVariable String id,@RequestBody @Valid Action body) {
        return ApiResponse.success(items.hold(actor(auth),id,body));
    }

    @GetMapping("/items/{id}/artifacts")
    public ApiResponse<?> artifacts(Authentication auth,@PathVariable String id,
            @RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int size) {
        return ApiResponse.success(PortalWindow.read(page,size,w->queries.artifacts(actor(auth),id,w)));
    }

    @GetMapping("/artifacts/{id}")
    public ApiResponse<?> artifact(Authentication auth,@PathVariable String id) {
        return ApiResponse.success(queries.artifact(actor(auth),id));
    }

    @PostMapping("/digests")
    public ApiResponse<?> digest(Authentication auth,@RequestBody @Valid DigestInput body) {
        return ApiResponse.success(queries.digest(actor(auth),body));
    }

    @GetMapping("/digests")
    public ApiResponse<?> digests(Authentication auth,
            @RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int size) { return ApiResponse.success(queries.digestPage(actor(auth),null,page,size)); }

    @GetMapping("/digests/{id}")
    public ApiResponse<?> digest(Authentication auth,@PathVariable String id) {
        var rows = queries.digests(actor(auth),id);
        if (rows.isEmpty()) throw CollaborationRules.hidden();
        return ApiResponse.success(rows.getFirst());
    }
}
