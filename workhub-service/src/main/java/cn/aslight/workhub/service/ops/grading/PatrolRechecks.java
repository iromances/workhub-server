package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.ops.grading.PatrolAssessmentMapper;
import cn.aslight.workhub.dao.ops.grading.PatrolAttemptMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketMapper;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.model.ops.grading.PatrolAssessment;
import cn.aslight.workhub.model.ops.grading.PatrolAttempt;
import cn.aslight.workhub.model.ticket.IterationTicketEntity;
import cn.aslight.workhub.service.agent.AgentReportService;
import cn.aslight.workhub.service.agent.FindingDecision;
import cn.aslight.workhub.service.ops.ClosedLoopSwitches;
import cn.aslight.workhub.service.ticket.TicketRecheckService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import static cn.aslight.workhub.model.ops.grading.PatrolAssessment.Status.*;
import static cn.aslight.workhub.service.ops.grading.PatrolJournal.utc;

/** 复查请求与处置一起入库。起轮次与绑定尝试同一事务，原轮次结束钩子和补偿共用回写。 */
@Service
public class PatrolRechecks {
    private static final Logger log = LoggerFactory.getLogger(PatrolRechecks.class);
    private final PatrolAssessmentMapper store;
    private final PatrolAttemptMapper attempts;
    private final IterationTicketMapper tickets;
    private final TicketRecheckService legacy;
    private final AgentMapper agents;
    private final AgentReportService reports;
    private final PatrolJournal journal;
    private final ClosedLoopSwitches switches;
    private final PatrolGradingSettings settings;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final Clock clock;

    @Autowired
    public PatrolRechecks(PatrolAssessmentMapper store, PatrolAttemptMapper attempts, IterationTicketMapper tickets,
                          @Lazy TicketRecheckService legacy, AgentMapper agents, AgentReportService reports,
                          PatrolJournal journal, ClosedLoopSwitches switches, PatrolGradingSettings settings,
                          PlatformTransactionManager manager, ObjectMapper json) {
        this(store, attempts, tickets, legacy, agents, reports, journal, switches, settings, manager, json, Clock.systemUTC());
    }

    PatrolRechecks(PatrolAssessmentMapper store, PatrolAttemptMapper attempts, IterationTicketMapper tickets,
                   TicketRecheckService legacy, AgentMapper agents, AgentReportService reports, PatrolJournal journal,
                   ClosedLoopSwitches switches, PatrolGradingSettings settings, PlatformTransactionManager manager,
                   ObjectMapper json, Clock clock) {
        this.store = store;
        this.attempts = attempts;
        this.tickets = tickets;
        this.legacy = legacy;
        this.agents = agents;
        this.reports = reports;
        this.journal = journal;
        this.switches = switches;
        this.settings = settings;
        this.tx = new TransactionTemplate(manager);
        this.json = json;
        this.clock = clock;
    }

    public void request(PatrolAssessment a, PatrolAction command, String actor, Instant now) {
        if (!switches.recheck()) throw PatrolException.conflict("复查开关未启用");
        String point = command.text("triggerPoint", 32);
        String version = command.text("fixVersion", 100);
        String target = a.environmentCode;
        if (!Set.of("PENDING_RELEASE", "RELEASED", "DIRECT").contains(point)) {
            throw new IllegalArgumentException("复查触发点不合法");
        }
        var ticket = a.ticketId == null ? null : tickets.lockById(a.ticketId);
        if (!"DIRECT".equals(point) && !matchesDelivery(ticket, point, version)) {
            throw PatrolException.conflict("请核对工单当前状态与交付版本");
        }
        if ("DIRECT".equals(point) && ticket != null && "PENDING_RELEASE".equals(ticket.getStatus())) {
            throw PatrolException.conflict("待上线工单须先在明确的测试环境复查");
        }
        if ("PENDING_RELEASE".equals(point)) {
            target = command.text("testEnvironment", 64);
            if ("PROD".equalsIgnoreCase(target) || !target.equals(ticket.getTestEnvCode())) {
                throw new IllegalArgumentException("请使用工单已明确的测试环境");
            }
        } else if (command.body().has("testEnvironment")) {
            throw new IllegalArgumentException("原环境复查不能指定其他环境");
        }
        a.fixEvidence = command.text("evidence", 1000);
        a.acceptanceCriteria = command.text("acceptanceCriteria", 1000);
        queue(a, point, version, target, actor, now);
    }

