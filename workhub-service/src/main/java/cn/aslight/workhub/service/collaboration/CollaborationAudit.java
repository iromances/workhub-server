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

    public List<Map<String,Object>> rows(Subject who,boolean export) {
        return report(who,export,1,20).items();
    }

    public Page<Map<String,Object>> report(Subject who,boolean export,int page,int size) {
        if (!cmd.switches.governance() || who.delegated()) throw denied();
        var params=new HashMap<String,Object>();
        String where=acl.visibleSql(who,"AUDIT",params);
        if(export) {
            var extra=new HashMap<String,Object>();
            where+=" and "+acl.visibleSql(who,"EXPORT",extra).replace(":action",":export");
            params.put("export","EXPORT");
        }
        String sql="""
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
            cmd.audit(id(),null,null,who.ref(),"EXPORT","audit",1,"OK");
        }
        return new Page<>(rows,export?rows.size():total,page,size);
    }

    public String csv(Subject who) {
        var rows=rows(who,true);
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
