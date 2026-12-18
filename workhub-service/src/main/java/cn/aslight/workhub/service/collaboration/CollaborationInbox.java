package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.model.collaboration.Collaboration.*;
import cn.aslight.workhub.dao.collaboration.CollaborationStore;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;
import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

@Service
public class CollaborationInbox {
    /** 只传达现有动作结果，不为同一次决策重复生成待办。 */
    private static final Set<String> INFORMATION=Set.of("DUE_CREATED","ATTEMPT_CHANGED","REVIEW_DECIDED",
            "ASSIST_DECIDED","APPROVAL_DECIDED","APPROVED_INTENT","USAGE_SETTLED");
    private final CollaborationCommands cmd;
    private final CollaborationStore db;
    private final CollaborationAccess acl;

    public CollaborationInbox(CollaborationCommands cmd, CollaborationAccess acl) {
        this.cmd = cmd;
        this.db = cmd.store;
        this.acl = acl;
    }

    private record Notice(String id,String itemId,String eventType,long version,LocalDateTime readAt,LocalDateTime handledAt) {}
    public record Read(String requestKey,Long expectedVersion) implements Command {}

    public void drain() {
        if (!cmd.switches.enabled()) return;
        cmd.transaction(()->{
            var events = db.list(Event.class,"""
                select * from pm_collab_outbox where delivered_at is null and available_at<=? and item_id is not null
                order by available_at,id limit 100 for update skip locked
                """,cmd.now());
            for (var event:events) {
                var i=db.item(event.itemId(),false);
                var team=db.team(i.teamId(),false);
                if (db.count("select count(*) from pm_collab_receipt where consumer='inbox' and event_id=?",event.id())==0) {
                    String recipient=switch(event.eventType()) {
                        case "ITEM_ASSIGNED" -> "agent/"+cmd.json.readTree(event.payload()).path("agentId").asText(i.assigneeAgentId());
                        case "ARTIFACT_READY" -> reviewRecipient(team,i);
                        default -> "user/"+team.takeoverUser();
                    };
                    db.db.update("""
                        insert into pm_collab_inbox(id,recipient,event_id,item_id,event_type,version,created_at)
                        values(?,?,?,?,?,1,?)
                        """,id(),recipient,event.id(),i.id(),event.eventType(),event.createdAt());
                    db.db.update("insert into pm_collab_receipt values('inbox',?,?)",event.id(),cmd.now());
                }
                db.db.update("update pm_collab_outbox set delivered_at=? where id=?",cmd.now(),event.id());
            }
            // 仅按原轮次、原成果和真实决定办结。证据保全等事项版本变化与办理无关。
            db.named.update("""
                update pm_collab_inbox n join pm_collab_item i on n.item_id=i.id
                join pm_collab_outbox e on e.id=n.event_id
                left join pm_collab_attempt a on a.item_id=i.id and a.id=json_unquote(json_extract(e.payload,'$.attemptId'))
                set n.handled_at=:at,n.version=n.version+1 where n.handled_at is null and
                (i.closed_at is not null or n.event_type in (:information)
                    or (n.event_type='ASSIST_REQUESTED' and exists (
                        select 1 from pm_collab_assist h where h.item_id=i.id
                          and h.id=json_unquote(json_extract(e.payload,'$.assistId'))
                          and (h.status<>'PENDING' or h.expires_at<=:at)))
                    or (n.event_type='DUE_MISSED' and (i.review_state='PENDING' or i.due_at>e.created_at))
                    or (n.event_type='ARTIFACT_READY' and (i.review_state<>'PENDING' or
                        coalesce(json_unquote(json_extract(e.payload,'$.artifactId')),a.artifact_id)<>i.active_artifact_id))
                    or (n.event_type='ITEM_ASSIGNED' and (a.finished_at is not null or a.id<>i.attempt_id))
                    or (n.event_type='ESCALATED' and i.taken_by is not null))
                """,Map.of("at",cmd.now(),"information",INFORMATION));
            return null;
        });
    }

    private String recipient(Subject who) { return who.delegated()?"agent/"+who.agentId():who.ref(); }

    private String reviewRecipient(Team team,Item i) {
        // 只有巡检成果会生成独立的自动复查轮次。工单和远端成果均走人工入口。
        if (!team.autoReview() || !i.kind().endsWith("INSPECTION")) {
            var lead=Subject.human(team.takeoverUser());
            if (acl.allowed(lead,i.teamId(),i.scope(),"VIEW") && acl.allowed(lead,i.teamId(),i.scope(),"REVIEW")
                    && acl.allowed(lead,i.teamId(),i.scope(),"TAKEOVER")) return lead.ref();
        }
        return "agent/"+i.reviewerAgentId();
    }

