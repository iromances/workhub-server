package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.model.collaboration.Collaboration.*;
import cn.aslight.workhub.dao.collaboration.CollaborationStore;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;
import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

@Service
public class TeamHandoff {
    private final CollaborationCommands cmd;
    private final CollaborationStore db;
    private final CollaborationAccess acl;

    public TeamHandoff(CollaborationCommands cmd, CollaborationAccess acl) {
        this.cmd = cmd;
        this.db = cmd.store;
        this.acl = acl;
    }

    public record Request(String requestKey,Long expectedVersion,String teamId,String summary,Instant expiresAt,List<String> requirements) implements Command {
        public Request(String requestKey,Long expectedVersion,String teamId,String summary,Instant expiresAt) {
            this(requestKey,expectedVersion,teamId,summary,expiresAt,List.of());
        }
    }
    private record Assist(String id,String itemId,String teamId,String summary,LocalDateTime expiresAt,String status,
                          long version,String requirementsJson,Long sourceRevision,Long targetRevision,Long policyVersion,
                          String createdBy) {}
    @org.springframework.beans.factory.annotation.Autowired
    PatrolItems items;

    public Result request(Subject who,String parent,Request in) {
        if (!cmd.switches.assistance()) throw unavailable("协助未启用");
        return cmd.run(who,"ASSIST",parent,in,()->{
            var row=db.item(parent,false);
            if(row==null) throw hidden();
            for(var key:new TreeSet<>(List.of(row.teamId(),in.teamId()))) acl.active(key,true);
            if (!acl.allowed(who,in.teamId(),row.scope(),"ASSIST")) throw denied();
            return acl.item(who,parent,"ASSIST");
        },trace->{
            var i=db.item(parent,true);
            version(in.expectedVersion(),i.version());
            if(i.closed() || !utc(in.expiresAt()).isAfter(cmd.now())) throw conflict("事项关闭或申请过期");
            int depth=0;
            for (var p=i;p!=null;p=p.parentId()==null?null:db.item(p.parentId(),false))
                if (++depth>3 || p.teamId().equals(in.teamId())) throw conflict("协助形成环路或超过三层");
            var requirements=in.requirements()==null || in.requirements().isEmpty()?List.<String>of():checks(in.requirements());
            require(requirements.stream().allMatch(k->k.matches("[A-Za-z0-9_./-]{1,128}")),"仓库或用例键无效");
            var governance=new Governance(cmd,acl);
            var source=db.team(i.teamId(),false);
            var target=db.team(in.teamId(),false);
            if (!cmd.switches.governance()) governance.requirePilot(target.id());
            var pending=governance.gate(who,i,"ASSIST",in.teamId(),
                    List.of(text(in.summary(),500),in.expiresAt(),requirements,target.version(),source.version()),1);
            if (pending!=null) return pending;
            String key=id();
            db.db.update("""
                insert into pm_collab_assist(id,item_id,team_id,line_code,env_code,summary,expires_at,status,version,
                    created_by,created_at,requirements_json,source_revision,target_revision,policy_version)
                values(?,?,?,?,?,?,?,'PENDING',1,?,?,?,?,?,?)
                """,key,parent,in.teamId(),i.lineCode(),i.envCode(),text(in.summary(),500),utc(in.expiresAt()),who.ref(),
                    cmd.now(),cmd.encode(requirements),source.version(),target.version(),governance.assistPolicyVersion(i));
            changed(db.db.update("update pm_collab_item set version=version+1,updated_at=? where id=?",cmd.now(),parent));
            cmd.publish("ASSIST_REQUESTED",db.item(parent,false),who.ref(),trace,Map.of("assistId",key),key);
            return new Result(key,1,"PENDING",trace);
        });
    }

    public List<Map<String,Object>> pending(Subject who) {
        return pending(who,PortalWindow.all());
    }

    public List<Map<String,Object>> pending(Subject who,PortalWindow window) {
        if (!cmd.switches.assistance()) throw unavailable("协助未启用");
        var params=new HashMap<String,Object>();
        return window.rows(db,"select i.* from pm_collab_assist i where i.status='PENDING' and i.expires_at>:at and "+
                acl.visibleSql(who,"ASSIST",params)+" order by i.created_at desc,i.id desc",params,db.mapper(Assist.class))
                .stream().map(a->fields("id",a.id,"teamId",a.teamId,"version",a.version,"summary",a.summary,"requirements",a.requirementsJson==null?List.of():cmd.strings(a.requirementsJson),"expiresAt",instant(a.expiresAt))).toList();
    }

