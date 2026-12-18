package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.model.collaboration.Collaboration.*;
import cn.aslight.workhub.dao.collaboration.CollaborationStore;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;
import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import org.springframework.scheduling.support.CronExpression;

@Service
public class PatrolPlans {
    private final CollaborationCommands cmd;
    private final CollaborationStore db;
    private final CollaborationAccess acl;
    private final PatrolItems items;

    public PatrolPlans(CollaborationCommands cmd, CollaborationAccess acl, PatrolItems items) {
        this.cmd=cmd;
        this.db=cmd.store;
        this.acl=acl;
        this.items=items;
    }

    private String fingerprint(AgentDefinitionEntity agent) {
        return hash(cmd.encode(Arrays.asList(agent.cronExpression(),agent.zoneId(),agent.scheduleInstruction(),agent.misfirePolicy())));
    }

    public List<Map<String,Object>> list(Subject who) {
        return list(who,PortalWindow.all());
    }

    public List<Map<String,Object>> list(Subject who,PortalWindow window) {
        var args = new HashMap<String,Object>();
        String sql = "select i.* from pm_collab_plan i where "+acl.visibleSql(who,"VIEW",args)+" order by i.updated_at desc,i.id desc";
        return window.rows(db,sql,args,db.mapper(Plan.class)).stream().map(p->fields("id",p.id(),"version",p.version(),
                "teamId",p.teamId(),"agentId",p.agentId(),"scope",p.scope(),"zoneId",p.zoneId(),"enabled",p.enabled(),
                "requiredChecks",cmd.strings(p.checksJson()),"nextTrigger",p.nextTrigger(),"deadlineMinutes",p.deadlineMinutes(),"scheduleVersion",p.scheduleVersion(),"initialFrom",instant(p.initialFrom()))).toList();
    }

    public Map<String,Object> preview(Subject who,String id) {
        var p=db.plan(id,false);
        if(p==null) throw hidden();
        acl.authorize(who,p.teamId(),p.scope(),"MANAGE");
        return StopImpact.read(cmd,acl,who,p.teamId(),id,p.version());
    }

    public Result save(Subject who,String key,PlanInput in) {
        return save(who,key,in,null);
    }

    public Result save(Subject who,String key,PlanInput in,String impactKey) {
        return cmd.run(who,"SAVE_PLAN",key==null?in.teamId():key,in,()->{
            var target = acl.authorize(who,in.teamId(),in.scope(),"MANAGE");
            if (key!=null) {
                var plan = db.plan(key,true);
                if (plan==null || !plan.teamId().equals(in.teamId()) || !plan.scope().equals(in.scope())
                        || !plan.agentId().equals(in.agentId())) throw hidden();
            }
            return target;
        },trace->{
            var id = key==null?id():key;
            var old = db.plan(id,true);
            long v = old==null?1:old.version()+1;
            if (old!=null) version(in.expectedVersion(),old.version());
            else require(in.expectedVersion()==null,"新计划不能指定版本");
            var now = cmd.now();
            if(old!=null && !in.enabled() && impactKey!=null) StopImpact.check(preview(who,id),impactKey);
            if (old!=null) {
                db.db.update("""
                    update pm_collab_item set status='CANCELED',closed_at=?,updated_at=?,version=version+1
                    where status='PLANNED' and due_id in
                    (select id from pm_collab_due where plan_id=? and state='PLANNED' and trigger_at>?)
                    """,now,now,id,now);
                db.db.update("update pm_collab_due set state='REPLACED' where plan_id=? and trigger_at>? and state='PLANNED'",id,now);
            }
            if (old!=null && !in.enabled()) {
                changed(db.db.update("update pm_collab_plan set enabled=false,active_agent=null,version=?,updated_at=? where id=?",v,now,id));
            } else {
                var agent = acl.member(in.agentId(),in.scope());
                acl.employee(in.teamId(),in.agentId(),in.scope(),"WORK");
                version(in.scheduleVersion(),agent.scheduleVersion());
                require(agent.scheduleEnabled() && agent.nextRunAt()!=null && agent.nextRunAt().isAfter(now)
                        && agent.zoneId().equals(in.zoneId()) && utc(in.initialFrom()).isBefore(agent.nextRunAt()),"请核对原定时与首次窗口");
                require(ZoneId.getAvailableZoneIds().contains(in.zoneId()),"时区不正确");
                var args = new Object[]{in.enabled()?in.agentId():null,cmd.encode(checks(in.requiredChecks())),in.zoneId(),
                        agent.cronExpression(),in.deadlineMinutes(),utc(in.initialFrom()),agent.nextRunAt(),agent.scheduleVersion(),
                        fingerprint(agent),in.enabled(),v,now,id};
                if (old==null) {
                    var all = new ArrayList<>(Arrays.asList(args));
                    all.addAll(List.of(in.teamId(),in.agentId(),in.scope().businessLineCode(),in.scope().environmentCode(),who.user()));
                    db.db.update("""
                        insert into pm_collab_plan(active_agent,checks_json,zone_id,cron_expr,deadline_minutes,initial_from,
                        next_trigger,schedule_version,schedule_hash,enabled,version,updated_at,id,team_id,agent_id,line_code,env_code,created_by)
                        values(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                        """,all.toArray());
                } else changed(db.db.update("""
                    update pm_collab_plan set active_agent=?,checks_json=?,zone_id=?,cron_expr=?,deadline_minutes=?,initial_from=?,
                    next_trigger=?,schedule_version=?,schedule_hash=?,enabled=?,version=?,updated_at=? where id=?
                    """,args));
            }
            var plan = db.plan(id,true);
            db.db.update("insert into pm_collab_plan_revision(plan_id,version,snapshot,created_by,created_at) values(?,?,?,?,?)",
                    id,v,cmd.encode(plan),who.user(),now);
            if (plan.enabled()) expand(plan,now.plusDays(1));
            return new Result(id,v,plan.enabled()?"ENABLED":"DISABLED",trace);
        });
    }

