package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.model.collaboration.Collaboration.*;
import cn.aslight.workhub.dao.collaboration.CollaborationStore;
import org.springframework.stereotype.Service;
import java.time.*;
import java.util.*;
import static cn.aslight.workhub.service.collaboration.CollaborationRules.*;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketMapper;
import cn.aslight.workhub.model.agent.AgentRunSpec;
import cn.aslight.workhub.service.agent.AgentDeliveryVerificationService;
import cn.aslight.workhub.service.agent.AgentReportService;
import cn.aslight.workhub.service.collaboration.TicketEvidence.*;
import tools.jackson.databind.JsonNode;

/** 只接收既有工单启动并已成功的轮次。独立绑定，不代替测试验收或上线动作。 */
@Service
public class TicketBridge {
    private final CollaborationCommands cmd;
    private final CollaborationAccess acl;
    private final TeamHandoff handoff;
    private final AgentMapper agents;
    private final IterationTicketMapper tickets;
    private final AgentReportService reports;
    private final AgentDeliveryVerificationService declarations;

    public TicketBridge(CollaborationCommands cmd,CollaborationAccess acl,TeamHandoff handoff,AgentMapper agents,
                        IterationTicketMapper tickets,AgentReportService reports,AgentDeliveryVerificationService declarations) {
        this.cmd=cmd;
        this.acl=acl;
        this.handoff=handoff;
        this.agents=agents;
        this.tickets=tickets;
        this.reports=reports;
        this.declarations=declarations;
    }

    public record Link(String requestKey,Long expectedVersion,String runId,String ticketId,
                       Map<String,Delivery> expectedRepositories,String baselineDigest,String releaseVersion,
                       Set<String> requiredCases) implements Command {}