    private static boolean matchesDelivery(IterationTicketEntity ticket, String point, String version) {
        return ticket != null && point.equals(ticket.getStatus())
                && version.equals("RELEASED".equals(point) ? ticket.getReleaseVersion() : ticket.getCommitSha());
    }

    public void retry(PatrolAssessment a, String actor, Instant now) {
        var old = a.attemptId == null ? null : attempts.find(a.attemptId);
        if (old == null || !"FAILED".equals(old.status()) || !switches.recheck()) {
            throw PatrolException.conflict("没有可重试的执行失败记录");
        }
        if (!"DIRECT".equals(old.triggerPoint())) {
            var ticket = tickets.lockById(a.ticketId);
            if (!matchesDelivery(ticket, old.triggerPoint(), old.fixVersion())
                    || "PENDING_RELEASE".equals(old.triggerPoint()) && !old.targetEnv().equals(ticket.getTestEnvCode())) {
                throw PatrolException.conflict("复查触发点、交付版本或环境已变化，请重新提交");
            }
        }
        queue(a, old.triggerPoint(), old.fixVersion(), old.targetEnv(), actor, now);
    }

    private void queue(PatrolAssessment a, String point, String version, String target, String actor, Instant now) {
        var last = attempts.latest(a.id, point, version);
        if (last != null && ("QUEUED".equals(last.status()) || "RUNNING".equals(last.status()))) {
            throw PatrolException.conflict("该版本复查仍在执行");
        }
        int number = last == null ? 1 : last.attemptNo() + 1;
        attempts.insert(new PatrolAttempt(null, a.id, a.ticketId, point, version, number, target, null, actor, "QUEUED",
                json.writeValueAsString(a.evidenceRefs), null, utc(now), null));
        a.attemptId = attempts.latest(a.id, point, version).id();
        a.fixVersion = version;
        if (a.owner != null) a.handlers.add(a.owner);
        a.retryable = false;
        a.submittedAt = now;
        a.reviewer = null;
        a.reviewerEvidence = null;
        a.handlingStatus = RECHECKING;
        a.nextUpdateAt = null;
        a.nextAction = "等待第 " + number + " 次复查，目标环境 " + target;
    }

    public boolean closed(long id) {
        return journal.read(store.find(id)).handlingStatus == CLOSED;
    }

    public void transitioned(IterationTicketEntity ticket, String point) {
        if (!switches.recheck() || !settings.live(ticket.getBusinessLineCode(), ticket.getEnvironmentCode())) return;
        tx.executeWithoutResult(txStatus -> {
            var a = journal.read(store.lock(ticket.getAssessmentId()));
            var current = tickets.lockById(ticket.getId());
            if (!a.active() || !Objects.equals(current.getId(), a.ticketId) || !point.equals(current.getStatus())
                    || a.acknowledgedAt == null) return;
            String fix = "RELEASED".equals(point) ? current.getReleaseVersion() : current.getCommitSha();
            String target = "RELEASED".equals(point) ? a.environmentCode : current.getTestEnvCode();
            String key = "transition-recheck:" + current.getId() + ":" + current.getVersion();
            if (store.event(key) != null) return;
            var before = journal.snapshot(a);
            a.updatedAt = clock.instant();
            if (target == null || target.isBlank() || "PENDING_RELEASE".equals(point) && "PROD".equalsIgnoreCase(target)
                    || fix == null || fix.isBlank() || fix.length() > 100) {
                a.nextAction = "请补充版本号或测试环境，重新提交复查";
                journal.save(a, before, PatrolJournal.Entry.system(key, "RECHECK_MISSING", a.nextAction), "RETURN");
                return;
            }
            if (attempts.latest(a.id, point, fix) != null) return;
            a.fixEvidence = "工单 " + current.getTicketNo() + " 交付记录 " + fix;
            a.acceptanceCriteria = "按原签名重跑原检查并核对业务指标";
            queue(a, point, fix, target, "system", a.updatedAt);
            journal.save(a, before, PatrolJournal.Entry.system(key, "RECHECK", a.fixEvidence), null);
        });
    }

    public void afterTurn(String runId) {
        var row = attempts.byRun(runId);
        if (row != null) process(row.id());
    }

