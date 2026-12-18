package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.model.collaboration.Collaboration.*;
import cn.aslight.workhub.dao.collaboration.CollaborationStore;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;
import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

@Service
public class PatrolItems {
    private final CollaborationCommands cmd;
    private final CollaborationStore db;
    private final CollaborationAccess acl;

    public PatrolItems(CollaborationCommands cmd, CollaborationAccess acl) {
        this.cmd = cmd;
        this.db = cmd.store;
        this.acl = acl;
    }

    public Result create(Subject who, NewItem input) {
        return cmd.run(who,"ASSIGN",input.teamId(),input,
                () -> acl.authorize(who,input.teamId(),input.scope(),"ASSIGN"), trace -> {
            require(input.expectedVersion()==null && Set.of("SPECIAL_INSPECTION","REMOTE_CHECK").contains(input.kind()),"仅允许新建专项");
            if ("REMOTE_CHECK".equals(input.kind()) && (!cmd.switches.a2a() || who.delegated()
                    || !acl.allowed(who,input.teamId(),input.scope(),"REMOTE"))) throw denied();
            require(utc(input.dueAt()).isAfter(cmd.now()),"截止时间必须在未来");
            return insert(who,input,null,null,trace);
        });
    }

    Result insert(Subject who, NewItem in, String dueId, String parent, String trace) {
        var team = acl.active(in.teamId(),true);
        require(team.kind().equals("INSPECTION") || parent!=null,"团队用途不符");
        require(team.leaderAgentId().equals(in.reviewerAgentId()),"复查人应为团队负责人");
        require(!in.assigneeAgentId().equals(in.reviewerAgentId()),"不能自审");
        acl.employee(team.id(),in.assigneeAgentId(),in.scope(),"WORK");
        if (dueId==null) acl.employee(team.id(),in.reviewerAgentId(),in.scope(),"REVIEW");
        var from = utc(in.window().from());
        var to = utc(in.window().to());
        var due = utc(in.dueAt());
        require(from.isBefore(to) && !due.isBefore(to),"窗口或截止时间不合法");
        var priority = Objects.requireNonNullElse(in.priority(),"NORMAL");
        require(Set.of("LOW","NORMAL","HIGH").contains(priority),"优先级不合法");
        String key = id();
        var now = cmd.now();
        db.db.update("""
            insert into pm_collab_item(id,team_id,parent_id,due_id,kind,line_code,env_code,window_from,window_to,
            checks_json,objective,priority,assignee_agent_id,reviewer_agent_id,status,review_state,
            original_due_at,due_at,version,created_by,created_at,updated_at)
            values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,'NONE',?,?,1,?,?,?)
            """,key,team.id(),parent,dueId,in.kind(),in.scope().businessLineCode(),in.scope().environmentCode(),
                from,to,cmd.encode(checks(in.requiredChecks())),text(in.objective(),4000),priority,in.assigneeAgentId(),
                in.reviewerAgentId(),dueId==null?"ACTIVE":"PLANNED",due,due,who.user(),now,now);
        var item = db.item(key,true);
        if (dueId==null) queue(item,who,in.assigneeAgentId(),due,"首次派工",trace);
        else cmd.publish("DUE_CREATED",item,who.ref(),trace,Map.of("dueId",dueId),dueId);
        return result(key,trace);
    }

    void queue(Item item, Subject who, String worker, LocalDateTime due, String reason, String trace) {
        if (item.closed() || !Set.of("PLANNED","ACTIVE").contains(item.status())) throw conflict("事项已停止派发");
        var old = db.attempt(item.attemptId(),true);
        if (old!=null && !old.terminal()) throw conflict("上轮未终止，须先核对");
        if (worker.equals(item.reviewerAgentId())) throw denied();
        acl.employee(item.teamId(),worker,item.scope(),"WORK");
        var attempt = id();
        var now = cmd.now();
        String purpose = switch (item.kind()) {
            case "DEV_REVIEW","TEST_CHECK" -> item.kind();
            case "REMOTE_CHECK" -> "REMOTE";
            default -> "INSPECTION";
        };
        db.db.update("""
            insert into pm_collab_attempt(id,item_id,sequence_no,purpose,agent_id,requested_by,via_agent,
            status,reason,due_at,created_at,updated_at) values(?,?,?,?,?,?,?,'QUEUED',?,?,?,?)
            """,attempt,item.id(),1+db.count("select coalesce(max(sequence_no),0) from pm_collab_attempt where item_id=?",item.id()),purpose,worker,who.user(),who.agentId(),reason,due,now,now);
        changed(db.db.update("""
            update pm_collab_item set attempt_id=?,assignee_agent_id=?,due_at=?,status='ACTIVE',updated_at=? where id=?
            """,attempt,worker,due,now,item.id()));
        cmd.publish("ITEM_ASSIGNED",db.item(item.id(),false),who.ref(),trace,Map.of("attemptId",attempt,"agentId",worker),attempt);
    }

