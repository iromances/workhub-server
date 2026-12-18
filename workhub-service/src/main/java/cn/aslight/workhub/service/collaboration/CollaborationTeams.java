package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.collaboration.Collaboration.*;
import cn.aslight.workhub.dao.collaboration.CollaborationStore;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;

import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

import cn.aslight.workhub.service.collaboration.CollaborationCommands.Target;

@Service
public class CollaborationTeams {
    private final CollaborationCommands commands;
    private final CollaborationAccess acl;
    private final CollaborationStore store;

    private record GrantRow(String teamId,long revision,boolean withinCeiling,String zoneId,String subjectType, String subjectId, String lineCode, String envCode,
                            String actionCode, LocalDateTime validUntil) {}
    public CollaborationTeams(CollaborationCommands commands, CollaborationAccess acl) {
        this.commands = commands;
        this.acl = acl;
        this.store = commands.store;
    }

    public Map<String,Object> capabilities(Subject who) {
        if (!commands.switches.enabled()) return Map.of("enabled",false);
        var actor = acl.login(who,false);
        boolean manage = actor.has("agent:manage") && actor.has("agent:task:operate") && !who.delegated();
        // 能力探测只需要一个通过当前范围和组织上限的团队，不加载团队成员。
        if (!manage) {
            var args=new HashMap<String,Object>();
            var view=acl.visibleSql(who,"VIEW",args);
            if(!Boolean.TRUE.equals(store.named.queryForObject("""
                    select exists(select 1 from pm_collab_grant_scope i where i.subject_type=:actorType
                    and i.subject_id=:actorId and i.action_code=:action and i.revoked_at is null and
                    """+view+")",args,Boolean.class))) return Map.of("enabled",false);
        }
        return fields("enabled",true,"manage",manage,"dispatch",commands.switches.dispatch(),
                "assistance",commands.switches.assistance(),"a2a",commands.switches.a2a(),
                "governance",commands.switches.governance(),"operate",actor.has("agent:task:operate"));
    }

    public Page<Map<String,Object>> list(Subject who, int page, int size) {
        return list(who,page,size,false);
    }

    public Page<Map<String,Object>> list(Subject who,int page,int size,boolean mineOnly) {
        int offset = offset(page,size);
        var actor = acl.login(who,false);
        boolean admin = !who.delegated() && actor.has("agent:manage") && actor.has("agent:task:operate");
        var result = new ArrayList<Map<String,Object>>();
        var bind=new HashMap<String,Object>();
        bind.put("size",size);
        bind.put("start",offset);
        String source=" from pm_collab_team team";
        if(!admin || mineOnly) {
            var view=acl.visibleSql(who,"VIEW",bind).replace(":action","'VIEW'");
            if(admin && commands.switches.governance())
                view="("+view+" or "+acl.recoverySql(who,"GOVERN",bind)+")";
            source+=" join (select distinct i.team_id from pm_collab_grant_scope i "+
                    "where i.subject_type=:actorType and i.subject_id=:actorId and i.revoked_at is null "+
                    "and i.action_code in ('VIEW','GOVERN') and ("+view+")) authorized on authorized.team_id=team.id";
        }
        long total=store.named.queryForObject("select count(*)"+source,bind,Long.class);
        var teams=store.named.query("select team.*"+source+" order by team.updated_at desc,team.id desc limit :size offset :start",
                bind,store.mapper(Team.class));
        var now=commands.now();
        var grants=new HashMap<String,List<GrantRow>>();
        var ids=teams.stream().map(Team::id).toList();
        boolean governance=commands.switches.governance();
        // 成员、组织上限和日历统一批读，避免每个团队和每条授权单独取连接。
        String grantSql="select g.*, c.zone_id, (true "+Organization.ceiling(governance)+"""
                ) within_ceiling from pm_collab_grant_scope g join pm_collab_team t
                on t.id=g.team_id and g.revision=t.version
                left join pm_collab_calendar c on c.team_id=g.team_id
                where g.team_id in (:ids) and g.revoked_at is null
                order by g.team_id,g.subject_type,g.subject_id,g.line_code,g.env_code,g.action_code
                """;
        for(int start=0;start<ids.size();start+=100) {
            var args=Map.of("ids",ids.subList(start,Math.min(ids.size(),start+100)),"at",now);
            for(var row:store.named.query(grantSql,args,store.mapper(GrantRow.class)))
                grants.computeIfAbsent(row.teamId(),ignored->new ArrayList<>()).add(row);
        }
        for (var t : teams) {
            if (who.delegated() && !t.id().equals(who.teamId())) continue;
            var rows=grants.getOrDefault(t.id(),List.of()).stream().filter(g->g.revision()==t.version()).toList();
            var zone=governance && !rows.isEmpty()?rows.getFirst().zoneId():null;
            var mine = rows.stream().filter(x -> x.subjectType.equals(who.type()) && x.subjectId.equals(who.id())
                    && x.validUntil.isAfter(now) && (t.enabled() || admin && Set.of("GOVERN","APPROVE").contains(x.actionCode)) && t.validUntil().isAfter(now)
                    && (!who.delegated() || same(x,who.scope())) && x.withinCeiling()).toList();
            var scopes = mine.stream().filter(r -> r.actionCode.equals("VIEW")).map(this::range).distinct().toList();
            if (!admin && scopes.isEmpty()) continue;
            var visible = admin ? rows : rows.stream().filter(g -> scopes.contains(range(g))
                    && g.validUntil.isAfter(now) && (mine.contains(g) || "AGENT".equals(g.subjectType)
                    && mine.stream().anyMatch(m -> same(m,range(g)) && "ASSIGN".equals(m.actionCode)))).toList();
            result.add(fields("id",t.id(),"name",t.name(),"kind",t.kind(),"enabled",t.enabled(),
                    "autoReview",t.autoReview(),"leaderAgentId",t.leaderAgentId(),"version",t.version(),
                    "takeoverUser",admin || who.user().equals(t.takeoverUser()) ? t.takeoverUser() : null,
                    "validUntil",t.validUntil(),"parentId",admin ? t.parentId() : null,
                    "zoneId",zone==null?"Asia/Shanghai":zone,"grants",group(visible),"myGrants",group(mine),"updatedAt",t.updatedAt(),
                    "allowedActions",admin ? List.of("EDIT") : List.of()));
        }
        return new Page<>(result,total,page,size);
    }

