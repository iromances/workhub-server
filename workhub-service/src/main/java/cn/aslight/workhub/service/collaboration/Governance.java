package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.model.collaboration.Collaboration.*;
import cn.aslight.workhub.dao.collaboration.CollaborationStore;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;
import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

@Service
public class Governance {
    private final CollaborationCommands cmd;
    private final CollaborationStore db;
    private final CollaborationAccess acl;

    public Governance(CollaborationCommands cmd, CollaborationAccess acl) {
        this.cmd = cmd;
        this.db = cmd.store;
        this.acl = acl;
    }

    private record Policy(long version,int levels,LocalDateTime validUntil) {}
    private record Approval(String id,String itemId,String teamId,long itemVersion,long policyVersion,String actionCode,
                            String frozenHash,LocalDateTime expiresAt,String status,int levels,long version,String createdBy) {}
    public record Decision(String requestKey,Long expectedVersion,String decision,String reason,String frozenHash) implements Command {}

    private Policy policy(Item i,String action) {
        if (!cmd.switches.governance() || !cmd.switches.enabled()) throw denied();
        var p=db.one(Policy.class,"""
            select * from pm_collab_policy where team_id=? and line_code=? and env_code=? and action_code=?
            order by version desc limit 1 for update
            """,i.teamId(),i.lineCode(),i.envCode(),action);
        if(p==null || p.levels<0 || p.levels>2 || !p.validUntil.isAfter(cmd.now())) throw denied();
        return p;
    }

    private String freeze(Item i,Policy p,String action,String target,String payloadHash) {
        return hash(cmd.encode(Arrays.asList(i.id(),i.version(),i.activeArtifactId(),i.scope(),p.version,
                action,text(target,128),text(payloadHash,64))));
    }

    public Result propose(Subject who,String item,String action,String target,String payloadHash) {
        if (who.delegated() || !Set.of("REMOTE","ASSIST","ASSIGN").contains(action)) throw denied();
        return cmd.transaction(()->{
            acl.item(who,item,action);
            var i=db.item(item,true);
            if(i.closed()) throw conflict("事项已结束");
            var p=policy(i,action);
            String digest=freeze(i,p,action,target,payloadHash);
            String key=id();
            var expires=Collections.min(List.of(cmd.now().plusHours(24),p.validUntil,db.team(i.teamId(),true).validUntil(),
                    db.one(Expiry.class,"""
                        select valid_until from pm_collab_grant_scope where team_id=? and subject_type='USER'
                        and subject_id=? and action_code=? and line_code=? and env_code=? and revoked_at is null
                        order by revision desc limit 1
                        """,i.teamId(),who.user(),action,i.lineCode(),i.envCode()).validUntil));
            String status=p.levels==0?"APPROVED":"PENDING";
            db.db.update("""
                insert into pm_collab_approval(id,team_id,item_id,item_version,policy_version,action_code,
                frozen_hash,expires_at,status,levels,version,created_by,created_at) values(?,?,?,?,?,?,?,?,?,?,1,?,?)
                """,key,i.teamId(),item,i.version(),p.version,action,digest,expires,status,p.levels,who.user(),cmd.now());
            String trace=id();
            cmd.audit(trace,i.teamId(),item,who.ref(),"PROPOSE",key,1,status);
            return new Result(key,1,status,trace);
        });
    }

    /** 仅从未配置治理的独立试点可沿用原授权。停用开关不能抹去历史策略或额度。调用方已锁定团队。 */
    void requirePilot(String team) {
        if (cmd.switches.governance() || db.count("""
                select exists(select 1 from pm_collab_policy where team_id=?)
                    or exists(select 1 from pm_collab_quota where team_id=?)
                    or exists(select 1 from pm_collab_change where team_id=?)
                    or exists(select 1 from pm_collab_team where id=? and parent_id is not null)
                """,team,team,team,team)!=0) throw denied();
    }

