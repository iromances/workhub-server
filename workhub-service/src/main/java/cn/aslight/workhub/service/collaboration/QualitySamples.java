package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.model.collaboration.Collaboration.*;
import cn.aslight.workhub.dao.collaboration.CollaborationStore;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;
import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

@Service
public class QualitySamples {
    private final CollaborationCommands cmd;
    private final CollaborationStore db;
    private final CollaborationAccess acl;

    public QualitySamples(CollaborationCommands cmd, CollaborationAccess acl) {
        this.cmd = cmd;
        this.db = cmd.store;
        this.acl = acl;
    }

    public record Decision(String requestKey,Long expectedVersion,String decision,String reason,String artifactId) implements Command {}
    private record Sample(String id,String artifactId,String itemId,String batchId,String stratum,String decision) {}

    /** 同一批次在团队锁内冻结全集，重复执行不改变样本。 */
    public record Batch(String requestKey,Long expectedVersion,String teamId,String month) implements Command {}

    public Result batch(Subject who,Batch body) {
        if(who.delegated() || !cmd.switches.governance()) throw denied();
        String team=text(body.teamId,36);
        return cmd.run(who,"SAMPLE_BATCH",team,body,()->{
            acl.login(who,true);
            var t=acl.active(team,true);
            CollaborationCommands.Target target=null;
            for(var scope:db.list(cn.aslight.workhub.model.agent.AgentScope.class,
                    "select distinct line_code business_line_code,env_code environment_code from pm_collab_grant_scope where team_id=? and revision=?",
                    team,t.version())) {
                target=acl.authorize(who,team,scope,"GOVERN");
                acl.authorize(who,team,scope,"SAMPLE");
            }
            if(target==null) throw denied();
            return target;
        },trace->{
            var t=db.team(team,false);
            version(body.expectedVersion,t.version());
            require(body.month!=null && body.month.matches("[1-9][0-9]{3}-(0[1-9]|1[012])"),"月份无效");
            freeze(team,YearMonth.parse(body.month),OrganizationChanges.zone(cmd,team,ZoneId.of("Asia/Shanghai")));
            return new Result(team,t.version(),"FROZEN",trace);
        });
    }

    void freeze(String team,YearMonth month,ZoneId zone) {
        if(!cmd.switches.enabled() || !cmd.switches.governance()) throw denied();
        cmd.transaction(()->{
            acl.active(team,true);
            var from=utc(month.atDay(1).atStartOfDay(zone).toInstant());
            var until=utc(month.plusMonths(1).atDay(1).atStartOfDay(zone).toInstant());
            require(!until.isAfter(cmd.now()),"只抽取已结束周期");
            String batch=hash(cmd.encode(List.of("sha256-v1",team,month.toString(),zone.getId())));
            if (db.count("select count(*) from pm_collab_sample where team_id=? and batch_id=?",team,batch)>0) return null;
            for(String stratum:List.of("ACCEPTED","RETURNED")) {
                var candidates=db.db.queryForList("""
                    select r.artifact_id from pm_collab_review r join pm_collab_item i on r.item_id=i.id
                    where i.team_id=? and r.decision=? and r.created_at>=? and r.created_at<?
                    """,String.class,team,stratum,from,until);
                var selected=new HashSet<>(QualityMetrics.sample(batch,candidates));
                for(String key:candidates) db.db.update("""
                    insert into pm_collab_sample(id,team_id,artifact_id,batch_id,stratum,rank_hash,selected,created_at)
                    values(?,?,?,?,?,?,?,?)
                    """,id(),team,key,batch,stratum,hash(batch+":"+key),selected.contains(key),cmd.now());
            }
            return null;
        });
    }

    public List<Map<String,Object>> list(Subject who) {
        return list(who,PortalWindow.all());
    }

    public List<Map<String,Object>> list(Subject who,PortalWindow window) {
        if(who.delegated() || !cmd.switches.governance()) throw denied();
        var params=new HashMap<String,Object>();
        String sql="""
            select s.*,i.id item_id from pm_collab_sample s join pm_collab_artifact a on a.id=s.artifact_id
            join pm_collab_item i on i.id=a.item_id where s.selected=true and
            """+acl.visibleSql(who,"SAMPLE",params)+" order by coalesce(s.decided_at,s.created_at) desc,s.id desc";
        return window.rows(db,sql,params,db.mapper(Sample.class)).stream().map(s->fields("id",s.id,"artifactId",s.artifactId,
                "itemId",s.itemId,"batchId",s.batchId,"stratum",s.stratum,"decision",s.decision,"version",s.decision==null?1:2)).toList();
    }

    public List<Map<String,Object>> impact(Subject who) {
        return impact(who,PortalWindow.all());
    }

    public List<Map<String,Object>> impact(Subject who,PortalWindow window) {
        if(who.delegated() || !cmd.switches.governance()) throw denied();
        var params=new HashMap<String,Object>();
        String visible=acl.visibleSql(who,"SAMPLE",params);
        return window.rows(db,"""
                select i.team_id,s.batch_id,s.stratum,count(*) candidates,sum(s.selected) chosen,
                    count(s.decision) reviewed,sum(if(s.decision='MISSED',1,0)) missed,
                    sum(if(s.decision='WRONG_RETURN',1,0)) wrong_return,
                    sum(if(s.decision='EFFECTIVE',1,0)) effective,sum(if(s.decision='INSUFFICIENT',1,0)) insufficient
                from pm_collab_sample s join pm_collab_artifact a on a.id=s.artifact_id
                join pm_collab_item i on i.id=a.item_id where
                """+visible+" group by i.team_id,s.batch_id,s.stratum order by max(coalesce(s.decided_at,s.created_at)) desc,max(s.id) desc",params);
    }

    public Result decide(Subject who,String key,Decision body) {
        if(who.delegated() || !cmd.switches.governance()) throw denied();
        return cmd.run(who,"SAMPLE",key,body,()->{
            var item=db.value("""
                select a.item_id from pm_collab_sample s join pm_collab_artifact a on a.id=s.artifact_id
                where s.id=? and s.selected=true and a.id=?
                """,key,body.artifactId);
            if(item==null) throw hidden();
            return acl.item(who,item,"SAMPLE");
        },trace->{
            version(body.expectedVersion,1);
            require(Set.of("MISSED","WRONG_RETURN","EFFECTIVE","INSUFFICIENT").contains(text(body.decision,32)),"无效裁决");
            changed(db.db.update("""
                update pm_collab_sample set decision=?,reason=?,actor=?,decided_at=? where id=? and decision is null
                """,body.decision,text(body.reason,1000),who.user(),cmd.now(),key));
            return new Result(key,2,body.decision,trace);
        });
    }
}
