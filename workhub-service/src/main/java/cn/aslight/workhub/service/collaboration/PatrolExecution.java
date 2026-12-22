package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.model.collaboration.Collaboration.*;
import cn.aslight.workhub.dao.collaboration.CollaborationStore;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;
import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.service.agent.AgentConversationService;
import cn.aslight.workhub.service.agent.AgentReportService;
import tools.jackson.databind.JsonNode;
import org.slf4j.LoggerFactory;

/** 原调度循环消费受管意图。员工锁先于团队和事项锁。运行前与交付前重新核验。 */
@Service
public class PatrolExecution {
    @org.springframework.beans.factory.annotation.Autowired
    private cn.aslight.workhub.service.ops.grading.PatrolGradingSettings grading;

    @org.springframework.beans.factory.annotation.Autowired
    private CollaborationInbox inbox;
    @org.springframework.beans.factory.annotation.Autowired
    CollaborationTools tools;
    @org.springframework.beans.factory.annotation.Autowired
    private PatrolQueries queries;
    @org.springframework.beans.factory.annotation.Value("${workhub.collaboration.retention-days:0}")
    private int retentionDays;
    private static final org.slf4j.Logger log = LoggerFactory.getLogger(PatrolExecution.class);
    private final CollaborationCommands cmd;
    private final CollaborationStore db;
    private final CollaborationAccess acl;
    private final AgentMapper agents;
    private final AgentConversationService turns;
    private final AgentReportService reports;
    private final PatrolPlans plans;
    private final PatrolEvidence evidence;

    public PatrolExecution(CollaborationCommands cmd,CollaborationAccess acl,AgentMapper agents,
                           AgentConversationService turns,AgentReportService reports,PatrolPlans plans,PatrolEvidence evidence) {
        this.cmd=cmd;
        this.db=cmd.store;
        this.acl=acl;
        this.agents=agents;
        this.turns=turns;
        this.reports=reports;
        this.plans=plans;
        this.evidence=evidence;
    }

    public void tick() {
        if (!cmd.switches.enabled()) return;
        try { plans.reconcile(); }
        catch (RuntimeException ex) { log.warn("巡检应交核对失败 {}",ex.getClass().getSimpleName()); }
        try { queries.reconcileDigests(); }
        catch (RuntimeException ex) { log.warn("截止汇总待重试 {}",ex.getClass().getSimpleName()); }
        try { evidence.purge(retentionDays); }
        catch (RuntimeException ex) { log.warn("过期成果待核对 {}",ex.getClass().getSimpleName()); }
        try { inbox.drain(); }
        catch (RuntimeException ex) { log.warn("巡检应交核对失败 {}",ex.getClass().getSimpleName()); }
        for (var id : db.db.queryForList("""
                select l.run_id from pm_collab_run_link l join pm_collab_attempt a on a.id=l.attempt_id
                join pm_agent_run r on r.id=l.run_id where a.finished_at is null
                and r.status in ('COMPLETED','FAILED','CANCELED','CANCELLED','WAITING_INPUT','WAITING_RESOURCE','REJECTED') order by a.updated_at limit 100
                """,String.class)) {
            try { evidence.finish(agents.findRun(id)); }
            catch (RuntimeException ex) { log.warn("协作回执待核对 {}",id); }
        }
        if (!cmd.switches.dispatch()) return;
        for (var a : dispatchQueue()) {
            try { cmd.transaction(()->{ enqueue(a); return null; }); }
            catch (RuntimeException ex) {
                log.warn("协作入队待人工核对 {} {}",a.id(),ex.getClass().getSimpleName());
                cmd.transaction(()->{
                    var i=db.item(a.itemId(),true);
                    if (db.db.update("""
                        update pm_collab_attempt set status='REJECTED',finished_at=?,updated_at=? where id=? and status='QUEUED'
                        """,cmd.now(),cmd.now(),a.id())==1) {
                        if (i.closed()) return null;
                        if ("REVIEW".equals(a.purpose())) {
                            evidence.failReview(i,a);
                            return null;
                        }
                        db.db.update("update pm_collab_item set status='ESCALATED',version=version+1,updated_at=? where id=?",cmd.now(),i.id());
                        cmd.publish("ESCALATED",db.item(i.id(),false),"scheduler",id(),Map.of("status","REJECTED"),a.id());
                    }
                    return null;
                });
            }
        }
    }

