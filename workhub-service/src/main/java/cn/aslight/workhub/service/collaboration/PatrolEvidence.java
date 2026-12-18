package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.model.collaboration.Collaboration.*;
import cn.aslight.workhub.dao.collaboration.CollaborationStore;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;
import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

import tools.jackson.databind.JsonNode;
import cn.aslight.workhub.model.agent.AgentRunEntity;

@Service
public class PatrolEvidence {
    @org.springframework.beans.factory.annotation.Autowired
    private QuotaLedger quota;
    private final CollaborationCommands cmd;
    private final CollaborationStore db;
    private final CollaborationAccess acl;

    public PatrolEvidence(CollaborationCommands cmd, CollaborationAccess acl) {
        this.cmd=cmd;
        this.db=cmd.store;
        this.acl=acl;
    }

    public boolean delegated(cn.aslight.workhub.service.agent.AgentToolContext context) {
        if (!cmd.switches.enabled()) return false;
        var a=db.forRun(context.runId());
        if (a==null) return false;
        var i=db.item(a.itemId(),false);
        if (!cmd.switches.dispatch() || i.closed() || a.terminal() || !context.agentId().equals(a.agentId())
                || !context.spec().scopes().equals(List.of(i.scope()))) throw denied();
        if ("REVIEW".equals(a.purpose())) {
            acl.employee(i.teamId(),a.agentId(),i.scope(),"REVIEW");
            acl.employee(i.teamId(),a.agentId(),i.scope(),"VIEW");
            if (!acl.active(i.teamId(),false).autoReview() || !i.reviewerAgentId().equals(a.agentId())
                    || !acl.member(a.agentId(),i.scope()).ownerName().equals(context.requestedBy())) throw denied();
        } else {
            if (!"INSPECTION".equals(a.purpose()) || !a.id().equals(i.attemptId())
                    || !a.requestedBy().equals(context.requestedBy())) throw denied();
            acl.employee(i.teamId(),a.agentId(),i.scope(),"WORK");
            var who=a.viaAgent()==null?Subject.human(a.requestedBy()):new Subject(a.requestedBy(),a.viaAgent(),i.teamId(),i.scope());
            acl.login(who,true);
            if (!acl.allowed(who,i.teamId(),i.scope(),i.dueId()!=null && a.sequenceNo()==1?"MANAGE":
                    "RETURNED".equals(i.reviewState())?"REVIEW":"ASSIGN")) throw denied();
        }
        return true;
    }

    public void validateDispatch(cn.aslight.workhub.model.agent.AgentConversationEntity conversation,
                                 cn.aslight.workhub.model.agent.AgentDefinitionEntity agent,
                                 cn.aslight.workhub.model.agent.AgentScope scope,String user) {
        if (!cmd.switches.enabled() || !cmd.switches.dispatch() || conversation==null
                || !Set.of("COLLAB","SCHEDULE").contains(conversation.source())) throw denied();
        var a=db.attempt(conversation.sourceRef(),true);
        if (a==null || !"QUEUED".equals(a.status()) || !agent.id().equals(a.agentId())
                || !conversation.agentId().equals(a.agentId())) throw denied();
        var i=db.item(a.itemId(),true);
        boolean review="REVIEW".equals(a.purpose());
        if (i.closed() || !scope.equals(i.scope()) || !"ACTIVE".equals(i.status()) ||
                !(review?agent.ownerName():a.requestedBy()).equals(user)) throw denied();
        acl.employee(i.teamId(),agent.id(),scope,review?"REVIEW":"WORK");
        if (review) {
            if (!i.reviewerAgentId().equals(agent.id()) || !a.artifactId().equals(i.activeArtifactId())
                    || !"PENDING".equals(i.reviewState()) || !acl.active(i.teamId(),true).autoReview()) throw denied();
        } else {
            if (!a.id().equals(i.attemptId()) || !"INSPECTION".equals(a.purpose())) throw denied();
            var who=a.viaAgent()==null?Subject.human(user):new Subject(user,a.viaAgent(),i.teamId(),scope);
            acl.authorize(who,i.teamId(),scope,i.dueId()!=null && a.sequenceNo()==1?"MANAGE":
                    "RETURNED".equals(i.reviewState())?"REVIEW":"ASSIGN");
        }
    }

    private Instant parse(String value) {
        try { return Instant.parse(value); }
        catch (DateTimeException e) { return null; }
    }

