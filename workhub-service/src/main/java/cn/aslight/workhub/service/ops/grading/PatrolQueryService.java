package cn.aslight.workhub.service.ops.grading;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.ops.grading.*;
import cn.aslight.workhub.dao.ops.signal.SignalIncidentMapper;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.agent.AgentRunSpec;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.ops.grading.*;
import cn.aslight.workhub.service.agent.AgentReportContract;
import cn.aslight.workhub.service.agent.AgentReportService;
import cn.aslight.workhub.service.agent.FindingDecision;
import cn.aslight.workhub.service.ops.signal.SignalBinding;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.*;
import java.util.stream.Collectors;

import static cn.aslight.workhub.service.ops.grading.PatrolJournal.utc;

/** 用户可见的只读投影。只回传授权范围内的数据，不向列表或回放接口暴露原始报告、投递租约。 */
@Service
@Transactional(readOnly = true)
public class PatrolQueryService {
    private final PatrolAccess access;
    private final PatrolAssessmentMapper store;
    private final PatrolDeliveryMapper deliveries;
    private final PatrolAttemptMapper attempts;
    private final SignalIncidentMapper incidents;
    private final PatrolJournal journal;
    private final PatrolActionPolicy actions;
    private final PatrolEvaluation evaluation;
    private final PatrolGradingSettings settings;
    private final AgentReportService reports;
    private final AgentMapper agents;
    private final SignalBinding binding;
    private final PatrolDecisionService decisions;
    private final ObjectMapper json;
    private Clock clock = Clock.systemUTC();

    public PatrolQueryService(PatrolAccess access, PatrolAssessmentMapper store, PatrolDeliveryMapper deliveries,
                              PatrolAttemptMapper attempts, SignalIncidentMapper incidents, PatrolJournal journal,
                              PatrolActionPolicy actions, PatrolEvaluation evaluation, PatrolGradingSettings settings,
                              AgentReportService reports, AgentMapper agents, SignalBinding binding,
                              PatrolDecisionService decisions, ObjectMapper json) {
        this.decisions = decisions;
        this.access = access;
        this.store = store;
        this.deliveries = deliveries;
        this.attempts = attempts;
        this.incidents = incidents;
        this.journal = journal;
        this.actions = actions;
        this.evaluation = evaluation;
        this.settings = settings;
        this.reports = reports;
        this.agents = agents;
        this.binding = binding;
        this.json = json;
    }

    public record Query(String businessLineCode, String environmentCode, String severity, String handlingStatus,
                        String nature, boolean mine, boolean includeClosed, boolean overdue,
                        Long ticketId, Long incidentId, int page, int pageSize, String lane, List<Long> incidentIds) {}
    public record Item(long id, long version, String businessLineCode, String environmentCode, String title,
                       String nature, String verificationStatus, boolean needsVerification, String handlingStatus,
                       String currentSeverity, String alertSeverity, String owner, Instant detectedAt, Instant nextDueAt,
                       Instant latestStartAt, String nextAction, Long ticketId, Long incidentId, String reason,
                       List<PatrolAction.Code> allowedActions, SeverityBasis severityBasis) {}
    public record Page(long total, List<Item> items, PatrolAssessmentMapper.Counts counts, Instant asOf,
                       String timeZone, String ruleVersion, String mode) {}
    public record History(long version, String actor, String action, String reason, Instant at, String levelBefore,
                          String levelAfter, String status, String policyVersion, String ruleVersion, Long ticketId) {}
    public record Receipt(long id, String channel, String target, String kind, String status, int attemptCount,
                          String receipt, Instant sentAt, Instant nextAttemptAt) {}
    public record Detail(PatrolAssessment assessment, List<PatrolAction.Code> allowedActions, List<History> history,
                         List<Receipt> deliveries, List<PatrolAttempt> attempts, String mode, boolean evidenceAvailable, SeverityBasis severityBasis) {}

    public record SeverityBasis(String severity, String ruleVersion, Instant assessedAt, List<PatrolGrade.RuleHit> hits,
                                boolean downgraded, String approvalReason, String latestSeverity) {}
    public record TicketSeverity(Long id, String businessLineCode, String environmentCode, String signature,
                                 String severity, String sourceType, String initialSeverity, String problemSummary,
                                 Long assessmentId, SeverityBasis severityBasis) {}