    private void expand(Plan p,LocalDateTime through) {
        var cron = CronExpression.parse(p.cronExpr());
        var zone = ZoneId.of(p.zoneId());
        var team = acl.active(p.teamId(),true);
        var trigger = p.nextTrigger();
        var previous = p.initialFrom();
        int count = 0;
        while (!trigger.isAfter(through) && count++<100) {
            var key = id();
            db.db.update("""
                insert into pm_collab_due(id,plan_id,revision,line_code,env_code,trigger_at,window_from,state,created_at)
                values(?,?,?,?,?,?,?,'PLANNED',?)
                """,key,p.id(),p.version(),p.lineCode(),p.envCode(),trigger,previous,cmd.now());
            var request = new NewItem(key,null,p.teamId(),"SCHEDULED_INSPECTION",p.scope(),
                    new Window(instant(previous),instant(trigger)),p.agentId(),team.leaderAgentId(),"定时巡检",
                    cmd.strings(p.checksJson()),"NORMAL",instant(trigger.plusMinutes(p.deadlineMinutes())));
            items.insert(Subject.human(p.createdBy()),request,key,null,id());
            previous = trigger;
            trigger = utc(Objects.requireNonNull(cron.next(instant(trigger).atZone(zone))).toInstant());
        }
        if (count>0) changed(db.db.update("update pm_collab_plan set next_trigger=?,initial_from=? where id=?",
                trigger,previous,p.id()));
    }

    /** 唯一入口为原调度认领事务。这里只登记意图，不启动外部调用。 */
    public boolean claim(AgentDefinitionEntity agent, boolean skip, LocalDateTime now) {
        if (!cmd.switches.enabled() || !cmd.switches.dispatch()) return false;
        var p = db.one(Plan.class,"select * from pm_collab_plan where active_agent=?",agent.id());
        if (p==null) return false;
        acl.active(p.teamId(),true);
        p = db.plan(p.id(),true);
        if (!p.enabled()) return false;
        if (!p.scheduleHash().equals(fingerprint(agent))) throw conflict("原定时变更，需修订巡检计划");
        expand(p,now);
        if (!db.plan(p.id(),false).nextTrigger().isAfter(now)) throw conflict("待补窗口超过批次上限");
        var rows = db.list(Item.class,"""
            select i.* from pm_collab_item i join pm_collab_due d on i.due_id=d.id
            where d.plan_id=? and d.trigger_at<=?
              and (d.state='PLANNED' or (d.state='CANCELED' and d.trigger_at>=? and d.revision=?))
            order by d.trigger_at,d.revision for update
            """,p.id(),now,agent.nextRunAt(),p.version());
        if (rows.isEmpty()) throw conflict("未找到应交窗口");
        // 取消的到期点仍由原调度消费。最后一窗已取消时，不得改派前一窗或回落到旧入口。
        var latest=rows.getLast();
        boolean runnable=!skip && !latest.closed() && "PLANNED".equals(latest.status());
        for (var row : rows) {
            if (row.closed() || !"PLANNED".equals(row.status())) {
                db.db.update("update pm_collab_due set state=? where id=? and state='PLANNED'",
                        row.closed()?"CANCELED":"MISSED",row.dueId());
                continue;
            }
            boolean dispatch = runnable && row.id().equals(latest.id());
            changed(db.db.update("update pm_collab_due set state=?,merged_into=? where id=?",
                    dispatch?"CLAIMED":"MISSED",!runnable || dispatch?null:latest.dueId(),row.dueId()));
            changed(db.db.update("update pm_collab_item set version=version+1,updated_at=? where id=?",now,row.id()));
            if (dispatch) items.queue(db.item(row.id(),true),Subject.human(p.createdBy()),agent.id(),row.dueAt(),"定时认领",id());
        }
        return true;
    }

    public void reconcile() {
        if (!cmd.switches.enabled()) return;
        var now = cmd.now();
        for (var p : db.list(Plan.class,"select * from pm_collab_plan where enabled=true and next_trigger<=? order by next_trigger limit 100",now.plusDays(1))) {
            try { cmd.transaction(()->{
                acl.active(p.teamId(),true);
                var current = db.plan(p.id(),true);
                if (current.enabled()) expand(current,now.plusDays(1));
                return null;
            }); } catch (Rejected ex) {
                cmd.audit(id(),p.teamId(),null,"scheduler","RECONCILE",p.id(),p.version(),"BLOCKED");
            }
        }
        for (var item : db.list(Item.class,"""
            select * from pm_collab_item i where closed_at is null and review_state<>'PENDING' and due_at<=?
            and not exists (select 1 from pm_collab_outbox o where o.item_id=i.id and o.event_type='DUE_MISSED'
            and o.created_at>=i.due_at) order by due_at,id limit 100
            """,now)) cmd.publish("DUE_MISSED",item,"scheduler",id(),Map.of("status",item.status()),item.dueAt().toString());
    }
}
