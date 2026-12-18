package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.collaboration.Collaboration.*;
import cn.aslight.workhub.dao.collaboration.CollaborationStore;
import java.time.*;
import java.util.*;
import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

/** 团队级调整不能借用单一事项的审批。申请与决定分离，决定与写入同事务。 */
public final class OrganizationChanges {
    private final CollaborationCommands cmd;
    private final CollaborationAccess acl;
    private final CollaborationStore db;
    OrganizationChanges(CollaborationCommands cmd,CollaborationAccess acl) {
        this.cmd=cmd;
        this.acl=acl;
        this.db=cmd.store;
    }

    public record Request(String requestKey,Long expectedVersion,String teamId,String kind,String reason,
                          String period,String pool,Long runs,Long seconds,String zoneId,String attemptId,
                          Boolean started,String receipt) implements Command {}
    public record Vote(String requestKey,Long expectedVersion,String digest,String reason,boolean approve) implements Command {}
    private record Change(String id,String teamId,long teamVersion,String kind,String applicant,String body,
                          String digest,String status,LocalDateTime expiresAt,long version) {}

    static ZoneId zone(CollaborationCommands cmd,String team,ZoneId fallback) {
        if(!cmd.switches.governance()) return fallback;
        String value=cmd.store.value("select zone_id from pm_collab_calendar where team_id=?",team);
        return value==null?fallback:ZoneId.of(value);
    }

    private Team authorize(Subject who,String team,boolean decision,boolean lock,boolean restoration) {
        if(!cmd.switches.governance() || who.delegated()) throw denied();
        acl.admin(who);
        var t=restoration?db.team(team,lock):acl.active(team,lock);
        if(t==null || !t.validUntil().isAfter(cmd.now())) throw hidden();
        if(!covers(who,t,"GOVERN") || decision && !covers(who,t,"APPROVE")) throw denied();
        return t;
    }

    private boolean covers(Subject who,Team team,String action) {
        var args=new HashMap<String,Object>();
        args.put("team",team.id());
        args.put("revision",team.version());
        // 停用后只允许治理人员复核恢复申请，普通业务查询仍要求团队启用。
        String allowed=acl.recoverySql(who,action,args);
        String sql="""
            select coalesce(min(if(%s,1,0)),0) from pm_collab_grant_scope i
            where i.team_id=:team and i.revision=:revision and i.revoked_at is null and i.valid_until>:at
            """.formatted(allowed);
        return db.named.queryForObject(sql,args,Integer.class)==1;
    }

    private String fingerprint(String team,String kind,String body) {
        var basis=switch(kind) {
            case "QUOTA" -> db.db.queryForList("select period_key,pool,max_runs,max_seconds from pm_collab_quota where team_id=? order by period_key,pool",team);
            case "ZONE" -> db.db.queryForList("select zone_id,version from pm_collab_calendar where team_id=?",team);
            default -> List.of();
        };
        return hash(cmd.encode(List.of(team,kind,body,basis)));
    }

    Result stage(Subject who,String team,String kind,Command body,String trace) {
        var t=authorize(who,team,false,true,"GRANTS".equals(kind));
        version(body.expectedVersion(),t.version());
        String key=id(),json=cmd.encode(body);
        var digest=fingerprint(team,kind,json);
        String before=switch(kind) {
            case "ZONE" -> zone(cmd,team,ZoneId.of("Asia/Shanghai")).getId();
            case "QUOTA" -> {
                var q=(Request)body;
                var value=db.value("select concat(max_runs,' 次 / ',max_seconds,' 秒') from pm_collab_quota where team_id=? and period_key=? and pool=?",team,q.period,q.pool);
                yield value==null?"未设置":value;
            }
            case "GRANTS" -> "授权版本 "+t.version()+" · 负责人 "+t.leaderAgentId()+" · 接管人 "+t.takeoverUser();
            default -> "未知用量，额度冻结";
        };
        db.db.update("""
                insert into pm_collab_change(id,team_id,team_version,kind,applicant,body,digest,status,expires_at,version,before_summary)
                values(?,?,?,?,?,?,?,'PENDING',?,1,?)
                """,key,team,t.version(),kind,who.user(),json,digest,cmd.now().plusHours(24),before);
        return new Result(key,1,"PENDING",trace,null,null,key);
    }

    public Result request(Subject who,Request in) {
        return cmd.run(who,"CHANGE",text(in.teamId,36),in,()->{
            authorize(who,in.teamId,false,true,false);
            return new CollaborationCommands.Target(in.teamId,null);
        },trace->{
            validate(in);
            return stage(who,in.teamId,in.kind,in,trace);
        });
    }