    private AgentScope range(GrantRow g) { return new AgentScope(g.lineCode,g.envCode); }
    private boolean same(GrantRow g, AgentScope scope) { return range(g).equals(scope); }
    private List<Grant> group(List<GrantRow> rows) {
        record Key(String type,String id,AgentScope range,Instant until) {}
        var groups = new LinkedHashMap<Key,List<String>>();
        for (var g : rows) groups.computeIfAbsent(new Key(g.subjectType,g.subjectId,range(g),instant(g.validUntil)),
                ignored -> new ArrayList<>()).add(g.actionCode);
        return groups.entrySet().stream().map(e -> {
            var k=e.getKey();
            return new Grant(k.type,k.id,k.range,e.getValue(),k.until);
        }).toList();
    }

    public Map<String,Object> preview(Subject who,String id) {
        acl.admin(who);
        var team=store.team(id,false);
        if(team==null) throw hidden();
        return StopImpact.read(commands,acl,who,id,null,team.version());
    }

    public Result save(Subject who, String teamId, TeamInput body) {
        return save(who,teamId,body,null);
    }

    public Result save(Subject who, String teamId, TeamInput body,String impactKey) {
        return commands.run(who, teamId==null ? "CREATE_TEAM":"UPDATE_TEAM", teamId==null?"new":teamId,body,()->{
            acl.admin(who);
            if (teamId!=null && store.team(teamId,true)==null) throw hidden();
            return new Target(teamId,null);
        },trace -> {
            if(teamId!=null && !body.enabled() && impactKey!=null) StopImpact.check(preview(who,teamId),impactKey);
            if(teamId!=null && body.enabled() && expands(store.team(teamId,true),body)) {
                if (commands.switches.governance())
                    return new OrganizationChanges(commands,acl).stage(who,teamId,"GRANTS",body,trace);
                new Governance(commands,acl).requirePilot(teamId);
            }
            return write(who,teamId,body,trace);
        });
    }

    private boolean expands(Team old,TeamInput input) {
        if(!old.enabled() || !Objects.equals(old.parentId(),input.parentId()) || !Objects.equals(old.takeoverUser(),input.takeoverUser())
                || !old.leaderAgentId().equals(input.leaderAgentId()) || input.autoReview() && !old.autoReview()
                || utc(input.validUntil()).isAfter(old.validUntil())) return true;
        for(var g:input.grants()) for(String action:g.actions())
            if(store.count("""
                    select count(*) from pm_collab_grant_scope where team_id=? and revision=? and subject_type=? and subject_id=?
                    and line_code=? and env_code=? and action_code=? and revoked_at is null and valid_until>=?
                    """,old.id(),old.version(),g.subjectType(),g.subjectId(),g.scope().businessLineCode(),g.scope().environmentCode(),
                    action,utc(g.validUntil()==null?input.validUntil():g.validUntil()))==0) return true;
        return false;
    }

