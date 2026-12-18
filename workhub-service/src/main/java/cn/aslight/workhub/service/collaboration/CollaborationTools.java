package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.model.collaboration.Collaboration.*;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import java.util.*;
import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.*;
import com.fasterxml.jackson.databind.JsonNode;

@Service
public class CollaborationTools {
    private static final String LIST_INBOX="list_collaboration_inbox";
    private static final String MARK_READ="mark_collaboration_notice_read";
    public static final Map<String,String> PERMISSION = Map.of(
            LIST_INBOX,"VIEW",MARK_READ,"VIEW",
            "list_team_members","VIEW","list_collaboration_items","VIEW",
            "get_collaboration_artifact","VIEW","assign_collaboration_item","ASSIGN",
            "review_collaboration_artifact","REVIEW","request_team_assistance","ASSIST",
            "respond_team_assistance","ASSIST","escalate_collaboration_item","ASSIGN");
    private final AgentMapper agents;
    private final CollaborationCommands cmd;
    private final CollaborationAccess acl;
    private final CollaborationTeams teams;
    private final PatrolItems items;
    private final PatrolQueries queries;
    private final TeamHandoff handoff;
    private final CollaborationInbox inbox;
    private final PatrolEvidence evidence;

    public CollaborationTools(AgentMapper agents,CollaborationCommands cmd,CollaborationAccess acl,
            CollaborationTeams teams,PatrolItems items,PatrolQueries queries,TeamHandoff handoff,
            CollaborationInbox inbox,PatrolEvidence evidence) {
        this.agents=agents;
        this.cmd=cmd;
        this.acl=acl;
        this.teams=teams;
        this.items=items;
        this.queries=queries;
        this.handoff=handoff;
        this.inbox=inbox;
        this.evidence=evidence;
    }

    public boolean enabled() { return cmd.switches.enabled(); }

    public static boolean writes(String tool) {
        return MARK_READ.equals(tool) || !"VIEW".equals(PERMISSION.get(tool));
    }

    private record Delegation(Subject who,Attempt attempt) {}

    private AgentRunEntity activeRun(String token) {
        if (!enabled() || token==null || token.isBlank()) throw denied();
        var run=agents.findActiveRunByToolToken(token);
        if (run==null || !"RUNNING".equals(run.status()) || run.cancelRequested() ||
                run.leaseUntil()==null || !run.leaseUntil().isAfter(cmd.now()) || !token.equals(run.toolToken())) throw denied();
        return run;
    }

    private Delegation delegation(AgentRunEntity run) {
        if (!cmd.switches.dispatch()) throw denied();
        var a=cmd.store.forRun(run.id());
        if (a==null || !a.agentId().equals(run.agentId()) || a.terminal() || !"RUNNING".equals(a.status())) throw denied();
        var i=cmd.store.item(a.itemId(),false);
        if (!a.dueAt().isAfter(cmd.now()) || i==null || i.closed() || !"ACTIVE".equals(i.status())) throw denied();
        boolean review="REVIEW".equals(a.purpose());
        if (review && (!Objects.equals(a.artifactId(),i.activeArtifactId()) || !"PENDING".equals(i.reviewState()))) throw denied();
        if (!review && (!"INSPECTION".equals(a.purpose()) || !i.assigneeAgentId().equals(run.agentId()))) throw denied();
        var spec=cmd.json.readValue(run.specificationJson(),AgentRunSpec.class);
        var binding=cmd.json.readValue(run.providerBindingJson(),AgentProviderBinding.class);
        if (!"API".equals(binding.channelType()) || !spec.scopes().equals(List.of(i.scope()))) throw denied();
        var context=new cn.aslight.workhub.service.agent.AgentToolContext(run.id(),run.agentId(),run.requestedBy(),null,spec);
        if (!evidence.delegated(context)) throw denied();
        var who=new Subject(run.requestedBy(),run.agentId(),i.teamId(),i.scope());
        acl.login(who,false);
        if (!acl.allowed(who,i.teamId(),i.scope(),"VIEW")) throw denied();
        return new Delegation(who,a);
    }

    private boolean permits(Delegation grant,String name) {
        String action=PERMISSION.get(name);
        if (action==null || (action.equals("ASSIST") && !cmd.switches.assistance())) return false;
        if (LIST_INBOX.equals(name) || MARK_READ.equals(name)) return true;
        var who=grant.who();
        return "REVIEW".equals(grant.attempt().purpose()) && acl.allowed(who,who.teamId(),who.scope(),action);
    }

    /** 空 Optional 表示普通请求，空集合表示本轮已失权，不能退回普通工具。 */
    public Optional<Set<String>> restrictedTools(String token) {
        if (token == null || !enabled()) return Optional.empty();
        try {
            var run=activeRun(token);
            // 普通 CLI 也携带 turn。仅允许有效且未关联协作执行的 CLI 沿用原工具清单。
            if ("CLI".equals(cmd.json.readValue(run.providerBindingJson(),AgentProviderBinding.class).channelType())
                    && cmd.store.forRun(run.id()) == null) return Optional.empty();
            var grant=delegation(run);
            var result=new HashSet<String>();
            for (var name:PERMISSION.keySet()) if (permits(grant,name)) result.add(name);
            return Optional.of(Set.copyOf(result));
        } catch (Rejected | AccessDeniedException denied) {
            return Optional.of(Set.of());
        }
    }

    public Set<String> visible(String token) {
        return restrictedTools(token).orElseGet(Set::of);
    }

    public Object call(String token,String name,JsonNode args) {
        var grant=delegation(activeRun(token));
        if (!permits(grant,name)) throw denied();
        var who=grant.who();
        String key=args.path("id").asText("");
        var a=grant.attempt();
        if ("review_collaboration_artifact".equals(name) && !a.itemId().equals(key)) throw denied();
        String body=args.path("command").asText("");
        return switch(name) {
            case LIST_INBOX -> inbox.list(who,a,1,20,false,false);
            case MARK_READ -> inbox.read(who,a,text(key,36),cmd.json.readValue(body,CollaborationInbox.Read.class));
            case "list_team_members" -> teams.list(who,1,100);
            case "list_collaboration_items" -> queries.list(who,who.teamId(),null,1,20);
            case "get_collaboration_artifact" -> queries.artifact(who,text(key,36));
            case "assign_collaboration_item" -> items.create(who,cmd.json.readValue(body,NewItem.class));
            case "review_collaboration_artifact" -> items.act(who,text(key,36),"reviews",cmd.json.readValue(body,Action.class));
            case "escalate_collaboration_item" -> items.act(who,text(key,36),"escalations",cmd.json.readValue(body,Action.class));
            case "request_team_assistance" -> handoff.request(who,text(key,36),cmd.json.readValue(body,TeamHandoff.Request.class));
            case "respond_team_assistance" -> handoff.decide(who,text(key,36),cmd.json.readValue(body,Action.class));
            default -> throw denied();
        };
    }
}