    /** 工单中心与信号关联工单共用。旧单只返回工单自身已有的摘要，不回查数字员工会话。 */
    public List<TicketSeverity> ticketSeverities(List<Long> ticketIds, String user) {
        if (ticketIds == null || ticketIds.isEmpty() || ticketIds.size() > 100
                || ticketIds.stream().anyMatch(id -> id == null || id <= 0)) {
            throw new IllegalArgumentException("一次查询 1 至 100 个有效工单编号");
        }
        var viewer = access.viewer(user);
        if (!viewer.has("demand:ticket:view")) throw new AccessDeniedException("无权读取工单级别");
        var rows = store.ticketLevels(ticketIds.stream().distinct().toList());
        var byTicket = new HashMap<Long, PatrolAssessment>();
        for (var row : rows) {
            if (row.stateJson() == null) continue;
            var a = journal.read(row.stateJson());
            // 同一处置可能有多张前后继工单，不能借用后继的判级。
            if (viewer.visible(a) && row.id().equals(a.ticketId) && Objects.equals(row.assessmentId(), a.id)
                    && Objects.equals(row.businessLineCode(), a.businessLineCode)
                    && Objects.equals(row.environmentCode(), a.environmentCode)
                    && Objects.equals(row.severity(), a.currentSeverity)) byTicket.put(row.id(), a);
        }
        var bases = severityBases(byTicket.values(), viewer);
        return rows.stream().map(row -> new TicketSeverity(row.id(), row.businessLineCode(), row.environmentCode(),
                row.signature(), row.severity(), row.sourceType(), row.initialSeverity(),
                row.assessmentId() == null && "AGENT_PATROL".equals(row.sourceType()) ? row.problemSummary() : null,
                row.assessmentId(), byTicket.containsKey(row.id()) ? bases.get(row.assessmentId()) : null)).toList();
    }

    private Map<Long, SeverityBasis> severityBases(Collection<PatrolAssessment> assessments, PatrolAccess.Viewer viewer) {
        var current = assessments.stream().filter(a -> PatrolGrade.ranked(a.currentSeverity) && viewer.visible(a))
                .collect(Collectors.toMap(a -> a.id, a -> a));
        if (current.isEmpty()) return Map.of();
        var result = new HashMap<Long, SeverityBasis>();
        for (var row : store.levelOrigins(List.copyOf(current.keySet()))) {
            var a = current.get(row.assessmentId());
            var origin = journal.read(row.stateJson());
            if (a == null || !viewer.visible(origin) || !a.id.equals(origin.id)
                    || !Objects.equals(a.businessLineCode, origin.businessLineCode)
                    || !Objects.equals(a.environmentCode, origin.environmentCode)
                    || !a.currentSeverity.equals(origin.currentSeverity)) continue;
            var grade = origin.grade;
            boolean approved = "APPROVE_DOWNGRADE".equals(row.action());
            var change = approved && row.beforeJson() != null ? journal.read(row.beforeJson()).pendingChange : null;
            var hits = grade != null && a.currentSeverity.equals(grade.currentSeverity())
                    ? grade.matchedRules().stream().filter(hit -> a.currentSeverity.equals(hit.severity())).toList()
                    : List.<PatrolGrade.RuleHit>of();
            if (hits.isEmpty() && !approved) continue;
            result.put(a.id, new SeverityBasis(a.currentSeverity, grade == null ? null : grade.ruleVersion(),
                    grade == null ? null : grade.assessedAt(), hits, approved, change == null ? null : change.reason(),
                    a.grade == null ? null : a.grade.currentSeverity()));
        }
        return result;
    }

    public List<PatrolMetrics> metrics(String line, String env, String user) {
        var viewer = access.viewer(user);
        return store.metrics(new PatrolAssessmentMapper.Filter(clean(line), clean(env), null, null, null,
                null, null, null, true, false, viewer.scopes(), viewer.restricted(), utc(clock.instant()), null, null));
    }

