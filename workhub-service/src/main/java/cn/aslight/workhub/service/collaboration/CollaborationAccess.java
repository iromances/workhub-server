package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.collaboration.Collaboration.*;
import cn.aslight.workhub.dao.collaboration.CollaborationStore;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;

import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.service.agent.AgentAccessService;
import cn.aslight.workhub.service.collaboration.CollaborationCommands.Target;

/** 无显式范围即拒绝。管理员可以维护名册，不因此获得事项正文或跨业务线汇总。 */
@Service
public class CollaborationAccess {
    static final Set<String> ACTIONS = Set.of("VIEW","WORK","ASSIGN","REVIEW","TAKEOVER","DIGEST","ASSIST",
            "REMOTE","AUDIT","EXPORT","APPROVE","GOVERN","SAMPLE","MANAGE");
    private final AgentAccessService access;
    private final AgentMapper agents;
    private final CollaborationCommands commands;
    private final CollaborationStore store;

    public CollaborationAccess(AgentAccessService access, AgentMapper agents, CollaborationCommands commands) {
        this.access = access;
        this.agents = agents;
        this.commands = commands;
        this.store = commands.store;
    }

    AgentAccessService.Actor login(Subject who, boolean writes) {
        commands.switches.requireEnabled();
        var actor = access.actor(who.user());
        actor.require("agent:view");
        if (writes) actor.require("agent:task:operate");
        if (who.delegated()) {
            if (who.teamId() == null || who.scope() == null) throw denied();
            member(who.agentId(), who.scope());
        }
        return actor;
    }

    void admin(Subject who) {
        if (who.delegated()) throw denied();
        login(who, true).require("agent:manage");
    }

    void checkUser(String user) { access.actor(text(user, 100)).require("agent:view"); }

    AgentDefinitionEntity member(String agentId, AgentScope scope) {
        var def = agents.findAgent(text(agentId,64));
        if (def == null || !def.enabled()) throw denied();
        checkUser(def.ownerName());
        var config = commands.json.readValue(def.configurationJson(), AgentConfiguration.class);
        // REQ-33693caf：未限定范围（空列表）的员工不限范围，与其余链路的 allowsScope 同口径；有明确范围的仍须包含该范围。
        if (!config.allowsScope(scope)) throw denied();
        access.validateScopes(List.of(scope));
        return def;
    }

    Team active(String teamId, boolean lock) {
        var team = store.team(teamId, lock);
        if (team == null || !team.enabled() || !team.validUntil().isAfter(commands.now())) throw hidden();
        return team;
    }

    boolean allowed(Subject who, String team, AgentScope scope, String action) {
        if (who.delegated() && (!team.equals(who.teamId()) || !scope.equals(who.scope()))) return false;
        return granted(team, who.type(), who.id(), scope, action);
    }

    boolean takeoverOwner(Subject who,Item item) {
        return !who.delegated() && "ESCALATED".equals(item.status()) && !item.closed()
                && who.user().equals(item.takenBy()) && who.user().equals(active(item.teamId(),false).takeoverUser())
                && allowed(who,item.teamId(),item.scope(),"TAKEOVER");
    }

    boolean granted(String teamId, String type, String subject, AgentScope scope, String action) {
        return checkGrant(teamId,type,subject,scope,action,false);
    }

    boolean recovery(Subject who,String teamId,AgentScope scope,String action) {
        admin(who);
        return Set.of("GOVERN","APPROVE").contains(action) && checkGrant(teamId,who.type(),who.id(),scope,action,true);
    }

    private boolean checkGrant(String teamId,String type,String subject,AgentScope scope,String action,boolean recovery) {
        var now = commands.now();
        var sql = """
            select count(*) from pm_collab_grant_scope g join pm_collab_team t on t.id=g.team_id
            where t.id=:team and (t.enabled=true or :recovery) and t.valid_until>:at and g.revision=t.version
              and g.revoked_at is null and g.valid_until>:at and g.subject_type=:type and g.subject_id=:subject
              and g.line_code=:line and g.env_code=:env and g.action_code=:action
            """ + Organization.ceiling(commands.switches.governance());
        return store.named.queryForObject(sql,Map.of("team",teamId,"recovery",recovery,"at",now,"type",type,"subject",subject,
                "line",scope.businessLineCode(),"env",scope.environmentCode(),"action",action),Long.class)>0;
    }

    Target authorize(Subject who, String team, AgentScope scope, String action) {
        login(who, true);
        scope(scope);
        active(team,true);
        if (!allowed(who,team,scope,action)) throw denied();
        access.validateScopes(List.of(scope));
        return new Target(team,null);
    }

    Item visible(Subject who, String id, boolean lock) {
        login(who, lock);
        var item = store.item(id, false);
        if (item == null) throw hidden();
        if (lock) {
            active(item.teamId(),true);
            item = store.item(id,true);
        }
        if (!allowed(who,item.teamId(),item.scope(),"VIEW")) throw hidden();
        return item;
    }

    Target item(Subject who, String id, String action) {
        Item item = visible(who,id,true);
        if (!allowed(who,item.teamId(),item.scope(),action)) throw denied();
        return new Target(item.teamId(),item.id());
    }

    void employee(String teamId, String agentId, AgentScope scope, String action) {
        if (!granted(teamId,"AGENT",agentId,scope,action)) throw denied();
        member(agentId,scope);
    }

    /** 过滤在分页之前应用，一次绑定主体和完整的业务线、环境组合。外表固定别名 i。 */
    String visibleSql(Subject who, String action, Map<String,Object> params) {
        return scopeSql(who,action,params,false);
    }

    String recoverySql(Subject who,String action,Map<String,Object> params) {
        admin(who);
        if(!Set.of("GOVERN","APPROVE").contains(action)) throw denied();
        return scopeSql(who,action,params,true);
    }

    private String scopeSql(Subject who,String action,Map<String,Object> params,boolean recovery) {
        login(who,false);
        params.put("actorType",who.type());
        params.put("actorId",who.id());
        params.put("at",commands.now());
        params.put("action",action);
        String predicate = """
            exists (select 1 from pm_collab_grant_scope g join pm_collab_team t on t.id=g.team_id
             where g.team_id=i.team_id and g.revision=t.version and %s t.valid_until>:at
               and g.revoked_at is null and g.valid_until>:at and g.action_code=:action
               and g.subject_type=:actorType and g.subject_id=:actorId
               and g.line_code=i.line_code and g.env_code=i.env_code
            """.formatted(recovery?"":"t.enabled=true and") + Organization.ceiling(commands.switches.governance()) + ")";
        if (!who.delegated()) return predicate;
        params.put("fixedTeam",who.teamId());
        params.put("fixedLine",who.scope().businessLineCode());
        params.put("fixedEnv",who.scope().environmentCode());
        return predicate + " and i.team_id=:fixedTeam and i.line_code=:fixedLine and i.env_code=:fixedEnv";
    }
}