    long assistPolicyVersion(Item item) {
        if (!cmd.switches.governance()) {
            requirePilot(item.teamId());
            return 0;
        }
        var current=policy(item,"ASSIST");
        if (current.levels<1) throw denied();
        return current.version;
    }

    /** 调用方已锁定事项且正在执行幂等命令。等待审批时不创建业务意图。 */
    Result gate(Subject who,Item item,String action,String target,Object data,int minimum) {
        if (!cmd.switches.governance()) {
            requirePilot(item.teamId());
            return null;
        }
        if (who.delegated()) throw denied();
        var p=policy(item,action);
        if (p.levels<minimum) throw denied();
        String payload=hash(cmd.encode(data));
        String digest=freeze(item,p,action,target,payload);
        var approved=db.one(Approval.class,"""
                select * from pm_collab_approval where item_id=? and item_version=? and action_code=?
                and frozen_hash=? for update
                """,item.id(),item.version(),action,digest);
        if (approved==null) {
            var created=propose(who,item.id(),action,target,payload);
            var input=(List<?>)data;
            String before=switch(action) {
                case "ASSIGN" -> "执行人 "+item.assigneeAgentId();
                case "ASSIST" -> "原团队独立办理";
                default -> "本地保留待核验材料";
            };
            String after=switch(action) {
                case "ASSIGN" -> "改派给 "+target+"，截止 "+input.get(2)+" UTC";
                case "ASSIST" -> "邀请 "+db.team(target,false).name()+"，授权至 "+input.get(1);
                default -> "向受信连接申请材料完整性核对，连接版本 "+input.get(5);
            };
            String reason=switch(action) {
                case "ASSIGN" -> input.get(1).toString();
                case "ASSIST" -> input.getFirst().toString();
                default -> "核对合成证据的检查项覆盖情况";
            };
            db.db.update("update pm_collab_approval set before_text=?,after_text=?,request_reason=? where id=?",
                    before,after,reason,created.id());
            return new Result(created.id(),created.version(),created.status(),created.traceId(),null,null,created.id());
        }
        if (!approved.createdBy.equals(who.user())) throw denied();
        if ("PENDING".equals(approved.status)) {
            current(approved.id);
            return new Result(approved.id,approved.version,"PENDING",id(),null,null,approved.id);
        }
        consume(approved.id,target,payload);
        return null;
    }

    public record Rule(String requestKey,Long expectedVersion,String teamId,
                       cn.aslight.workhub.model.agent.AgentScope scope,String action,int levels,Instant validUntil) implements Command {}

    public List<Map<String,Object>> policies(Subject who) {
        return policies(who,PortalWindow.all());
    }

    public List<Map<String,Object>> policies(Subject who,PortalWindow window) {
        if(!cmd.switches.governance() || who.delegated()) throw denied();
        var args=new HashMap<String,Object>();
        return window.rows(db,"""
                select i.team_id,i.line_code,i.env_code,i.action_code,i.version,i.levels,i.valid_until
                from pm_collab_policy i where not exists(select 1 from pm_collab_policy p
                where p.team_id=i.team_id and p.line_code=i.line_code and p.env_code=i.env_code
                and p.action_code=i.action_code and p.version>i.version) and
                """+acl.visibleSql(who,"GOVERN",args)+" order by i.created_at desc,i.team_id desc,i.line_code desc,i.env_code desc,i.action_code desc",args);
    }

    public OrganizationChanges changes() { return new OrganizationChanges(cmd,acl); }

    public Map<String,Object> approval(Subject who,String key) {
        if(who.delegated() || !cmd.switches.governance()) throw denied();
        var a=db.one(Approval.class,"select * from pm_collab_approval where id=?",key);
        if(a==null) throw hidden();
        var i=acl.visible(who,a.itemId,false);
        if(!acl.allowed(who,i.teamId(),i.scope(),"APPROVE")) throw hidden();
        var data=db.db.queryForMap("select before_text beforeText,after_text afterText,request_reason reason from pm_collab_approval where id=?",key);
        data.putAll(fields("id",a.id,"itemId",a.itemId,"action",a.actionCode,"frozenHash",a.frozenHash,
                "applicant",a.createdBy,"version",a.version,"expiresAt",instant(a.expiresAt),
                "itemVersion",a.itemVersion,"policyVersion",a.policyVersion,"levels",a.levels,"status",a.status,
                "steps",db.db.queryForList("select step_no,actor,decision,reason from pm_collab_approval_step where approval_id=? order by step_no",key)));
        return data;
    }