    /** 成果投影只保留计划中的键、枚举和证据摘要，不复制日志、模型自由文本或附件地址。 */
    public void capture(AgentRunEntity run, JsonNode report) {
        var link = db.forRun(run.id());
        if (link==null) return;
        var i = db.item(link.itemId(),true);
        var a = db.attempt(link.id(),true);
        if (!a.id().equals(i.attemptId()) || !a.agentId().equals(run.agentId()) || a.terminal()) throw conflict("执行已失效");
        var scope = report.path("scope");
        boolean valid = a.purpose().equals("INSPECTION") && report.path("reportType").asText().equals("INSPECTION")
                && scope.path("businessLines").size()==1 && i.lineCode().equals(scope.path("businessLines").path(0).asText())
                && scope.path("environments").size()==1 && i.envCode().equals(scope.path("environments").path(0).asText());
        var checks = new TreeMap<String,String>();
        var required = cmd.strings(i.checksJson());
        var from = parse(scope.path("window").path("from").asText(""));
        var to = parse(scope.path("window").path("to").asText(""));
        var evidenced=new HashSet<String>();
        for (var e:report.path("evidence")) {
            if ("CHECK".equals(e.path("targetType").asText()) && !e.path("source").asText("").isBlank()
                    && !e.path("result").asText("").isBlank()) evidenced.add(e.path("targetKey").asText());
        }
        if (valid) for (var check : report.path("checks")) {
            String key = check.path("key").asText();
            var outcome = check.path("outcome").asText();
            if (required.contains(key) && evidenced.contains(key) && Set.of("PASS","FAIL").contains(outcome)) checks.put(key,outcome);
        }
        var gaps = PatrolPolicy.gaps(required,checks.keySet(),instant(i.windowFrom()),instant(i.windowTo()),from,to);
        var snapshot = valid ? cmd.encode(fields("checks",checks,"from",from,"to",to,"evidenceHash",
                hash(cmd.encode(report.path("evidence"))),"findingCount",report.path("findings").size())) : "{}";
        if (valid) facts(i,run,report);
        String artifact = id();
        long v = 1+db.count("select count(*) from pm_collab_artifact where item_id=?",i.id());
        db.db.update("""
            insert into pm_collab_artifact(id,item_id,attempt_id,version_no,previous_id,purpose,author_agent_id,
            source_ref,content_hash,snapshot,gaps_json,state,created_at) values(?,?,?,?,?,?,?,?,?,?,?,?,?)
            """,artifact,i.id(),a.id(),v,i.activeArtifactId(),a.purpose(),a.agentId(),run.id(),hash(snapshot),snapshot,
                cmd.encode(gaps),valid?"PENDING":"QUARANTINED",cmd.now());
        changed(db.db.update("update pm_collab_attempt set artifact_id=? where id=?",artifact,a.id()));
    }