    public Page page(Query q, String user) {
        var viewer = access.viewer(user);
        if (q.page() < 1 || q.pageSize() < 1 || q.pageSize() > 100) throw new IllegalArgumentException("页码须为正数，每页 1 至 100 条");
        if (q.incidentIds() != null && (q.incidentIds().size() > 100 || q.incidentIds().stream().anyMatch(i -> i == null || i <= 0))) {
            throw new IllegalArgumentException("一次最多查询 100 个有效信号事件编号");
        }
        if (q.lane() != null && !Set.of("PENDING", "OVERDUE", "UNCLAIMED", "IMMEDIATE", "DUE_SOON", "RECHECK", "UNSCHEDULED", "UNDELIVERED").contains(q.lane())) {
            throw new IllegalArgumentException("未知的待办筛选条件");
        }
        boolean bySignal = q.incidentId() != null || q.incidentIds() != null && !q.incidentIds().isEmpty();
        var scopes = viewer.scopes().stream().filter(s -> !bySignal || s.signals()).toList();
        var at = clock.instant();
        var f = new PatrolAssessmentMapper.Filter(clean(q.businessLineCode()), clean(q.environmentCode()), clean(q.severity()),
                clean(q.handlingStatus()), clean(q.nature()), q.mine() ? viewer.name() : null, q.ticketId(), q.incidentId(),
                q.includeClosed(), q.overdue(), scopes, viewer.restricted(), utc(at), q.lane(), q.incidentIds());
        var counts = store.counts(f.withoutLane());
        long total = f.lane() == null ? counts.total() : store.count(f);
        var rows = total == 0 ? List.<PatrolAssessmentMapper.Row>of()
                : store.page(f, q.pageSize(), (long) (q.page() - 1) * q.pageSize());
        var assessments = rows.stream().map(journal::read).toList();
        var linked = assessments.stream().filter(a -> a.ticketId != null).map(a -> a.id).toList();
        var delivered = linked.isEmpty() ? Set.<Long>of() : Set.copyOf(store.delivered(linked));
        var bases = bySignal || q.ticketId() != null ? severityBases(assessments, viewer) : Map.<Long, SeverityBasis>of();
        var items = assessments.stream().map(a -> item(a, viewer, delivered.contains(a.id), bases.get(a.id))).toList();
        return new Page(total, items, counts, at, PatrolClockService.ZONE.getId(),
                evaluation.currentStandard().version(), settings.effectiveMode().name());
    }

    private Item item(PatrolAssessment a, PatrolAccess.Viewer viewer, boolean delivered, SeverityBasis basis) {
        viewer.requireVisible(a);
        return new Item(a.id, a.version, a.businessLineCode, a.environmentCode, a.title,
                a.nature == null ? null : a.nature.name(), a.verificationStatus, a.needsVerification, a.handlingStatus.name(),
                a.currentSeverity, a.alertSeverity, a.owner, a.detectedAt, a.nextDueAt,
                a.timing.startDueAt(), a.nextAction, a.ticketId,
                viewer.allowed(a.businessLineCode, a.environmentCode, true) ? a.incidentId : null,
                a.grade == null ? null : a.grade.reason(), actions.allowed(a, viewer, delivered), basis);
    }

    public Detail detail(long id, long before, String user) {
        var viewer = access.viewer(user);
        var a = journal.read(store.find(id));
        viewer.requireVisible(a);
        var history = store.history(id, before, 50).stream().map(e -> {
            var prior = e.beforeJson() == null ? null : journal.read(e.beforeJson());
            return new History(e.version(), e.actor(), e.action(), e.reason(), e.createdAt().toInstant(ZoneOffset.UTC),
                    prior == null ? null : prior.currentSeverity, e.currentSeverity(), e.handlingStatus(),
                    e.policyVersion(), e.ruleVersion(), e.ticketId());
        }).toList();
        var receipt = deliveries.list(id).stream().map(d -> new Receipt(d.id(), d.channel(), d.target(), d.kind(),
                d.status(), d.attemptCount(), d.receipt(), instant(d.sentAt()), instant(d.nextAttemptAt()))).toList();
        boolean source = access.canReadReport(viewer, a.runId);
        if (!source) {
            a.runId = null;
            a.reportId = null;
            a.findingKey = null;
        }
        if (!viewer.allowed(a.businessLineCode, a.environmentCode, true)) a.incidentId = null;
        var visibleAttempts = attempts.list(id).stream().map(row -> new PatrolAttempt(row.id(), row.assessmentId(),
                row.ticketId(), row.triggerPoint(), row.fixVersion(), row.attemptNo(), row.targetEnv(), null, row.requestedBy(),
                row.status(), row.evidenceRefs(), row.resultSummary(), row.createdAt(), row.completedAt())).toList();
        boolean delivered = a.ticketId != null && !store.delivered(List.of(id)).isEmpty();
        return new Detail(a, actions.allowed(a, viewer, delivered), history, receipt, visibleAttempts,
                settings.mode(a.businessLineCode, a.environmentCode).name(), source && reports.count(a.runId) > 0 || a.incidentId != null,
                severityBases(List.of(a), viewer).get(a.id));
    }