    public Result decide(Subject who,String key,Action in) {
        if (!cmd.switches.assistance()) throw unavailable("协助未启用");
        return cmd.run(who,"ASSIST_DECISION",key,in,()->{
            var a=db.one(Assist.class,"select * from pm_collab_assist where id=?",key);
            if (a==null) throw hidden();
            var i=db.item(a.itemId,false);
            for (var team:new TreeSet<>(List.of(i.teamId(),a.teamId))) acl.active(team,true);
            return acl.authorize(who,a.teamId,i.scope(),"ASSIST");
        },trace->{
            var a=db.one(Assist.class,"select * from pm_collab_assist where id=? for update",key);
            var i=db.item(a.itemId,true);
            version(in.expectedVersion(),a.version);
            if (i.closed() || !"PENDING".equals(a.status) || !a.expiresAt.isAfter(cmd.now())) throw conflict("申请已失效");
            var decision=text(in.decision(),16);
            String child=null;
            if (decision.equals("ACCEPT")) {
                var team=acl.active(a.teamId,true);
                // 成员授权可早于团队到期，接单前还须复核原申请人的两端授权。
                if (a.createdBy==null || !a.createdBy.startsWith("user/")) throw denied();
                var applicant=Subject.human(a.createdBy.substring("user/".length()));
                acl.login(applicant,true);
                if (!acl.allowed(applicant,i.teamId(),i.scope(),"VIEW")
                        || !acl.allowed(applicant,i.teamId(),i.scope(),"ASSIST")
                        || !acl.allowed(applicant,team.id(),i.scope(),"ASSIST")) throw denied();
                var governance=new Governance(cmd,acl);
                if (!cmd.switches.governance()) governance.requirePilot(team.id());
                long currentPolicy=governance.assistPolicyVersion(i);
                if (!Objects.equals(a.policyVersion,currentPolicy)
                        || !Objects.equals(a.sourceRevision,acl.active(i.teamId(),true).version())
                        || !Objects.equals(a.targetRevision,team.version()))
                    throw conflict("协助授权已变化，请拒绝旧申请并重新发起");
                var kind=switch(team.kind()) {
                    case "DEVELOPMENT" -> "DEV_REVIEW";
                    case "TEST" -> "TEST_CHECK";
                    default -> "SPECIAL_INSPECTION";
                };
                require(utc(in.dueAt()).isAfter(cmd.now()),"截止时间无效");
                var input=new NewItem(in.requestKey(),null,a.teamId,kind,i.scope(),new Window(instant(i.windowFrom()),instant(i.windowTo())),
                        text(in.assigneeAgentId(),64),team.leaderAgentId(),a.summary,a.requirementsJson==null || cmd.strings(a.requirementsJson).isEmpty()?List.of(kind):cmd.strings(a.requirementsJson),"NORMAL",in.dueAt());
                child=items.insert(who,input,null,i.id(),trace).id();
            } else require(decision.equals("DECLINE"),"决定无效");
            changed(db.db.update("update pm_collab_assist set status=?,version=version+1,reason=?,child_id=? where id=?",
                    decision,text(in.reason(),1000),child,key));
            cmd.publish("ASSIST_DECIDED",i,who.ref(),trace,Map.of("assistId",key,"status",decision),key);
            return new Result(key,a.version+1,decision,trace);
        });
    }

    private record Binding(String itemId,String ticketId,String phase,String baselineDigest,LocalDateTime expiredAt) {}

    /** 同一事项只能给原基线补证。每轮报告另存独立成果，不覆盖第一次交接证明。 */
    void bind(String item,String ticket,String phase,String baseline,Object proof) {
        cmd.transaction(()->{
            var row=db.item(item,true);
            require(ticket.matches("[1-9][0-9]{0,31}") && baseline.matches("[0-9a-f]{64}"),"版本格式无效");
            boolean dev=phase.equals("TICKET_DEV");
            require(dev?row.kind().equals("DEV_REVIEW"):row.kind().equals("TEST_CHECK") &&
                    Set.of("TICKET_ACCEPT","TICKET_VERIFY").contains(phase),"用途不符");
            var existing=db.one(Binding.class,"select * from pm_collab_handoff where item_id=? for update",item);
            if (existing!=null) {
                if (existing.expiredAt()!=null || !ticket.equals(existing.ticketId())
                        || !phase.equals(existing.phase()) || !baseline.equals(existing.baselineDigest()))
                    throw conflict("原交付已失效或基线变化，请新建关联事项");
                return null;
            }
            if (db.count("""
                    select count(*) from pm_collab_handoff where ticket_id=? and phase=? and baseline_digest=?
                    """,ticket,phase,baseline)>0) throw conflict("该交付版本已有事项，请在原事项补证");
            var current=db.value("select baseline_digest from pm_collab_handoff where ticket_id=? and phase='TICKET_DEV' and expired_at is null for update",ticket);
            if (dev && !baseline.equals(current))
                db.db.update("update pm_collab_handoff set expired_at=? where ticket_id=? and expired_at is null",cmd.now(),ticket);
            if (!dev && !baseline.equals(current)) throw conflict("基线已失效");
            db.db.update("""
                insert into pm_collab_handoff(id,item_id,ticket_id,phase,baseline_digest,proof,created_at)
                values(?,?,?,?,?,?,?)
                """,id(),item,ticket,phase,baseline,cmd.encode(proof),cmd.now());
            return null;
        });
    }
}