    /** 已映射轮次不可回落到全报告通知。仅经核验的独立发生事实可生成处置意图。 */
    public boolean finish(AgentRunEntity run) {
        var link = db.forRun(run.id());
        if (link==null) return false;
        return cmd.transaction(()->{
            var i = db.item(link.itemId(),true);
            var a = db.attempt(link.id(),true);
            if (a.terminal()) return true;
            boolean review="REVIEW".equals(a.purpose());
            if (!review && !a.id().equals(i.attemptId())) return true;
            var art = db.artifact(a.artifactId());
            boolean valid = !i.closed() && "ACTIVE".equals(i.status()) && acl.granted(i.teamId(),"AGENT",a.agentId(),i.scope(),"WORK");
            String status = switch (run.status()) {
                case "CANCELLED" -> "CANCELED";
                case "WAITING_INPUT","WAITING_RESOURCE" -> "FAILED";
                case "COMPLETED" -> review ? (db.count("select count(*) from pm_collab_review where artifact_id=?",a.artifactId())>0?"SUCCEEDED":"MISSING_RESULT") : !valid?"QUARANTINED":art==null?"MISSING_RESULT":"PENDING".equals(art.state())?"SUCCEEDED":"QUARANTINED";
                case "FAILED","CANCELED","REJECTED" -> run.status();
                default -> null;
            };
            if (status==null) return true;
            var now = cmd.now();
            changed(db.db.update("update pm_collab_attempt set status=?,finished_at=?,updated_at=? where id=?",status,now,now,a.id()));
            if (quota!=null && db.count("select count(*) from pm_collab_ledger where attempt_id=? and entry_type='RESERVE'",a.id())>0) {
                boolean started = a.startedAt()!=null;
                Long seconds = started && run.elapsedMillis()<=0 ? null : Long.valueOf(started ? Math.ceilDiv(run.elapsedMillis(),1000L) : 0);
                quota.settle(a.id(),started,seconds,null);
            }
            boolean delivered = status.equals("SUCCEEDED");
            if (review) {
                if (!i.closed() && !delivered && "PENDING".equals(i.reviewState()) && Objects.equals(i.activeArtifactId(),a.artifactId()))
                    failReview(i,a);
                cmd.audit(id(),i.teamId(),i.id(),"agent/"+a.agentId(),"REVIEW_RUN",a.id(),i.version(),status);
                return true;
            }
            if (art!=null) changed(db.db.update("update pm_collab_artifact set state=?,delivered_at=? where id=?",
                    delivered?"READY":"QUARANTINED",delivered?now:null,art.id()));
            db.db.update("update pm_collab_effect set state=?,updated_at=? where run_id=? and state='CANDIDATE'",
                    delivered?"PENDING":"VOID",now,run.id());
            if (i.closed()) return true;
            boolean canceled = "CANCEL_PENDING".equals(i.status()) && "CANCELED".equals(status);
            String state = canceled?"CANCELED":delivered?"ACTIVE":"ESCALATED";
            changed(db.db.update("""
                update pm_collab_item set version=version+1,status=?,review_state=?,active_artifact_id=?,
                first_delivered_at=coalesce(first_delivered_at,?),closed_at=?,updated_at=? where id=?
                """,state,delivered?"PENDING":i.reviewState(),delivered?art.id():i.activeArtifactId(),
                    delivered?now:null,canceled?now:null,now,i.id()));
            var trace = id();
            cmd.publish(delivered?"ARTIFACT_READY":canceled?"ATTEMPT_CHANGED":"ESCALATED",db.item(i.id(),false),
                    "agent/"+a.agentId(),trace,delivered?Map.of("attemptId",a.id(),"artifactId",art.id(),"status",status)
                            :Map.of("attemptId",a.id(),"status",status),a.id());
            if (delivered && db.team(i.teamId(),false).autoReview()) {
                db.db.update("""
                    insert into pm_collab_attempt(id,item_id,sequence_no,purpose,agent_id,requested_by,status,
                    reason,due_at,artifact_id,created_at,updated_at)
                    values(?,?,?,'REVIEW',?,?,'QUEUED','授权复查',?,?,?,?)
                    """,id(),i.id(),a.sequenceNo()+1,i.reviewerAgentId(),db.team(i.teamId(),false).createdBy(),
                        now.plusMinutes(5),art.id(),now,now);
            }
            cmd.audit(trace,i.teamId(),i.id(),"agent/"+a.agentId(),"FINISH",a.id(),i.version()+1,status);
            return true;
        });
    }

    void failReview(Item i,Attempt a) {
        if (!"ACTIVE".equals(i.status()) || !Objects.equals(i.activeArtifactId(),a.artifactId())
                || !"PENDING".equals(i.reviewState())) return;
        changed(db.db.update("update pm_collab_item set status='ESCALATED',version=version+1,updated_at=? where id=?",cmd.now(),i.id()));
        cmd.publish("ESCALATED",db.item(i.id(),false),"scheduler",id(),Map.of("status","REVIEW_FAILED"),a.id());
    }

    public void guard(String agent,String conversation) {
        var ids = conversation==null ? db.db.queryForList("""
                select distinct i.id from pm_collab_item i left join pm_collab_attempt a on i.id=a.item_id
                where i.assignee_agent_id=? or i.reviewer_agent_id=? or a.agent_id=?
                """,String.class,agent,agent,agent)
                : db.db.queryForList("select item_id from pm_collab_run_link where conversation_id=?",String.class,conversation);
        for (var key : ids) {
            var item = db.item(key,true);
            if (!item.closed() || item.holdEvidence()
                    || db.count("select count(*) from pm_collab_attempt where item_id=? and finished_at is null",key)>0) throw conflict("尚有未结协作或证据冻结");
            for (var art : db.list(Artifact.class,"select * from pm_collab_artifact where item_id=?",key))
                if (!"PURGED".equals(art.state()) && (art.snapshot()==null || !"READY".equals(art.state()) || !hash(art.snapshot()).equals(art.contentHash())))
                    throw conflict("协作快照未核实");
        }
    }

    public void receipt(String run,String key,String channel,String outcome,Long ticket) {
        if (db.forRun(run)==null) return;
        db.db.update("""
            insert into pm_collab_disposition(run_id,finding_key,channel,outcome,ticket_id,recorded_at)
            values(?,?,?,?,?,?) on duplicate key update recorded_at=recorded_at
            """,run,key,channel,outcome,ticket,cmd.now());
    }