    public Result publish(Subject who,Rule rule) {
        if(!cmd.switches.governance() || who.delegated()) throw denied();
        return cmd.run(who,"POLICY",rule.teamId,rule,()->acl.authorize(who,rule.teamId,rule.scope,"GOVERN"),trace->{
            var min=switch(text(rule.action,32)) {
                case "ASSIST","ASSIGN" -> 1;
                case "REMOTE" -> 2;
                default -> throw denied();
            };
            require((rule.levels==-1 || rule.levels>=min && rule.levels<=2) && utc(rule.validUntil).isAfter(cmd.now()),
                    "策略不得低于最低审批级别，禁止项用 -1");
            long prior=db.count("""
                select coalesce(max(version),0) from pm_collab_policy where team_id=? and line_code=? and env_code=? and action_code=?
                """,rule.teamId,rule.scope.businessLineCode(),rule.scope.environmentCode(),rule.action);
            version(rule.expectedVersion,prior);
            db.db.update("insert into pm_collab_policy values(?,?,?,?,?,?,?,?,?)",rule.teamId,prior+1,rule.action,
                    rule.scope.businessLineCode(),rule.scope.environmentCode(),rule.levels,utc(rule.validUntil),who.user(),cmd.now());
            return new Result(rule.teamId,prior+1,"PUBLISHED",trace);
        });
    }

    private record Expiry(LocalDateTime validUntil) {}

    private Approval current(String id) {
        var a=db.one(Approval.class,"select * from pm_collab_approval where id=? for update",id);
        if(a==null) throw hidden();
        var i=db.item(a.itemId,true);
        if(i.closed() || i.version()!=a.itemVersion || !a.expiresAt.isAfter(cmd.now())
                || policy(i,a.actionCode).version!=a.policyVersion) throw conflict("审批已失效");
        acl.item(Subject.human(a.createdBy),i.id(),a.actionCode);
        for(String actor:db.db.queryForList("select actor from pm_collab_approval_step where approval_id=?",String.class,id))
            acl.item(Subject.human(actor),i.id(),"APPROVE");
        var second=db.value("select actor from pm_collab_approval_step where approval_id=? and step_no=2",id);
        if(second!=null) acl.item(Subject.human(second),i.id(),"GOVERN");
        return a;
    }

    public Result decide(Subject who,String key,Decision in) {
        if(who.delegated() || !cmd.switches.governance()) throw denied();
        return cmd.run(who,"APPROVE",key,in,()->{
            var item=db.value("select item_id from pm_collab_approval where id=?",key);
            if(item==null) throw hidden();
            return acl.item(who,item,"APPROVE");
        },trace->{
            var a=current(key);
            version(in.expectedVersion(),a.version);
            if(a.levels==2 && a.version==2) acl.item(who,a.itemId,"GOVERN");
            if (!a.status.equals("PENDING") || !a.frozenHash.equals(in.frozenHash)) throw conflict("审批状态或摘要变化");
            if (who.user().equals(a.createdBy) || db.count("select count(*) from pm_collab_approval_step where approval_id=? and actor=?",key,who.user())>0)
                throw denied();
            require(Set.of("APPROVE","REJECT").contains(text(in.decision,16)),"决定不合法");
            db.db.update("insert into pm_collab_approval_step values(?,?,?,?,?,?)",key,a.version,who.user(),in.decision,text(in.reason,1000),cmd.now());
            String status=in.decision.equals("REJECT")?"REJECTED":a.version==a.levels?"APPROVED":"PENDING";
            changed(db.db.update("update pm_collab_approval set status=?,version=version+1 where id=? and version=?",status,key,a.version));
            cmd.publish("APPROVAL_DECIDED",db.item(a.itemId,false),who.ref(),trace,Map.of("approvalId",key,"status",status),trace);
            return new Result(key,a.version+1,status,trace);
        });
    }