    private void validate(Request in) {
        text(in.reason,500);
        switch(text(in.kind,24)) {
            case "ZONE" -> require(in.zoneId!=null && ZoneId.getAvailableZoneIds().contains(in.zoneId),"无效时区");
            case "QUOTA" -> require(in.period!=null && in.period.matches("[1-9][0-9]{3}-(0[1-9]|1[012])")
                    && in.pool!=null && Set.of("NORMAL","GUARANTEED").contains(in.pool) && in.runs!=null && in.runs>=0 &&
                    in.seconds!=null && in.seconds>=0,"核对周期及额度");
            case "USAGE" -> {
                text(in.receipt,128);
                var a=db.attempt(text(in.attemptId,36),true);
                if(a==null || !in.teamId.equals(db.item(a.itemId(),false).teamId()) || !"REMOTE".equals(a.purpose())) throw hidden();
                require(a.terminal() && in.started!=null && in.seconds!=null && in.seconds>=0 &&
                        (in.started || in.seconds==0 && "REJECTED".equals(a.status())),"须先取得终态，未启动须有拒绝回执");
                if(db.count("select count(*) from pm_collab_ledger where attempt_id=? and entry_type='RESERVE'",a.id())==0 ||
                   db.count("select count(*) from pm_collab_ledger where attempt_id=? and entry_type<>'RESERVE'",a.id())>0)
                    throw conflict("无待核销预留");
            }
            default -> throw denied();
        }
    }

    private void apply(Change row,String trace) {
        if("GRANTS".equals(row.kind)) {
            var input=cmd.json.readValue(row.body,TeamInput.class);
            new CollaborationTeams(cmd,acl).write(Subject.human(row.applicant),row.teamId,input,trace);
            return;
        }
        var in=cmd.json.readValue(row.body,Request.class);
        validate(in);
        switch(row.kind) {
            case "ZONE" -> db.db.update("""
                    insert into pm_collab_calendar values(?,?,1) on duplicate key update zone_id=?,version=version+1
                    """,row.teamId,in.zoneId,in.zoneId);
            case "QUOTA" -> {
                db.db.update("insert ignore into pm_collab_quota(team_id,period_key,pool,max_runs,max_seconds) values(?,?,?,0,0)",
                        row.teamId,in.period,in.pool);
                changed(db.db.update("""
                        update pm_collab_quota set max_runs=?,max_seconds=? where team_id=? and period_key=? and pool=?
                        and used_runs+reserved_runs<=? and used_seconds+reserved_seconds<=?
                        """,in.runs,in.seconds,row.teamId,in.period,in.pool,in.runs,in.seconds));
            }
            case "USAGE" -> new QuotaLedger(cmd,acl).settle(in.attemptId,in.started,in.seconds,null);
            default -> throw denied();
        }
    }

    public Result vote(Subject who,String key,Vote vote) {
        return cmd.run(who,"CHANGE_DECIDE",key,vote,()->{
            var team=db.value("select team_id from pm_collab_change where id=?",key);
            if(team==null) throw hidden();
            authorize(who,team,true,true,"GRANTS".equals(db.value("select kind from pm_collab_change where id=?",key)));
            return new CollaborationCommands.Target(team,null);
        },trace->{
            var row=db.one(Change.class,"select * from pm_collab_change where id=? for update",key);
            if(who.user().equals(row.applicant)) throw denied();
            var t=authorize(Subject.human(row.applicant),row.teamId,false,true,"GRANTS".equals(row.kind));
            version(vote.expectedVersion,row.version);
            if(!row.status.equals("PENDING") || !row.expiresAt.isAfter(cmd.now()) || !row.digest.equals(vote.digest)
                    || t.version()!=row.teamVersion || !row.digest.equals(fingerprint(row.teamId,row.kind,row.body))) throw conflict("申请已失效");
            String state=vote.approve?"APPLIED":"REJECTED";
            if(vote.approve) apply(row,trace);
            changed(db.db.update("""
                    update pm_collab_change set status=?,decided_by=?,decision_reason=?,decided_at=?,version=2 where id=? and version=1
                    """,state,who.user(),text(vote.reason,500),cmd.now(),key));
            return new Result(key,2,state,trace);
        });
    }

    public List<Map<String,Object>> list(Subject who,String team) {
        return list(who,team,PortalWindow.all());
    }

    public List<Map<String,Object>> list(Subject who,String team,PortalWindow window) {
        var t=authorize(who,team,false,false,true);
        var rows=window.rows(db,"""
                select id,kind,applicant,team_version,before_summary,body,digest,version,status,expires_at,decided_by,decision_reason from pm_collab_change
                where team_id=:team and (:enabled or kind='GRANTS' and team_version=:version) order by updated_at desc,id desc
                """,Map.of("team",team,"enabled",t.enabled(),"version",t.version()));
        boolean approve=covers(who,t,"APPROVE");
        for(var row:rows) {
            var expiry=row.get("expires_at");
            var until=expiry instanceof java.sql.Timestamp stamp?stamp.toLocalDateTime():(LocalDateTime)expiry;
            row.put("expires_at",instant(until));
            boolean current=until.isAfter(cmd.now()) && ((Number)row.get("team_version")).longValue()==t.version();
            row.put("canDecide",approve && current && "PENDING".equals(row.get("status")) && !who.user().equals(row.get("applicant")));
            row.put("currentVersion",current);
        }
        return rows;
    }
}