    void purge(int days) {
        if (days<=0 || !cmd.switches.enabled()) return;
        cmd.transaction(()->{
            for (var i:db.list(Item.class,"""
                select * from pm_collab_item i where i.closed_at<=? and hold_evidence=false
                and exists(select 1 from pm_collab_artifact a where a.item_id=i.id and a.state='READY')
                and not exists(select 1 from pm_collab_attempt a where a.item_id=i.id and a.finished_at is null)
                order by i.closed_at limit 100 for update skip locked
                """,cmd.now().minusDays(days))) {
                for (var a:db.list(Artifact.class,"select * from pm_collab_artifact where item_id=? and state='READY'",i.id())) {
                    if (a.snapshot()==null || !hash(a.snapshot()).equals(a.contentHash())) continue;
                    changed(db.db.update("update pm_collab_artifact set snapshot=null,state='PURGED',purged_at=? where id=?",cmd.now(),a.id()));
                    cmd.audit(id(),i.teamId(),i.id(),"scheduler","PURGE",a.id(),a.versionNo(),"PURGED");
                }
            }
            return null;
        });
    }

    private record Fact(String id, String occurrenceHash, boolean verified) {}

    private void facts(Item item, AgentRunEntity run, JsonNode report) {
        for (var f : report.path("findings")) {
            String key = text(f.path("key").asText(),128);
            String signature = f.path("signature").asText("");
            var observations = new TreeSet<String>();
            for (var e : report.path("evidence")) {
                if (!"FINDING".equals(e.path("targetType").asText()) || !key.equals(e.path("targetKey").asText())) continue;
                String source = e.path("source").asText("");
                String locator = e.path("locator").asText("");
                if (!source.isBlank() && !locator.isBlank()) observations.add(hash(cmd.encode(List.of(source,locator))));
            }
            if (observations.size()!=1) {
                cmd.publish("ESCALATED",item,"system",id(),Map.of("status","UNRESOLVED_FACT"),run.id()+":"+key);
                continue;
            }
            String signatureHash = hash(cmd.encode(List.of(item.lineCode(),item.envCode(),f.path("domain").asText(),signature)));
            String occurrence = hash(cmd.encode(List.of(signatureHash,observations.first())));
            var origin = db.one(Fact.class,"""
                select id,occurrence_hash,verified from pm_collab_finding_link where occurrence_hash=?
                order by verified desc,created_at limit 1
                """,occurrence);
            boolean verified = "VERIFIED".equals(f.path("verificationStatus").asText());
            String relation = origin==null?"NEW":verified&&!origin.verified()?"PROMOTED":"REFERENCE";
            db.db.update("""
                insert into pm_collab_finding_link(id,item_id,run_id,finding_key,origin_id,relation_type,
                occurrence_hash,signature_hash,evidence_hash,verified,created_at) values(?,?,?,?,?,?,?,?,?,?,?)
                """,id(),item.id(),run.id(),key,origin==null?null:origin.id(),relation,occurrence,signatureHash,
                    hash(cmd.encode(report.path("evidence"))),verified,cmd.now());
            if (!verified || "RESOLVED".equals(f.path("disposition").asText())) continue;
            var config = cmd.json.readValue(run.configurationJson(),cn.aslight.workhub.model.agent.AgentConfiguration.class);
            var severity = List.of("P0","P1","P2");
            for (var channel : PatrolPolicy.effects(true,true,
                    cn.aslight.workhub.service.agent.AgentReportContract.ticketable(f),!signature.isBlank(),false,
                    severity.indexOf(f.path("severity").asText()),severity.indexOf(config.alertLevel()))) {
                db.db.update("""
                    insert into pm_collab_effect(occurrence_hash,channel,threshold_code,run_id,finding_key,state,created_at,updated_at)
                    values(?,?,?,?,?,'CANDIDATE',?,?) on duplicate key update
                    run_id=if(state='VOID',values(run_id),run_id),finding_key=if(state='VOID',values(finding_key),finding_key),
                    state=if(state='VOID','CANDIDATE',state)
                    """,occurrence,channel,"FIRST",run.id(),key,cmd.now(),cmd.now());
            }
        }
    }

    public boolean permits(String run,String key,String channel) {
        if (db.forRun(run)==null) return true;
        return db.count("""
            select count(*) from pm_collab_effect e join pm_collab_artifact a on a.source_ref=e.run_id
            where e.run_id=? and e.finding_key=? and e.channel=? and e.state='PENDING' and a.state='READY'
            """,run,key,channel)>0;
    }

}