    void consume(String key,String target,String payloadHash) {
        cmd.transaction(()->{
            String item=db.value("select item_id from pm_collab_approval where id=?",key);
            if(item==null) throw hidden();
            var row=db.item(item,false);
            acl.active(row.teamId(),true);
            var i=db.item(item,true);
            var a=current(key);
            if(!a.status.equals("APPROVED") || !a.frozenHash.equals(freeze(i,policy(i,a.actionCode),a.actionCode,target,payloadHash)))
                throw conflict("动作与批准内容不符或已消费");
            changed(db.db.update("update pm_collab_approval set status='CONSUMED',version=version+1 where id=? and status='APPROVED'",key));
            cmd.publish("APPROVED_INTENT",i,"system",id(),Map.of("approvalId",key,"digest",a.frozenHash),key);
            return null;
        });
    }

    public List<Map<String,Object>> approvals(Subject who) {
        return approvals(who,PortalWindow.all());
    }

    public List<Map<String,Object>> approvals(Subject who,PortalWindow window) {
        if(who.delegated() || !cmd.switches.governance()) throw denied();
        var params=new HashMap<String,Object>();
        var view=acl.visibleSql(who,"VIEW",params).replace(":action","'VIEW'");
        var govern=acl.visibleSql(who,"GOVERN",params).replace(":action","'GOVERN'");
        var rows=window.rows(db,"""
                select a.id,a.item_id itemId,a.action_code action,a.version,a.levels,a.status,a.expires_at expiresAt,
                    a.frozen_hash frozenHash,a.created_by applicant,t.name team,a.before_text beforeText,
                    a.after_text afterText,a.request_reason reason,
                    (a.expires_at>:at and a.item_version=i.version and i.closed_at is null and
                    a.policy_version=(select max(p.version) from pm_collab_policy p where p.team_id=i.team_id
                        and p.line_code=i.line_code and p.env_code=i.env_code and p.action_code=a.action_code)
                    and exists(select 1 from pm_collab_policy p where p.team_id=i.team_id and p.line_code=i.line_code
                        and p.env_code=i.env_code and p.action_code=a.action_code and p.version=a.policy_version and p.valid_until>:at))
                    currentVersion,if(a.version=1 or (%s),1,0) levelAllowed
                from pm_collab_approval a join pm_collab_item i on i.id=a.item_id
                join pm_collab_team t on t.id=a.team_id where
                """.formatted(govern)+view+" and "+acl.visibleSql(who,"APPROVE",params)+" order by a.updated_at desc,a.id desc",params);
        if(rows.isEmpty()) return rows;
        var steps=new HashMap<Object,List<Map<String,Object>>>();
        params.put("ids",rows.stream().map(r->r.get("id")).toList());
        // 审批步骤是当前页的嵌入历史，不能再次分页或覆盖外层总数。
        for(var step:db.named.queryForList("""
                select approval_id,step_no,actor,decision,reason from pm_collab_approval_step
                where approval_id in (:ids) order by approval_id,step_no
                """,params)) steps.computeIfAbsent(step.remove("approval_id"),k->new ArrayList<>()).add(step);
        for(var row:rows) {
            var history=steps.getOrDefault(row.get("id"),List.of());
            row.put("steps",history);
            row.put("canDecide","PENDING".equals(row.get("status")) && !who.user().equals(row.get("applicant"))
                    && "1".equals(String.valueOf(row.get("currentVersion"))) && "1".equals(String.valueOf(row.get("levelAllowed")))
                    && history.stream().noneMatch(step->who.user().equals(step.get("actor"))));
        }
        return rows;
    }
}