    public PatrolEvaluation.Preview preview(JsonNode body, String user) {
        var viewer = access.viewer(user);
        if (body == null || !body.isObject()) throw new IllegalArgumentException("请提供试算事实");
        var supported = Set.of("businessLineCode", "environmentCode", "detectedAt", "suggestedSeverity", "risk",
                "incidentId", "assessmentId", "verificationStatus", "runId", "findingKey");
        for (var field : body.properties()) if (!supported.contains(field.getKey())) throw new IllegalArgumentException("试算字段不合法");
        Instant now = clock.instant();
        String line = body.path("businessLineCode").asText("").strip();
        String env = body.path("environmentCode").asText("");
        Instant detected = now;
        if (body.has("detectedAt")) {
            try { detected = OffsetDateTime.parse(body.path("detectedAt").asText()).toInstant(); }
            catch (java.time.DateTimeException ex) { throw new IllegalArgumentException("发现时间需要包含时区"); }
        }
        int origins = (body.has("assessmentId") ? 1 : 0) + (body.has("incidentId") ? 1 : 0) + (body.has("runId") ? 1 : 0);
        if (origins > 1) throw new IllegalArgumentException("只可指定一种试算来源");
        if (body.has("runId")) return replay(body.path("runId").asText(), body.path("findingKey").asText(), line, env, viewer, now);
        PatrolAssessment snapshot = null;
        if (body.has("assessmentId")) {
            snapshot = journal.read(store.find(id(body, "assessmentId")));
            viewer.requireVisible(snapshot);
            line = snapshot.businessLineCode;
            env = snapshot.environmentCode;
            detected = snapshot.detectedAt;
        } else if (body.has("incidentId")) {
            var incident = incidents.findById(id(body, "incidentId"));
            if (incident == null || !viewer.allowed(incident.getBusinessLineCode(), incident.getEnvironmentCode(), true)) {
                throw PatrolException.missing();
            }
            line = incident.getBusinessLineCode();
            env = incident.getEnvironmentCode();
            detected = instant(incident.getFirstSeenAt());
        } else if (!viewer.allowed(line, env, true) && !viewer.allowed(line, env, false)) {
            throw new AccessDeniedException("无权试算该范围");
        }
        if (!PatrolRisk.scope(line, 32) || !PatrolRisk.scope(env, 64)) throw new IllegalArgumentException("试算需有明确的业务线和环境");
        var risk = body.has("risk") ? AgentReportContract.risk(body.path("risk")) : null;
        if (risk != null && risk.businessLineCode() != null && (!line.equals(risk.businessLineCode()) || !env.equals(risk.environmentCode()))) {
            throw new IllegalArgumentException("试算事实与来源范围不一致");
        }
        String suggested = snapshot == null ? body.path("suggestedSeverity").asText("UNASSESSED")
                : Objects.requireNonNullElse(snapshot.suggestedSeverity, "UNASSESSED");
        if (!PatrolGrade.ranked(suggested) && !"UNASSESSED".equals(suggested)) throw new IllegalArgumentException("建议等级不合法");
        String verification = body.path("verificationStatus").asText("VERIFIED");
        if (!Set.of("VERIFIED", "INFERRED", "UNVERIFIED").contains(verification)) {
            throw new IllegalArgumentException("证据核实状态不合法");
        }
        boolean verified = "VERIFIED".equals(verification);
        // 试算只模拟“事实已由人回查”的情形，提交时由 PatrolProof 独立重新核验。
        var refs = risk == null ? List.<String>of() : risk.evidenceKeys();
        var facts = risk == null ? Set.<PatrolRisk.Fact>of()
                : risk.forcedFacts().stream().map(PatrolRisk.ForcedFact::code).collect(Collectors.toSet());
        var input = new PatrolGradingService.Input(3, suggested, verified, risk, refs, facts, null);
        if (snapshot == null) return evaluation.preview(line, env, detected, now, input);
        // 仅在反序列化的副本上模拟补证，切勿迁入旧工单或持久化结果。
        var grade = evaluation.grade(input, now);
        decisions.applyVerified(snapshot, input, grade, now);
        return new PatrolEvaluation.Preview(grade, snapshot.timing, snapshot.route);
    }