    /** 只有当前仍在执行的复查才能使用当时核准的目标环境。旧尝试和已变更的交付记录不再授权。 */
    public boolean authorizesMemory(String runId, AgentConversationEntity chat, AgentScope scope) {
        if (!switches.recheck() || !AgentConversationEntity.TICKET_RECHECK.equals(chat.source())) return false;
        var row = attempts.byRun(runId);
        if (row == null || !"RUNNING".equals(row.status()) || !runId.equals(row.runId())
                || !("patrol-attempt:" + row.id()).equals(chat.sourceRef())) return false;
        var run = agents.findRun(runId);
        if (run == null || !chat.id().equals(run.conversationId()) || !chat.agentId().equals(run.agentId())) return false;
        var snapshot = store.find(row.assessmentId());
        if (snapshot == null) return false;
        var a = journal.read(snapshot);
        if (!a.active() || a.handlingStatus != RECHECKING || !row.id().equals(a.attemptId)
                || !row.assessmentId().equals(a.id) || !Objects.equals(row.ticketId(), a.ticketId)
                || !Objects.equals(row.fixVersion(), a.fixVersion) || !settings.live(a.businessLineCode, a.environmentCode)
                || !new AgentScope(a.businessLineCode, row.targetEnv()).equals(scope)) return false;
        var ticket = a.ticketId == null ? null : tickets.findById(a.ticketId);
        if (a.ticketId != null && (ticket == null || !a.id.equals(ticket.getAssessmentId())
                || !a.businessLineCode.equals(ticket.getBusinessLineCode())
                || !a.environmentCode.equals(ticket.getEnvironmentCode()))) return false;
        return switch (row.triggerPoint()) {
            case "DIRECT" -> a.environmentCode.equals(row.targetEnv())
                    && (ticket == null || !"PENDING_RELEASE".equals(ticket.getStatus()));
            case "RELEASED" -> a.environmentCode.equals(row.targetEnv())
                    && matchesDelivery(ticket, row.triggerPoint(), row.fixVersion());
            case "PENDING_RELEASE" -> matchesDelivery(ticket, row.triggerPoint(), row.fixVersion())
                    && !"PROD".equalsIgnoreCase(row.targetEnv()) && row.targetEnv().equals(ticket.getTestEnvCode());
            default -> false;
        };
    }

    public void scan() {
        if (!switches.recheck() || settings.mode() != PatrolGradingSettings.Mode.LIVE) return;
        long cursor = 0L;
        while (true) {
            var page = attempts.pending(cursor, 100);
            for (long id : page) process(id);
            if (page.size() < 100) return;
            cursor = page.getLast();
        }
    }

    void process(long id) {
        try {
            tx.executeWithoutResult(transaction -> processLocked(id));
        } catch (RuntimeException ex) {
            log.warn("Patrol recheck failed, attempt={}, type={}", id, ex.getClass().getSimpleName());
            tx.executeWithoutResult(transaction -> {
                var row = attempts.find(id);
                if (row == null || !"QUEUED".equals(row.status())) return;
                var a = journal.read(store.lock(row.assessmentId()));
                var latest = attempts.lock(id);
                if ("QUEUED".equals(latest.status())) complete(a, latest, "FAILED", "复查启动失败，请核对员工授权和环境后重试", List.of());
            });
        }
    }

    private void processLocked(long id) {
        var row = attempts.find(id);
        if (row == null) return;
        var a = journal.read(store.lock(row.assessmentId()));
        var current = attempts.lock(id);
        if ("QUEUED".equals(current.status())) {
            if (!a.active() || !Objects.equals(a.attemptId, id)) {
                complete(a, current, "SUPERSEDED", "已被新的整改版本替代", List.of());
                return;
            }
            if (!settings.live(a.businessLineCode, a.environmentCode) || !switches.recheck()) return;
            String run = legacy.startAssessmentAttempt(a, current);
            if (attempts.bind(id, run) != 1) throw PatrolException.conflict("复查尝试已绑定");
            return;
        }
        if (!"RUNNING".equals(current.status())) return;
        var run = agents.findRun(current.runId());
        if (run != null && !Set.of("COMPLETED", "FAILED", "CANCELLED").contains(run.status())) return;
        if (run == null || !"COMPLETED".equals(run.status())) {
            complete(a, current, "FAILED", "复查轮次执行失败或已不可用", List.of());
            return;
        }
        var report = reports.findings(run.id());
        var decision = validate(a, current, run, report);
        List<String> refs = report == null ? List.of() : PatrolReportIntake.references(report, "r1");
        boolean passed = decision.outcome() == FindingDecision.Outcome.RESOLVED;
        complete(a, current, passed ? "RESOLVED" : "UNRESOLVED",
                passed ? "本次复查证据通过，仍需人工验收" : Objects.requireNonNullElse(decision.reason(), "原问题仍未消除"), refs);
    }