    /** 仅对待派工的专项使用优先级，复查与定时任务按普通优先级参与原有顺序。 */
    List<Attempt> dispatchQueue() {
        return db.list(Attempt.class,"""
                select a.* from pm_collab_attempt a join pm_collab_item i on i.id=a.item_id
                where a.status='QUEUED' and a.purpose in ('INSPECTION','REVIEW')
                order by case when a.purpose='INSPECTION' and i.kind='SPECIAL_INSPECTION'
                    then case i.priority when 'HIGH' then 0 when 'LOW' then 2 else 1 end
                    else 1 end, a.created_at,a.id limit 100
                """);
    }

    private Item verify(Attempt a) {
        if (!cmd.switches.dispatch() || !cmd.switches.enabled()) throw denied();
        var row = db.item(a.itemId(),false);
        acl.active(row.teamId(),true);
        var i = db.item(row.id(),true);
        if (i.closed()) throw denied();
        if ("REVIEW".equals(a.purpose())) {
            if (!"ACTIVE".equals(i.status()) || !"PENDING".equals(i.reviewState())
                    || !a.agentId().equals(i.reviewerAgentId()) || !a.artifactId().equals(i.activeArtifactId())
                    || !db.team(i.teamId(),false).autoReview() || !a.dueAt().isAfter(cmd.now())) throw denied();
            acl.employee(i.teamId(),a.agentId(),i.scope(),"REVIEW");
            acl.employee(i.teamId(),a.agentId(),i.scope(),"VIEW");
            return i;
        }
        if (!"ACTIVE".equals(i.status()) || !a.id().equals(i.attemptId()) || !"INSPECTION".equals(a.purpose())) throw denied();
        acl.employee(i.teamId(),a.agentId(),i.scope(),"WORK");
        var who = a.viaAgent()==null?Subject.human(a.requestedBy()):new Subject(a.requestedBy(),a.viaAgent(),i.teamId(),i.scope());
        String action = i.dueId()!=null && a.sequenceNo()==1?"MANAGE":a.sequenceNo()==1?"ASSIGN":
                i.reviewState().equals("RETURNED")?"REVIEW":"ASSIGN";
        acl.authorize(who,i.teamId(),i.scope(),action);
        return i;
    }

    /** 包内可见供单测直接调用：范围判定之后才会真正起轮次，测试在此之前的分支不需要数据库。 */
    void enqueue(Attempt candidate) {
        var agent = agents.lockAgent(candidate.agentId());
        var a = db.attempt(candidate.id(),false);
        if (!"QUEUED".equals(a.status())) return;
        var i = verify(a);
        if (!"QUEUED".equals(db.attempt(a.id(),true).status())) return;
        var config = cmd.json.readValue(agent.configurationJson(),AgentConfiguration.class);
        // REQ-33693caf：未限定范围（空列表）的员工不限范围，与 CollaborationAccess.member 及其余链路的 allowsScope 同口径。
        if (!config.allowsScope(i.scope())) throw denied();
        // REQ-09dc7a9d v1.1：团队额度已删除，治理开启时派发不再预留额度；治理关闭时仍只放行从未受管的独立试点。
        if (!cmd.switches.governance()) new Governance(cmd,acl).requirePilot(i.teamId());
        boolean scheduled = !"REVIEW".equals(a.purpose()) && i.dueId()!=null && a.sequenceNo()==1;
        var objective = cmd.encode(fields("scope",i.scope(),"from",i.windowFrom(),"to",i.windowTo(),
                "requiredChecks",cmd.strings(i.checksJson()),"objective",scheduled?agent.scheduleInstruction():i.objective(),
                "reason",a.reason(),"purpose",a.purpose()));
        boolean review = "REVIEW".equals(a.purpose());
        if (review) {
            var art=db.artifact(a.artifactId());
            if (!"READY".equals(art.state()) || !hash(art.snapshot()).equals(art.contentHash())) throw denied();
            objective=cmd.encode(fields("purpose","REVIEW","scope",i.scope(),"requiredChecks",cmd.strings(i.checksJson()),
                    "snapshot",cmd.json.readTree(art.snapshot()),"gaps",cmd.strings(art.gapsJson()),"returns",i.returnsCount()));
        }
        var turn = turns.startPatrolTurn(agent.id(),scheduled?"SCHEDULE":"COLLAB",a.id(),
                review?"协作复查":"协作巡检",text(objective,12000),review?agent.ownerName():a.requestedBy(),i.scope());
        var binding = cmd.json.readValue(turn.run().providerBindingJson(),AgentProviderBinding.class);
        if (!"API".equals(binding.channelType())) throw denied();
        db.db.update("""
            insert into pm_collab_run_link(run_id,attempt_id,item_id,conversation_id,purpose,created_at)
            values(?,?,?,?,?,?)
            """,turn.run().id(),a.id(),i.id(),turn.conversationId(),a.purpose(),cmd.now());
        changed(db.db.update("update pm_collab_attempt set status='ENQUEUED',updated_at=? where id=?",cmd.now(),a.id()));
    }