    private PatrolEvaluation.Preview replay(String runId, String key, String line, String env, PatrolAccess.Viewer viewer, Instant now) {
        access.requireReport(viewer, runId);
        var run = agents.findRun(runId);
        if (run == null || !"COMPLETED".equals(run.status())) throw PatrolException.missing();
        var report = reports.findings(runId);
        var conversation = agents.findConversation(run.conversationId());
        if (report == null || !"INSPECTION".equals(report.path("reportType").asText()) || conversation == null
                || !run.agentId().equals(conversation.agentId())) throw PatrolException.missing();
        boolean signal = AgentConversationEntity.SIGNAL.equals(conversation.source());
        var target = signal ? replayTarget(run, key, viewer) : null;
        for (var f : report.path("findings")) {
            if (!key.equals(f.path("key").asText())) continue;
            var scopes = json.readValue(run.specificationJson(), AgentRunSpec.class).scopes().stream().distinct().toList();
            AgentScope scope = signal ? target.scope() : PatrolReportIntake.resolve(scopes, f);
            if (scope == null || !scopes.contains(scope) || !line.isBlank() && !scope.businessLineCode().equals(line)
                    || !env.isBlank() && !scope.environmentCode().equals(env)
                    || !viewer.allowed(scope.businessLineCode(), scope.environmentCode(), true)
                    && (signal || !viewer.allowed(scope.businessLineCode(), scope.environmentCode(), false))) throw PatrolException.missing();
            var checked = PatrolReportIntake.check(report, f, scope, target, utc(now), json);
            if (checked == null || checked.scope() == null) throw PatrolException.missing();
            var submitted = report.hasNonNull("storedAt") ? utc(Instant.parse(report.path("storedAt").asText())) : run.updatedAt();
            var detected = checked.detected(target, submitted, utc(now));
            var input = checked.input();
            if (checked.decision().outcome() == FindingDecision.Outcome.RESOLVED) {
                // 回放已恢复的样本不会将原建议误判为新的异常或紧急预警。
                input = new PatrolGradingService.Input(input.schemaVersion(), "UNASSESSED", false, null,
                        input.evidenceRefs(), Set.of(), "报告记录的是恢复证据，未发起新的异常判级");
            }
            return evaluation.preview(scope.businessLineCode(), scope.environmentCode(), instant(detected), now, input);
        }
        throw PatrolException.missing();
    }

    private SignalBinding.Target replayTarget(AgentRunEntity run, String key, PatrolAccess.Viewer viewer) {
        // 事件可能已停止或进入后来批次，已受理的报告只用当时的绑定快照。
        for (var event : store.forReport(run.id())) {
            if (!key.equals(event.findingKey())) continue;
            var state = journal.read(event.stateJson());
            viewer.requireVisible(state);
            if (state.restricted() || event.incidentId() == null || !event.incidentId().equals(state.incidentId)) {
                throw PatrolException.missing();
            }
            return new SignalBinding.Target(new AgentScope(state.businessLineCode, state.environmentCode),
                    event.incidentId(), key, state.signature, utc(state.detectedAt),
                    state.lastAnomalyAt == null ? null : utc(state.lastAnomalyAt), state.ticketId);
        }
        var target = binding.targets(run).get(key);
        if (target == null) throw PatrolException.missing();
        return target;
    }

    private static long id(JsonNode body, String key) {
        var id = body.path(key);
        if (!id.isIntegralNumber() || !id.canConvertToLong() || id.asLong() <= 0) throw new IllegalArgumentException("来源编号不合法");
        return id.asLong();
    }
    private static Instant instant(java.time.LocalDateTime time) { return time == null ? null : time.toInstant(ZoneOffset.UTC); }
    private static String clean(String value) { return value == null || value.isBlank() ? null : value.strip(); }
}