    private FindingDecision validate(PatrolAssessment a, PatrolAttempt attempt, AgentRunEntity run, JsonNode report) {
        var conversation = agents.findConversation(run.conversationId());
        var target = new AgentScope(a.businessLineCode, attempt.targetEnv());
        if (conversation == null || !run.agentId().equals(conversation.agentId())
                || !AgentConversationEntity.TICKET_RECHECK.equals(conversation.source())
                || !("patrol-attempt:" + attempt.id()).equals(conversation.sourceRef())
                || !List.of(target).equals(json.readValue(run.specificationJson(), AgentRunSpec.class).scopes())
                || report == null || report.path("findings").size() != 1 || !"r1".equals(report.at("/findings/0/key").asText())) {
            return FindingDecision.pending("缺少当前尝试、唯一签名或原范围的复查证据");
        }
        var start = a.lastAnomalyAt != null && utc(a.lastAnomalyAt).isAfter(attempt.createdAt())
                ? utc(a.lastAnomalyAt) : attempt.createdAt();
        var finding = report.at("/findings/0");
        if (!a.domain.equals(finding.path("domain").asText())) return FindingDecision.pending("复查监测域与原问题不符");
        if (report.has("limitations") && !report.path("limitations").isEmpty()) return FindingDecision.pending("复查仍有未验证事项");
        for (var check : report.path("checks")) {
            if (!Set.of("PASS", "NOT_APPLICABLE").contains(check.path("outcome").asText(""))) return FindingDecision.pending("复查检查项未通过");
        }
        return FindingDecision.classify(report, finding, target, a.signature, start, utc(clock.instant()));
    }

    private void complete(PatrolAssessment a, PatrolAttempt attempt, String result, String reason, List<String> refs) {
        var now = clock.instant();
        if (attempts.finish(attempt.id(), result, reason, json.writeValueAsString(refs), utc(now)) != 1) return;
        // 旧尝试只补入自身结果，不允许覆盖当前申请或已结束处置。
        if (!Objects.equals(a.attemptId, attempt.id()) || !a.active() || a.handlingStatus != RECHECKING) return;
        String before = journal.snapshot(a);
        a.retryable = "FAILED".equals(result);
        boolean passed = "RESOLVED".equals(result);
        boolean original = !"PENDING_RELEASE".equals(attempt.triggerPoint()) && a.environmentCode.equals(attempt.targetEnv());
        a.handlingStatus = passed && original ? AWAITING_CONFIRMATION : PROCESSING;
        a.nextAction = passed && !original ? "测试通过，待上线后回到原环境复查" : reason;
        a.updatedAt = now;
        if (!passed || !original) a.submittedAt = null;
        if (!passed) {
            a.needsVerification = true;
            a.verifyDueAt = now.plusSeconds(1800);
        }
        if (passed && original) {
            a.resolvedAt = now;
            a.needsVerification = false;
            a.nextEvaluateAt = null;
        }
        journal.save(a, before, new PatrolJournal.Entry("attempt:" + attempt.id(), "RECHECK_" + result, "system",
                null, null, a.nextAction, attempt.runId(), "r1", a.incidentId), passed && original ? "RECOVERY" : passed ? null : "RETURN");
    }

    /** 复核与确认时再次核对授权轮次和存档仍然存在，已删除的报告不能用来结案。 */
    public void requirePassed(PatrolAssessment a) {
        var row = a.attemptId == null ? null : attempts.find(a.attemptId);
        if (row == null || !"RESOLVED".equals(row.status()) || "PENDING_RELEASE".equals(row.triggerPoint())
                || !a.environmentCode.equals(row.targetEnv()) || !Objects.equals(a.fixVersion, row.fixVersion())) {
            throw PatrolException.conflict("尚无当前整改版本的原环境通过记录");
        }
        if ("RELEASED".equals(row.triggerPoint()) && (a.ticketId == null || !a.ticketId.equals(row.ticketId())
                || !matchesDelivery(tickets.lockById(a.ticketId), row.triggerPoint(), row.fixVersion()))) {
            throw PatrolException.conflict("交付版本已经变化，请先复查当前上线版本");
        }
        var run = agents.findRun(row.runId());
        if (run == null || !"COMPLETED".equals(run.status())
                || validate(a, row, run, reports.findings(run.id())).outcome() != FindingDecision.Outcome.RESOLVED) {
            throw PatrolException.conflict("复查证据失效或已出现更新的异常，须重新复查");
        }
    }

    public void propose(PatrolAssessment a, String actor) {
        if (a.handlingStatus != CLOSED || !switches.recheck()) return;
        if (a.ticketId != null) legacy.proposeCheck(tickets.findById(a.ticketId), actor);
    }
}