    /** 列表、计数及已读共用同一收件人边界。员工令牌只能命中本轮派工或本次复查的成果。 */
    private String notices(Subject who,Attempt run,Map<String,Object> args) {
        if (who.delegated()!=(run!=null)) throw denied();
        var view=acl.visibleSql(who,"VIEW",args);
        args.put("recipient",recipient(who));
        String sql=" from pm_collab_inbox n join pm_collab_item i on n.item_id=i.id"
                +" where n.recipient=:recipient and "+view;
        if (run==null) {
            return sql+" and (n.event_type<>'ARTIFACT_READY' or (exists (select 1 from pm_collab_team r"
                    +" where r.id=i.team_id and r.takeover_user=:actorId) and "
                    +view.replace(":action","'TAKEOVER'")+" and "+view.replace(":action","'REVIEW'")+"))";
        }
        if (!run.agentId().equals(who.agentId())) throw denied();
        args.put("runItem",run.itemId());
        args.put("runId",run.id());
        args.put("artifact",run.artifactId());
        return sql+"""
                 and n.item_id=:runItem and i.status='ACTIVE' and i.closed_at is null
                 and exists (select 1 from pm_collab_outbox e
                    join pm_collab_attempt a on a.id=:runId and a.item_id=i.id and a.agent_id=:actorId
                    where e.id=n.event_id and a.status='RUNNING' and a.finished_at is null and a.due_at>:at
                    and ((n.event_type='ITEM_ASSIGNED' and a.purpose='INSPECTION' and a.id=i.attempt_id
                          and json_unquote(json_extract(e.payload,'$.attemptId'))=a.id)
                      or (n.event_type='ARTIFACT_READY' and a.purpose='REVIEW' and i.review_state='PENDING'
                          and a.artifact_id=i.active_artifact_id and a.artifact_id=:artifact
                          and exists (select 1 from pm_collab_artifact f where f.id=a.artifact_id and f.item_id=i.id
                            and f.attempt_id=json_unquote(json_extract(e.payload,'$.attemptId'))))))
                """;
    }

    public Page<Map<String,Object>> list(Subject who,int page,int size) {
        return list(who,page,size,false,false);
    }

    public Page<Map<String,Object>> list(Subject who,int page,int size,boolean unread,boolean pending) {
        return list(who,null,page,size,unread,pending);
    }

    Page<Map<String,Object>> list(Subject who,Attempt run,int page,int size,boolean unread,boolean pending) {
        cmd.switches.requireEnabled();
        var args = new HashMap<String,Object>();
        String sql=notices(who,run,args);
        if(unread) sql+=" and n.read_at is null";
        if(pending) sql+=" and n.handled_at is null";
        args.put("offset",offset(page,size));
        args.put("size",size);
        long count=db.named.queryForObject("select count(*)"+sql,args,Long.class);
        var rows=db.named.query("select n.*"+sql+" order by greatest(n.created_at,coalesce(n.read_at,n.created_at),coalesce(n.handled_at,n.created_at)) desc,n.id desc limit :size offset :offset",args,db.mapper(Notice.class));
        return new Page<>(rows.stream().map(n->fields("id",n.id,"version",n.version,"itemId",n.itemId,
                "eventType",n.eventType,"information",INFORMATION.contains(n.eventType),
                "readAt",n.readAt,"handledAt",n.handledAt)).toList(),count,page,size);
    }

    public Result read(Subject who,String key,Read in) {
        return read(who,null,key,in);
    }

    Result read(Subject who,Attempt run,String key,Read in) {
        cmd.switches.requireEnabled();
        return cmd.run(who,"READ",key,in,()->{
            var item=db.value("select item_id from pm_collab_inbox where id=? and recipient=?",key,recipient(who));
            if (item==null) throw hidden();
            var target=acl.item(who,item,"VIEW");
            var args=new HashMap<String,Object>();
            args.put("notice",key);
            if (db.named.queryForObject("select count(*)"+notices(who,run,args)+" and n.id=:notice",args,Long.class)!=1)
                throw hidden();
            return target;
        },trace->{
            var row=db.one(Notice.class,"select * from pm_collab_inbox where id=? for update",key);
            version(in.expectedVersion(),row.version);
            changed(db.db.update("update pm_collab_inbox set read_at=coalesce(read_at,?),version=version+1 where id=?",cmd.now(),key));
            return new Result(key,row.version+1,"READ",trace);
        });
    }
}