    public Result link(Subject who,String key,Link in) {
        if (who.delegated() || !cmd.switches.assistance()) throw denied();
        var db=cmd.store;
        return cmd.run(who,"TICKET_LINK",key,in,()->{
            acl.login(who,true).require("demand:ticket:view");
            return acl.item(who,key,"ASSIGN");
        },trace->{
            var i=db.item(key,true);
            version(in.expectedVersion(),i.version());
            var a=db.attempt(i.attemptId(),true);
            if (i.closed() || !"ACTIVE".equals(i.status()) || a==null || !"QUEUED".equals(a.status())) throw conflict("当前事项不可关联");
            require(text(in.ticketId,19).matches("[1-9][0-9]*"),"工单编号无效");
            var ticket=tickets.lockById(Long.valueOf(in.ticketId));
            var run=agents.findRun(text(in.runId,64));
            if(ticket==null || run==null || !i.lineCode().equals(ticket.getBusinessLineCode())
                    || !a.agentId().equals(run.agentId()) || !"COMPLETED".equals(run.status())) throw hidden();
            if (db.forRun(run.id())!=null) throw conflict("此执行轮次已关联，补证需要新的执行轮次");
            acl.employee(i.teamId(),run.agentId(),i.scope(),"WORK");
            if (!cmd.json.readValue(run.specificationJson(),AgentRunSpec.class).scopes().equals(List.of(i.scope()))) throw denied();
            var conversation=agents.findConversation(run.conversationId());
            if(conversation==null || !in.ticketId.equals(conversation.sourceRef())) throw hidden();
            var phase=conversation.source();
            String expectedConversation=switch(phase) {
                case "TICKET_DEV" -> ticket.getDevConversationId();
                case "TICKET_ACCEPT" -> ticket.getAcceptanceConversationId();
                case "TICKET_VERIFY" -> ticket.getReleaseCheckConversationId();
                default -> throw denied();
            };
            if(!conversation.id().equals(expectedConversation)) throw denied();
            var report=reports.read(run.id());
            require(report!=null && report.path("evidence").size()>0,"缺少正式报告与证据");
            var reportHash=hash(cmd.encode(report));
            String digest;
            Object proof;
            var checks=new TreeMap<String,String>();
            for(var r:report.path("checks")) {
                String checkKey=text(r.path("key").asText(),128);
                if (!checkKey.matches("[A-Za-z0-9_.-]+")) throw invalid("请使用不含敏感数据的用例键");
                checks.put(checkKey,r.path("outcome").asText());
            }
            require(!checks.isEmpty(),"报告缺少检查项");
            var frozen=Set.copyOf(cmd.strings(i.checksJson()));
            require(!frozen.isEmpty() && !frozen.contains(i.kind()),"须在协助申请时指定仓库或用例");
            if (phase.equals("TICKET_DEV")) {
                require(i.kind().equals("DEV_REVIEW") && "CODE_REVIEW".equals(report.path("reportType").asText())
                        && in.expectedRepositories!=null && frozen.equals(in.expectedRepositories.keySet()),"缺少研发审查或预期交付");
                var actual=declarations.finalDeclarations(run.id()).values().stream().map(this::delivery).toList();
                digest=TicketEvidence.baseline(in.ticketId,in.expectedRepositories,actual,reportHash);
                require(actual.stream().anyMatch(d->d.sha().equals(ticket.getCommitSha()) && d.mr().equals(ticket.getMrUrl()) && d.branch().equals(ticket.getBranchName())),
                        "工单与核验交付不一致");
                proof=actual;
            } else {
                require(i.kind().equals("TEST_CHECK") && "GENERAL".equals(report.path("reportType").asText())
                        && frozen.equals(in.requiredCases),"缺少测试核查报告或必检用例");
                boolean post=phase.equals("TICKET_VERIFY");
                if(post && ticket.getReleasedAt()==null) throw conflict("未确认上线");
                String env=post?ticket.getEnvironmentCode():ticket.getTestEnvCode();
                digest=text(in.baselineDigest,64);
                String accepted=db.value("""
                    select h.proof from pm_collab_handoff h join pm_collab_item d on d.id=h.item_id
                    where h.ticket_id=? and h.baseline_digest=? and h.expired_at is null and h.phase='TICKET_DEV'
                    and d.status='ACCEPTED' and d.line_code=? for update
                    """,in.ticketId,digest,i.lineCode());
                if(accepted==null || Arrays.stream(cmd.json.readValue(accepted,Delivery[].class))
                        .noneMatch(d->d.sha().equals(ticket.getCommitSha()) && d.mr().equals(ticket.getMrUrl())
                            && d.branch().equals(ticket.getBranchName()))) throw conflict("原工单版本已变化或研发未验收");
                var covered=new HashSet<String>();
                for(var e:report.path("evidence"))
                    if ("CHECK".equals(e.path("targetType").asText()) && !e.path("result").asText("").isBlank())
                        covered.add(e.path("targetKey").asText());
                require(covered.containsAll(frozen),"缺少用例证据");
                var cases=checks.entrySet().stream().map(c->new Case(c.getKey(),c.getValue(),reportHash)).toList();
                var check=new Check(in.ticketId,phase,digest,i.envCode(),cases,List.of(hash(cmd.encode(report.path("limitations")))),in.releaseVersion);
                require(env!=null && TicketEvidence.check(check,in.ticketId,digest,env,frozen,post?ticket.isAutoReleaseCheckEnabled():ticket.isAutoAcceptanceEnabled(),true,ticket.getReleaseVersion()),
                        "测试用例、环境或版本不匹配");
                proof=check;
            }
            handoff.bind(key,in.ticketId,phase,digest,proof);
            var previous=db.artifact(i.activeArtifactId());
            if (i.activeArtifactId()!=null && (previous==null || !key.equals(previous.itemId())))
                throw conflict("缺少原成果，不能覆盖交付版本");
            int nextVersion=previous==null?1:previous.versionNo()+1;
            String artifact=id();
            String snapshot=cmd.encode(fields("ticketId",in.ticketId,"phase",phase,"baselineDigest",digest,"checks",checks,
                    "proofHash",hash(cmd.encode(proof)),"reportHash",reportHash,"findingCount",report.path("findings").size()));
            var now=cmd.now();
            db.db.update("insert into pm_collab_run_link values(?,?,?,?,?,?)",run.id(),a.id(),key,conversation.id(),a.purpose(),now);
            db.db.update("""
                insert into pm_collab_artifact(id,item_id,attempt_id,version_no,previous_id,purpose,author_agent_id,source_ref,
                content_hash,snapshot,gaps_json,state,created_at,delivered_at) values(?,?,?,?,?,?,?,?,?,?,'[]','READY',?,?)
                """,artifact,key,a.id(),nextVersion,i.activeArtifactId(),a.purpose(),run.agentId(),run.id(),hash(snapshot),snapshot,now,now);
            changed(db.db.update("""
                update pm_collab_attempt set status='SUCCEEDED',artifact_id=?,started_at=?,finished_at=?,updated_at=? where id=?
                """,artifact,run.createdAt(),now,now,a.id()));
            changed(db.db.update("""
                update pm_collab_item set review_state='PENDING',active_artifact_id=?,first_delivered_at=coalesce(first_delivered_at,?),version=version+1,updated_at=? where id=?
                """,artifact,now,now,key));
            cmd.publish("ARTIFACT_READY",db.item(key,false),who.ref(),trace,Map.of("artifactId",artifact),artifact);
            return new Result(key,i.version()+1,"ACTIVE",trace,"PENDING",a.id(),null);
        });
    }

    private Delivery delivery(JsonNode d) {
        String sha=d.path("declaredCommit").asText();
        return new Delivery(d.path("projectPath").asText(),d.path("branch").asText(),sha,d.path("mrUrl").asText(),
                "VERIFIED".equals(d.path("status").asText()) && sha.equals(d.path("headCommit").asText()));
    }
}
