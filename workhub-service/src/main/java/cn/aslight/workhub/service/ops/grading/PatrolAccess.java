package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.ops.OncallRosterMapper;
import cn.aslight.workhub.dao.ops.grading.PatrolAssessmentMapper.Scope;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.ops.OncallRole;
import cn.aslight.workhub.model.ops.grading.PatrolAssessment;
import cn.aslight.workhub.service.agent.AgentAccessService;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.ops.ClosedLoopSwitches;
import cn.aslight.workhub.service.ops.PatrolScopes;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.util.*;

/** 每次调用只读一次有效身份、可用环境、成员及值班表。按角色分别走四档优先级，禁止跨环境拼接权限。 */
@Service
public class PatrolAccess {
    private final PermissionContextService permissions;
    private final AgentAccessService agents;
    private final AgentMapper runs;
    private final OncallRosterMapper roster;
    private final UserMapper users;
    private final ClosedLoopSwitches switches;

    public PatrolAccess(PermissionContextService permissions, AgentAccessService agents, AgentMapper runs,
                        OncallRosterMapper roster, UserMapper users, ClosedLoopSwitches switches) {
        this.permissions = permissions;
        this.agents = agents;
        this.runs = runs;
        this.roster = roster;
        this.users = users;
        this.switches = switches;
    }

    public record Viewer(String name, Set<String> permissions, Map<AgentScope, Set<OncallRole>> duties,
                         List<Scope> scopes, boolean restricted) {
        boolean has(String permission) { return permissions.contains(permission); }
        boolean signals() { return has("ops:system-alert:update") || has("ops:system-alert:manage"); }
        boolean operate(PatrolAssessment a) {
            return a.ticketId == null ? signals() : has("demand:ticket:operate");
        }
        boolean role(PatrolAssessment a, OncallRole role) {
            return duties.getOrDefault(new AgentScope(a.businessLineCode, a.environmentCode), Set.of()).contains(role);
        }
        boolean visible(PatrolAssessment a) {
            if (a.restricted()) return restricted;
            return scopes.stream().anyMatch(s -> s.line().equals(a.businessLineCode) && s.env().equals(a.environmentCode)
                    && (a.ticketId == null ? s.signals() : s.tickets()));
        }
        boolean allowed(String line, String env, boolean signal) {
            return scopes.stream().anyMatch(s -> s.line().equals(line) && s.env().equals(env) && (signal ? s.signals() : s.tickets()));
        }
        void requireVisible(PatrolAssessment a) {
            if (!visible(a)) throw PatrolException.missing();
        }
    }

    public Viewer viewer(String actor) {
        var user = permissions.requireActiveUser(actor);
        String name = user.getUserName();
        Set<String> codes = Set.copyOf(permissions.permissionCodes(user.getId()));
        boolean manager = codes.contains("ops:system-alert:manage");
        boolean signalView = manager || codes.contains("ops:system-alert:view") || codes.contains("agent:signal-incident:view");
        boolean ticketView = codes.contains("demand:ticket:view");
        boolean platform = name.equals(switches.platformOwner()) || permissions.roleCodes(user.getId()).contains("SUPER_ADMIN");
        var member = Set.copyOf(users.findEnabledBusinessLineCodesByUserName(name));
        Map<PatrolScopes.Scope, Map<String, Set<String>>> index = new HashMap<>();
        for (var row : roster.list(null)) {
            if (!Boolean.TRUE.equals(row.getEnabled())) continue;
            var scope = new PatrolScopes.Scope(row.getBusinessLineCode(), row.getEnvironmentCode());
            index.computeIfAbsent(scope, ignored -> new HashMap<>()).computeIfAbsent(row.getRole(), ignored -> new HashSet<>())
                    .add(row.getUserName());
        }
        var duties = new HashMap<AgentScope, Set<OncallRole>>();
        var scopes = new ArrayList<Scope>();
        for (var target : agents.allEnabledScopes()) {
            String line = target.businessLineCode();
            String env = target.environmentCode();
            var roles = EnumSet.noneOf(OncallRole.class);
            var candidates = PatrolScopes.candidates(line, env);
            for (var role : OncallRole.values()) {
                for (var scope : candidates) {
                    var names = index.getOrDefault(scope, Map.of()).get(role.name());
                    if (names == null || names.isEmpty()) continue;
                    if (names.contains(name)) roles.add(role);
                    break;
                }
            }
            duties.put(target, Set.copyOf(roles));
            boolean ticket = ticketView && (platform || member.contains(line) || !roles.isEmpty());
            boolean signal = signalView && (platform || !roles.isEmpty());
            if (ticket || signal) scopes.add(new Scope(line, env, ticket, signal));
        }
        return new Viewer(name, codes, Map.copyOf(duties), List.copyOf(scopes), platform && manager);
    }

    public boolean canReviewScope(String user) {
        if (!Objects.equals(user, switches.platformOwner())) return false;
        try {
            var owner = permissions.requireActiveUser(user);
            return permissions.permissionCodes(owner.getId()).contains("ops:system-alert:manage");
        } catch (AccessDeniedException | IllegalArgumentException unavailable) {
            return false;
        }
    }

    public boolean canReadReport(Viewer viewer, String runId) {
        if (runId == null) return false;
        try { requireReport(viewer, runId); return true; }
        catch (AccessDeniedException | PatrolException ex) { return false; }
    }

    public void requireReport(Viewer viewer, String runId) {
        if (!viewer.has("agent:task:view")) throw new AccessDeniedException("无权查看巡检报告");
        var run = runs.findRun(runId);
        if (run == null) throw PatrolException.missing();
        try {
            agents.requireAgentManage(new AgentAccessService.Actor(viewer.name(), viewer.permissions()), runs.findAgent(run.agentId()));
        } catch (AccessDeniedException | IllegalArgumentException ex) {
            throw PatrolException.missing();
        }
    }

    public void requireOwner(PatrolAssessment a, String name) {
        Viewer viewer = viewer(name);
        if (!viewer.visible(a) || !viewer.operate(a)) {
            throw new IllegalArgumentException("责任人没有当前处置所需的查看和操作权限");
        }
    }
}