    public boolean start(AgentRunEntity run) {
        var a = db.forRun(run.id());
        if (a==null) return false;
        return cmd.transaction(()->{
            var i = verify(a);
            if (!cmd.switches.governance()) new Governance(cmd,acl).requirePilot(i.teamId());
            if (!cmd.json.readValue(run.specificationJson(),AgentRunSpec.class).scopes().equals(List.of(i.scope()))) throw denied();
            changed(db.db.update("""
                update pm_collab_attempt set status='RUNNING',started_at=?,updated_at=? where id=? and status='ENQUEUED'
                """,cmd.now(),cmd.now(),a.id()));
            return true;
        });
    }

    public String prompt(AgentRunEntity run,String objective) {
        if ("REVIEW".equals(db.forRun(run.id()).purpose()))
            return "仅根据以下授权摘要复查必检项、窗口和矛盾。缺证不得通过，无法判断转人工。"
                    +"只返回 JSON，decision 为 ACCEPT、RETURN 或 ESCALATE，reason 为理由，missingEvidence 为缺项字符串数组。\n"+objective;
        if (grading != null && grading.useV3(cmd.json.readValue(run.specificationJson(), AgentRunSpec.class).scopes())) {
            return "仅核对所给单一范围与窗口。缺证不得编造。只返回完整的 report-v3 JSON，每项 risk 须引用本项证据。\n"
                    + cn.aslight.workhub.service.agent.AgentReportContract.SCHEMA_V3 + "\n" + objective;
        }
        return "仅核对所给单一范围与窗口，缺少事实时标为 NOT_VERIFIED，不得编造。只返回 report-v2 JSON。\n"
                +cn.aslight.workhub.service.agent.AgentReportContract.SCHEMA+"\n"+objective;
    }

    public void submit(AgentRunEntity run,String owner,String output) {
        cmd.transaction(()->{
            var current = agents.lockRun(run.id());
            if (!"RUNNING".equals(current.status()) || !owner.equals(current.ownerToken()) || current.cancelRequested()
                    || current.leaseUntil()==null || !current.leaseUntil().isAfter(cmd.now())) throw denied();
            var attempt=db.forRun(run.id());
            var item=verify(attempt);
            if ("REVIEW".equals(attempt.purpose())) {
                var art=db.artifact(attempt.artifactId());
                var proposal=cmd.json.readTree(text(output,12000));
                var decision=proposal.path("decision").asText("");
                var missing=proposal.path("missingEvidence");
                var action=new Action(attempt.id(),item.version(),proposal.path("reason").asText(""),null,
                        instant(cmd.now().plusHours(1)),art.id(),art.versionNo(),decision,
                        missing.isArray()?cmd.strings(missing.toString()):List.of());
                var args=com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode()
                        .put("id",item.id()).put("command",cmd.encode(action));
                tools.call(current.toolToken(),"review_collaboration_artifact",args);
                return null;
            }
            JsonNode result = cn.aslight.workhub.service.agent.AgentReportContract.extract(output);
            reports.save(current,result,id());
            return null;
        });
    }
}