    private Result result(String key, String trace) {
        var i = db.item(key,false);
        return new Result(key,i.version(),i.status(),trace,i.reviewState(),i.attemptId(),null);
    }

    public Result hold(Subject who,String key,Action in) {
        return cmd.run(who,"HOLD",key,in,()->{
            acl.admin(who);
            return acl.item(who,key,"MANAGE");
        },trace->{
            var i=db.item(key,true);
            version(in.expectedVersion(),i.version());
            boolean freeze="FREEZE".equals(in.decision());
            require(freeze || "RELEASE".equals(in.decision()),"须指定冻结或解除");
            if (freeze==i.holdEvidence()) throw conflict("冻结状态未变化");
            changed(db.db.update("update pm_collab_item set hold_evidence=?,version=version+1,updated_at=? where id=?",
                    freeze,cmd.now(),key));
            db.db.update("""
                insert into pm_collab_decision_log(id,item_id,artifact_id,decision,reason,actor_ref,created_at)
                values(?,?,?,?,?,?,?)
                """,id(),key,i.activeArtifactId(),in.decision(),text(in.reason(),1000),who.ref(),cmd.now());
            return result(key,trace);
        });
    }

    public Result act(Subject who, String key, String operation, Action input) {
        var permission = switch (operation) {
            case "reviews" -> "REVIEW";
            case "takeover","resolutions" -> "TAKEOVER";
            case "assignments","cancel","escalations" -> "ASSIGN";
            default -> throw invalid("操作无效");
        };
        return cmd.run(who,operation,key,input,() -> acl.item(who,key,permission),trace -> {
            var i = db.item(key,true);
            version(input.expectedVersion(),i.version());
            if (i.closed() || i.status().equals("CANCEL_PENDING")) throw conflict("事项已结束或等待取消");
            String reason = text(input.reason(),1000);
            var now = cmd.now();
            var last = db.attempt(i.attemptId(),true);
            String state = i.status(), review = i.reviewState(), taken = i.takenBy();
            int count = i.returnsCount();
            String nextWorker = null;
            boolean human = permission.equals("TAKEOVER");
            if (human && (who.delegated() || !who.user().equals(db.team(i.teamId(),false).takeoverUser())
                    || !state.equals("ESCALATED"))) throw denied();
            if (operation.equals("resolutions") && !who.user().equals(taken)) throw denied();
            if (!human && state.equals("ESCALATED")) throw conflict("等待人工裁决");
            String action = operation.equals("resolutions") ? text(input.decision(),20) : operation;
            if (operation.equals("resolutions")) require(Set.of("REASSIGN","ACCEPT","RETURN","CANCEL").contains(action),"裁决不合法");
            switch (action) {
                case "takeover" -> {
                    if (taken!=null) throw conflict("已被认领");
                    taken = who.user();
                }
                case "cancel","CANCEL" -> {
                    if (i.dueId()!=null && last==null) {
                        db.db.update("update pm_collab_due set state='CANCELED' where id=? and state='PLANNED'",i.dueId());
                    }
                    if (last!=null && "REMOTE".equals(last.purpose()) && !last.terminal() && !"QUEUED".equals(last.status()))
                        throw conflict("请先从远端取得取消回执");
                    if (last!=null && !last.terminal() && !"QUEUED".equals(last.status())) {
                        db.db.update("""
                            update pm_agent_run r join pm_collab_run_link l on l.run_id=r.id
                            set r.cancel_requested=1,r.status=if(r.owner_token is null and r.external_handle is null,
                            'CANCELLED','CANCELLING'),r.version=r.version+1,r.updated_at=?
                            where l.attempt_id=? and r.status in ('QUEUED','RUNNING','WAITING_RESOURCE')
                            """,now,last.id());
                    }
                    if (last!=null && !last.terminal() && "QUEUED".equals(last.status())) {
                        changed(db.db.update("update pm_collab_attempt set status='CANCELED',finished_at=?,updated_at=? where id=?",now,now,last.id()));
                        state = "CANCELED";
                    } else state = last==null || last.terminal() ? "CANCELED" : "CANCEL_PENDING";
                }
                case "escalations" -> state = "ESCALATED";
                case "assignments","REASSIGN" -> {
                    if(last!=null && !last.terminal()) throw conflict("原执行尚未终止，禁止转派");
                    if (review.equals("PENDING") && !human) throw conflict("请先复查");
                    nextWorker = text(input.assigneeAgentId(),64);
                    var pending=new Governance(cmd,acl).gate(who,i,"ASSIGN",nextWorker,List.of(action,reason,utc(input.dueAt())),1);
                    if (pending!=null) return pending;
                    review = "NONE";
                }
                case "reviews","RETURN","ACCEPT" -> {
                    var art = db.artifact(i.activeArtifactId());
                    if (art==null || !art.id().equals(input.artifactId()) || !Objects.equals(input.artifactVersion(),art.versionNo())
                            || last==null || !last.id().equals(art.attemptId()) || !last.terminal()
                            || !human && !"PENDING".equals(review)) throw conflict("无有效待审版本");
                    if (art.snapshot()==null || !"READY".equals(art.state()) || !hash(art.snapshot()).equals(art.contentHash()))
                        throw conflict("成果校验失败");
                    if (who.delegated() && !i.reviewerAgentId().equals(who.agentId())) throw denied();
                    if (Set.of("DEV_REVIEW","TEST_CHECK").contains(art.purpose()) && db.count(
                            "select count(*) from pm_collab_handoff where item_id=? and expired_at is null for update",key)!=1)
                        throw conflict("交付基线已失效，请重新核对");
                    var author = acl.member(art.authorAgentId(),i.scope());
                    boolean self = art.authorAgentId().equals(who.agentId()) || author.ownerName().equals(who.user());
                    try {
                        review = PatrolPolicy.decide(text(input.decision(),20),count,cmd.strings(art.gapsJson()).isEmpty(),self);
                    } catch (SecurityException e) { throw denied(); }
                    catch (IllegalArgumentException e) { throw invalid(e.getMessage()); }
                    var missing = "RETURN".equals(input.decision()) ? checks(input.missingEvidence()) : List.of();
                    if ("RETURN".equals(input.decision())) {
                        require(utc(input.dueAt()).isAfter(now),"补查期限须在未来");
                        reason = reason + " · " + String.join(", ",checks(input.missingEvidence()));
                    }
                    if (!human) db.db.update("""
                        insert into pm_collab_review(id,item_id,artifact_id,decision,reason,missing_json,actor_ref,created_at)
                        values(?,?,?,?,?,?,?,?)
                        """,id(),key,art.id(),review,reason,cmd.encode(missing),who.ref(),now);
                    if (review.equals("RETURNED")) {
                        count++;
                        nextWorker = i.assigneeAgentId();
                    } else state = review;
                }
                default -> throw invalid("操作无效");
            }
            if (nextWorker!=null) {
                require(utc(input.dueAt()).isAfter(now),"新期限必须在未来");
                state = "ACTIVE";
                taken = null;
            }
            var closed = Set.of("ACCEPTED","CANCELED").contains(state) ? now : null;
            changed(db.db.update("""
                update pm_collab_item set status=?,review_state=?,returns_count=?,taken_by=?,closed_at=?,
                updated_at=?,version=version+1 where id=? and version=?
                """,state,review,count,taken,closed,now,key,i.version()));
            db.db.update("""
                insert into pm_collab_decision_log(id,item_id,artifact_id,decision,reason,actor_ref,created_at)
                values(?,?,?,?,?,?,?)
                """,id(),key,i.activeArtifactId(),action.equals("reviews")?review:action,reason,who.ref(),now);
            if (nextWorker!=null) queue(db.item(key,true),who,nextWorker,utc(input.dueAt()),reason,trace);
            cmd.publish(state.equals("ESCALATED")?"ESCALATED":"REVIEW_DECIDED",db.item(key,false),
                    who.ref(),trace,Map.of("status",state),trace);
            return result(key,trace);
        });
    }
}
