package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.model.collaboration.Collaboration.*;
import cn.aslight.workhub.dao.collaboration.CollaborationStore;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;
import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

@Service
public class CollaborationAudit {
    private final CollaborationCommands cmd;
    private final CollaborationStore db;
    private final CollaborationAccess acl;

    public CollaborationAudit(CollaborationCommands cmd, CollaborationAccess acl) {
        this.cmd = cmd;
        this.db = cmd.store;
        this.acl = acl;
    }

    private record ReviewTime(LocalDateTime deliveredAt,LocalDateTime decidedAt) {}

    /** 团队余额可能包含多个业务线，只有覆盖全队的审计员才可查看。 */
    public List<Map<String,Object>> quotas(Subject who,String team) {
        return quotas(who,team,PortalWindow.all());
    }

    public List<Map<String,Object>> quotas(Subject who,String team,PortalWindow window) {
        if (!cmd.switches.governance() || who.delegated()) throw denied();
        acl.login(who,false);
        var t=acl.active(text(team,36),false);
        var params=new HashMap<String,Object>();
        params.put("team",team);
        params.put("revision",t.version());
        String where=acl.visibleSql(who,"AUDIT",params);
        var deniedScopes=db.named.queryForObject("""
                select count(*) from pm_collab_grant_scope i where i.team_id=:team and i.revision=:revision
                and not (
                """+where+")",params,Long.class);
        if(deniedScopes!=0 || db.count("select count(*) from pm_collab_grant_scope where team_id=? and revision=?",team,t.version())==0)
            return List.of();
        return window.rows(db,"""
                select q.period_key,q.pool,q.max_runs,q.used_runs,q.reserved_runs,q.max_seconds,q.used_seconds,q.reserved_seconds,
                    (select count(*) from pm_collab_ledger l where l.team_id=q.team_id and l.period_key=q.period_key
                        and l.pool=q.pool and l.entry_type='SETTLE' and l.seconds is not null) measured,
                    (select count(*) from pm_collab_ledger l where l.team_id=q.team_id and l.period_key=q.period_key
                        and l.pool=q.pool and l.entry_type='SETTLE' and l.amount is not null) priced
                from pm_collab_quota q join pm_collab_team t on t.id=q.team_id
                where q.team_id=:team and t.version=:revision and t.enabled=true order by q.updated_at desc,q.period_key desc,q.pool desc
                """,params);
    }

    public QualityMetrics quality(Subject who,String team) {
        if (!cmd.switches.governance()) throw denied();
        var args=new HashMap<String,Object>();
        args.put("team",text(team,36));
        String scope=acl.visibleSql(who,"AUDIT",args)+" and i.team_id=:team";
        var rows=db.named.query("select i.* from pm_collab_item i where "+scope+
                " and i.original_due_at<=:at and not(i.status='CANCELED' and i.closed_at<i.original_due_at)",args,db.mapper(Item.class));
        int onTime=(int)rows.stream().filter(i->i.firstDeliveredAt()!=null && !i.firstDeliveredAt().isAfter(i.originalDueAt())).count();
        var times=db.named.query("""
            select a.delivered_at,r.created_at as decided_at from pm_collab_item i join pm_collab_artifact a on a.item_id=i.id
            left join pm_collab_review r on a.id=r.artifact_id where a.state='READY' and
            """+scope,args,db.mapper(ReviewTime.class));
        var decisions=new ArrayList<Long>();
        var backlog=new ArrayList<Long>();
        for(var r:times) {
            if(r.decidedAt==null) backlog.add(Duration.between(r.deliveredAt,cmd.now()).toMinutes());
            else decisions.add(Duration.between(r.deliveredAt,r.decidedAt).toMinutes());
        }
        return QualityMetrics.of(rows.size(),onTime,decisions,backlog);
    }

    public List<Map<String,Object>> rows(Subject who,boolean usage,boolean export) {
        return report(who,usage,export,1,20).items();
    }

    public Page<Map<String,Object>> report(Subject who,boolean usage,boolean export,int page,int size) {
        if (!cmd.switches.governance() || who.delegated()) throw denied();
        var params=new HashMap<String,Object>();
        String where=acl.visibleSql(who,"AUDIT",params);
        if(export) {
            var extra=new HashMap<String,Object>();
            where+=" and "+acl.visibleSql(who,"EXPORT",extra).replace(":action",":export");
            params.put("export","EXPORT");
        }
        String sql=usage?"""
            select l.id,l.attempt_id,l.period_key,l.pool,l.entry_type,l.seconds,l.currency,l.amount,l.price_version,l.created_at
            from pm_collab_ledger l join pm_collab_attempt a on l.attempt_id=a.id join pm_collab_item i on a.item_id=i.id
            where l.team_id=i.team_id and
            """:"""
            select l.id,l.trace_id,l.action_code,l.item_id,l.version,l.outcome,l.created_at from pm_collab_audit l
            join pm_collab_item i on l.item_id=i.id where
            """;
        params.put("start",offset(page,size));
        params.put("size",size);
        long total=export?0:db.named.queryForObject("select count(*) from ("+sql+where+") visible",params,Long.class);
        var rows=db.named.queryForList(sql+where+" order by l.created_at desc,l.id desc"+
                (export?"":" limit :size offset :start"),params);
        if(export) {
            if(rows.isEmpty()) throw denied();
            cmd.audit(id(),null,null,who.ref(),"EXPORT",usage?"usage":"audit",1,"OK");
        }
        return new Page<>(rows,export?rows.size():total,page,size);
    }

    public String csv(Subject who,boolean usage) {
        var rows=rows(who,usage,true);
        var out=new StringBuilder(String.join(",",rows.getFirst().keySet())).append("\r\n");
        for(var row:rows) {
            var line=new StringJoiner(",");
            for(var value:row.values()) {
                String cell=Objects.toString(value,"").replace("\"","\"\"");
                if(cell.stripLeading().matches("(?s)^[=+@-].*")) cell="'"+cell;
                line.add("\""+cell+"\"");
            }
            out.append(line).append("\r\n");
        }
        return out.toString();
    }
}