    Result write(Subject who, String teamId, TeamInput body, String trace) {
        var now=commands.now();
        String id=teamId==null?id():teamId;
        var before = teamId==null?null:store.team(teamId,true);
        if (before!=null) version(body.expectedVersion(),before.version());
        long v=before==null?1:before.version()+1;
        require(Set.of("INSPECTION","DEVELOPMENT","TEST").contains(body.kind()),"团队类型不支持");
        require(!body.enabled() || utc(body.validUntil()).isAfter(now),"已启用团队须在有效期内");
        if (body.parentId()!=null || commands.switches.governance()) {
            require(commands.switches.governance(),"多级团队尚未启用");
            var tree=new HashMap<String,String>();
            for (var t:store.list(Team.class,"select * from pm_collab_team order by id for update"))
                tree.put(t.id(),t.parentId());
            tree.put(id,body.parentId());
            for(String leaf:tree.keySet()) Organization.path(tree,leaf);
        }
        if (body.enabled()) acl.checkUser(body.takeoverUser());
        if (before==null) {
            store.db.update("""
                insert into pm_collab_team(id,name,kind,leader_agent_id,takeover_user,enabled,auto_review,
                    parent_id,valid_until,version,created_by,updated_at) values(?,?,?,?,?,?,?,?,?,?,?,?)
                """,id,text(body.name(),120),body.kind(),body.leaderAgentId(),body.takeoverUser(),body.enabled(),
                    body.autoReview(),body.parentId(),utc(body.validUntil()),v,who.user(),now);
        } else {
            require(body.kind().equals(before.kind()),"团队用途不可更换");
            changed(store.db.update("""
                update pm_collab_team set name=?,leader_agent_id=?,takeover_user=?,enabled=?,auto_review=?,
                  parent_id=?,valid_until=?,version=?,updated_at=? where id=? and version=?
                """,text(body.name(),120),body.leaderAgentId(),body.takeoverUser(),body.enabled(),
                    body.autoReview(),body.parentId(),utc(body.validUntil()),v,now,id,before.version()));
            store.db.update("update pm_collab_membership set revoked_at=? where team_id=? and revoked_at is null",now,id);
            store.db.update("update pm_collab_grant_scope set revoked_at=? where team_id=? and revoked_at is null",now,id);
        }
        var members = new HashSet<List<String>>();
        for (Grant g : body.grants()) {
            scope(g.scope());
            var expiry=utc(g.validUntil()==null?body.validUntil():g.validUntil());
            require(!expiry.isAfter(utc(body.validUntil())),"授权不能超过团队期限");
            boolean agent="AGENT".equals(g.subjectType());
            require(agent || "USER".equals(g.subjectType()),"授权对象须为人员或数字员工");
            require(CollaborationAccess.ACTIONS.containsAll(g.actions()),"授权动作无效");
            if (agent) require(Collections.disjoint(g.actions(),Set.of("MANAGE","TAKEOVER","GOVERN","APPROVE","EXPORT","AUDIT","SAMPLE")),
                    "人工权限不能授予数字员工");
            if (body.enabled() && expiry.isAfter(now)) {
                if (agent) acl.member(g.subjectId(),g.scope());
                else acl.checkUser(g.subjectId());
            }
            if (members.add(List.of(g.subjectType(),g.subjectId()))) {
                String role=agent ? g.subjectId().equals(body.leaderAgentId())?"LEADER":"WORKER"
                        : g.subjectId().equals(body.takeoverUser())?"TAKEOVER":"HUMAN";
                store.db.update("""
                    insert into pm_collab_membership(team_id,subject_type,subject_id,member_role,revision)
                    values(?,?,?,?,?)
                    """,id,g.subjectType(),g.subjectId(),role,v);
            }
            for (String action : g.actions()) {
                store.db.update("""
                    insert into pm_collab_grant_scope(team_id,revision,subject_type,subject_id,line_code,env_code,action_code,valid_until)
                    values(?,?,?,?,?,?,?,?)
                    """,id,v,g.subjectType(),g.subjectId(),g.scope().businessLineCode(),g.scope().environmentCode(),action,expiry);
            }
        }
        return new Result(id,v,body.enabled()?"ENABLED":"DISABLED",trace);
    }
}
