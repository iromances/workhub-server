package cn.aslight.workhub.service.ticket;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.agent.AgentReportMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.dao.project.ProjectInvolvedSystemMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketLogMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketMapper;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentEventEntity;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.agent.AgentRunSpec;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.model.project.ProjectInvolvedSystemEntity;
import cn.aslight.workhub.model.ticket.*;
import cn.aslight.workhub.service.agent.AgentJenkinsPolicy;
import cn.aslight.workhub.service.agent.FindingDecision;
import cn.aslight.workhub.service.agent.PatrolReportAction;
import cn.aslight.workhub.service.ops.signal.SignalBinding;
import cn.aslight.workhub.service.agent.AgentReportService;
import cn.aslight.workhub.service.intake.RepositoryBlameService;
import cn.aslight.workhub.service.notification.NotificationService;
import cn.aslight.workhub.service.system.DeveloperAccountMatcher;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * 需求管理 · 统一迭代工单服务（REQ-2c66af44）。
 * 承接数字员工会话按需建单、巡检报告自动建单（v2.2）与页面手工建单，完整管理开发、测试、验收、上线（每环节默认手工，按需开启自动）。
 */
@Service
public class IterationTicketService {
    @org.springframework.beans.factory.annotation.Autowired
    private cn.aslight.workhub.service.collaboration.TicketBaselineGuard baselineGuard;
    @org.springframework.beans.factory.annotation.Autowired
    private cn.aslight.workhub.service.collaboration.PatrolEvidence patrolEvidence;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TicketSlaService slaService;
    @Autowired
    private SignalBinding signalBinding;
    @Autowired
    private cn.aslight.workhub.service.ops.grading.PatrolReportIntake grading;
    @Autowired
    @org.springframework.context.annotation.Lazy
    private cn.aslight.workhub.service.ops.grading.PatrolHandlingService handling;
    @Autowired
    private cn.aslight.workhub.service.ops.grading.PatrolSecurityAudit patrolAudit;
    private static final Logger log = LoggerFactory.getLogger(IterationTicketService.class);
    private static final DateTimeFormatter NO_DATE = DateTimeFormatter.BASIC_ISO_DATE;
    private static final Set<String> SEVERITIES = Set.of("P0", "P1", "P2", "P3");
    /** 轮次事件键：同一轮次的巡检报告只自动建单一次。 */
    static final String INGEST_EVENT_KEY = PatrolReportAction.EVENT_KEY;
    static final String SOURCE_PATROL = "AGENT_PATROL";
    /** REQ-e28a2785：测试轮次里一键提的缺陷。 */
    public static final String SOURCE_TEST_BUG = "TEST_BUG";

    private final IterationTicketMapper tickets;
    private final IterationTicketLogMapper logs;
    private final BusinessLineMapper businessLines;
    private final ProjectInvolvedSystemMapper involvedSystems;
    private final UserMapper users;
    private final AgentMapper agents;
    private final AgentReportMapper reports;
    private final AgentReportService reportService;
    private final RepositoryBlameService blame;
    private final DeveloperAccountMatcher accountMatcher;
    private final AgentJenkinsPolicy jenkinsPolicy;
    private final IterationTicketAutomationService automation;
    private final NotificationService notifications;
    private final ObjectMapper json;
    private final Clock clock;

    /** REQ-8537152e：工单复查与基线回流；延迟注入，未配置时跳过。 */
    @Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private TicketRecheckService ticketRecheck;
    /** 流转提交之后的收尾（起复查、起草应检项提议）交给它到后台线程执行；没有配置时在提交回调里就地执行。 */
    @Autowired(required = false)
    @org.springframework.beans.factory.annotation.Qualifier("workhubTaskExecutor")
    private java.util.concurrent.Executor afterCommitExecutor;

    @Autowired
    public IterationTicketService(IterationTicketMapper tickets,
                                  IterationTicketLogMapper logs,
                                  BusinessLineMapper businessLines,
                                  ProjectInvolvedSystemMapper involvedSystems,
                                  UserMapper users,
                                  AgentMapper agents,
                                  AgentReportMapper reports,
                                  AgentReportService reportService,
                                  RepositoryBlameService blame,
                                  DeveloperAccountMatcher accountMatcher,
                                  AgentJenkinsPolicy jenkinsPolicy,
                                  IterationTicketAutomationService automation,
                                  NotificationService notifications,
                                  ObjectMapper json) {
        this(tickets, logs, businessLines, involvedSystems, users, agents, reports, reportService, blame, accountMatcher,
                jenkinsPolicy, automation, notifications, json, Clock.systemUTC());
    }

    IterationTicketService(IterationTicketMapper tickets,
                           IterationTicketLogMapper logs,
                           BusinessLineMapper businessLines,
                           ProjectInvolvedSystemMapper involvedSystems,
                           UserMapper users,
                           AgentMapper agents,
                           AgentReportMapper reports,
                           AgentReportService reportService,
                           RepositoryBlameService blame,
                           DeveloperAccountMatcher accountMatcher,
                           AgentJenkinsPolicy jenkinsPolicy,
                           IterationTicketAutomationService automation,
                           NotificationService notifications,
                           ObjectMapper json,
                           Clock clock) {
        this.tickets = tickets;
        this.logs = logs;
        this.businessLines = businessLines;
        this.involvedSystems = involvedSystems;
        this.users = users;
        this.agents = agents;
        this.reports = reports;
        this.reportService = reportService;
        this.blame = blame;
        this.accountMatcher = accountMatcher;
        this.jenkinsPolicy = jenkinsPolicy;
        this.automation = automation;
        this.notifications = notifications;
        this.json = json;
        this.clock = clock;
    }

    /** 分页筛选迭代工单并返回各状态聚合计数。devOwner 精确匹配研发负责人；devUnassigned 为 true 时只看未指派研发负责人的工单。 */
    public IterationTicketPageResponse list(String status, String businessLineCode, String environmentCode,
                                            String systemName, String severity, String sourceType, String owner, String keyword,
                                            String devOwner, boolean devUnassigned,
                                            int page, int pageSize) {
        return list(status, new IterationTicketFilter(businessLineCode, environmentCode, systemName, severity,
                sourceType, owner, keyword, devOwner, devUnassigned, false, false), null, page, pageSize);
    }

    /** ticketId 是信号事件等入口带过来的精确跳转：清单、总数与状态计数都只算这一张工单。 */
    public IterationTicketPageResponse list(String status, IterationTicketFilter filter, Long ticketId, int page, int pageSize) {
        int safePage = Math.max(page, 1);
        int safeSize = Math.min(Math.max(pageSize, 1), 100);
        String st = trimToNull(status);
        filter = filter.at(now());
        long total = tickets.count(st, filter, ticketId);
        List<IterationTicketEntity> rows = total == 0 ? List.of()
                : tickets.list(st, filter, ticketId, (long) (safePage - 1) * safeSize, safeSize);
        Map<String, String> lineNames = businessLineNameMap();
        var finished = finishedAssessments(rows);
        List<IterationTicketResponse> items = rows.stream().map(row -> toResponse(row, lineNames, List.of(), finished)).toList();

        Map<String, Long> statusCounts = new LinkedHashMap<>();
        for (String code : IterationTicketStateRules.ALL_STATUSES) {
            statusCounts.put(code, 0L);
        }
        long allCount = 0L;
        for (IterationTicketMapper.StatusCount entry : tickets.countByStatus(filter, ticketId)) {
            if (entry == null || entry.status() == null) continue;
            statusCounts.put(entry.status(), entry.cnt());
            allCount += entry.cnt();
        }
        statusCounts.put("ALL", allCount);
        return new IterationTicketPageResponse(total, safePage, safeSize, items, statusCounts,
                filter.asOf(), IterationTicketFilter.ZONE, IterationTicketFilter.SCOPE_VERSION);
    }

    /** 巡检中心的筛选项只需业务线和环境，不读取用户、员工和构建配置。 */
    public TicketDashboardOptions dashboardOptions() {
        var lines = businessLines.findAll(null).stream()
                .filter(bl -> Boolean.TRUE.equals(bl.getEnabled()))
                .map(bl -> {
                    var environments = parseEnvironments(bl.getSupportedEnvironments());
                    var enabled = environments.stream().filter(env -> grading != null && grading.live(bl.getBusinessLineCode(), env)).toList();
                    return new IterationTicketOptionsResponse.BusinessLineOption(
                            bl.getBusinessLineCode(), bl.getBusinessLineName(), environments, enabled);
                }).toList();
        boolean managed = grading != null && lines.stream().anyMatch(line -> line.environments().stream()
                .anyMatch(env -> grading.managed(line.code(), env)));
        return new TicketDashboardOptions(lines, managed);
    }

    /** 工单页面另需涉及系统、用户、数字员工和 Jenkins 构建绑定。 */
    public IterationTicketOptionsResponse options() {
        var lineOptions = dashboardOptions().businessLines();
        List<IterationTicketOptionsResponse.UserOption> userOptions = users.findActiveUsers().stream()
                .map(u -> new IterationTicketOptionsResponse.UserOption(u.userName(), u.displayName()))
                .toList();
        List<IterationTicketOptionsResponse.AgentOption> agentOptions = new ArrayList<>();
        for (AgentDefinitionEntity agent : agents.listAgents(null, 0, 200)) {
            if (!agent.enabled()) continue;
            List<String> blCodes = List.of();
            try {
                AgentConfiguration cfg = json.readValue(agent.configurationJson(), AgentConfiguration.class);
                if (cfg.scopes() != null) {
                    blCodes = cfg.scopes().stream().map(s -> s.businessLineCode()).distinct().toList();
                }
            } catch (RuntimeException ignored) { }
            agentOptions.add(new IterationTicketOptionsResponse.AgentOption(agent.id(), agent.name(), blCodes));
        }
        List<IterationTicketOptionsResponse.JenkinsBindingOption> jenkinsOptions = new ArrayList<>();
        try {
            var policy = jenkinsPolicy.current();
            for (var b : policy.bindings()) {
                if (!b.enabled() || "PROD_DEPLOY".equals(b.stage()) || "PROD".equalsIgnoreCase(b.scope().environmentCode())) continue;
                jenkinsOptions.add(new IterationTicketOptionsResponse.JenkinsBindingOption(
                        b.id(), b.name(), b.scope().businessLineCode(), b.scope().environmentCode(),
                        b.systemName(), String.join("/", b.jobSegments())));
            }
        } catch (RuntimeException ignored) {
            // Jenkins 未配置时返回空列表，不影响手工提测。
        }
        List<IterationTicketOptionsResponse.SystemOption> systemOptions = new ArrayList<>();
        List<ProjectInvolvedSystemEntity> enabledSystems = involvedSystems == null ? null : involvedSystems.findAll(null, null, true, null);
        if (enabledSystems != null) {
            for (ProjectInvolvedSystemEntity sys : enabledSystems) {
                if (sys.getSystemName() == null || sys.getSystemName().isBlank()) continue;
                systemOptions.add(new IterationTicketOptionsResponse.SystemOption(
                        sys.getSystemName().trim(),
                        sys.getSystemScope() == null ? "BUSINESS_LINE" : sys.getSystemScope(),
                        sys.getBusinessLineCode() == null ? "" : sys.getBusinessLineCode(),
                        sys.getBusinessLine() == null ? "" : sys.getBusinessLine()));
            }
        }
        return new IterationTicketOptionsResponse(lineOptions, userOptions, agentOptions, jenkinsOptions, systemOptions);
    }

    /** 查询单个工单详情（含流转日志与合法动作清单）。 */
    public IterationTicketResponse detail(Long id) {
        IterationTicketEntity entity = requireTicket(id);
        List<IterationTicketLogEntity> ticketLogs = logs.listByTicketId(id);
        return toResponse(entity, businessLineNameMap(), ticketLogs, finishedAssessments(List.of(entity)));
    }

    private void requireWritableLevel(String severity, String line, String env) {
        if ("P3".equals(severity) && (grading == null || !grading.live(line, env))) {
            throw new IllegalArgumentException("当前业务线和环境尚未启用 P3，不能新增或迁入该级别工单");
        }
    }

    /** 页面手工新建迭代工单。 */
    @Transactional
    public IterationTicketResponse createManual(IterationTicketCreateRequest request, String operator) {
        return create(request, operator, "MANUAL", "页面手工创建迭代工单");
    }

    /**
     * REQ-e28a2785：测试轮次里一键提的缺陷。来源是 TEST_BUG，并记下来自哪个需求、哪一轮、哪条用例；
     * 校验和手工建单完全一样。轮次用例上的工单号由调用方自己回写。
     */
    @Transactional
    public IterationTicketResponse createTestDefect(IterationTicketCreateRequest request, Long intakeId, Long testRoundId,
                                                    Long testRoundCaseId, String operator) {
        IterationTicketResponse ticket = create(request, operator, SOURCE_TEST_BUG, "测试轮次一键提缺陷");
        tickets.linkTestSource(ticket.id(), intakeId, testRoundId, testRoundCaseId);
        return ticket;
    }

    private IterationTicketResponse create(IterationTicketCreateRequest request, String operator, String sourceType, String logNote) {
        BusinessLineEntity line = requireEnabledBusinessLine(request.businessLineCode());
        String severity = normalizeSeverity(request.severity(), "P1");
        String env = normalizeEnvironment(request.environmentCode(), line);
        requireWritableLevel(severity, line.getBusinessLineCode(), env);
        LocalDateTime now = now();

        IterationTicketEntity entity = new IterationTicketEntity();
        entity.setTitle(requireTitle(request.title()));
        entity.setSeverity(severity);
        entity.setStatus(IterationTicketStateRules.PENDING_DEV);
        entity.setBusinessLineCode(line.getBusinessLineCode());
        entity.setEnvironmentCode(env);
        entity.setSystemName(abbreviate(trimToNull(request.systemName()), 128));
        entity.setSourceType(sourceType);
        entity.setProblemSummary(trimToNull(request.problemSummary()));
        entity.setEvidenceSummary(trimToNull(request.evidenceSummary()));
        entity.setRootCause(trimToNull(request.rootCause()));
        entity.setFixSuggestion(trimToNull(request.fixSuggestion()));
        entity.setOccurrenceCount(1);
        entity.setDevOwner(trimToNull(request.devOwner()));
        entity.setTestOwner(trimToNull(request.testOwner()));
        entity.setAcceptanceOwner(trimToNull(request.acceptanceOwner()));
        entity.setReleaseOwner(trimToNull(request.releaseOwner()));
        entity.setRepoName(trimToNull(request.repoName()));
        entity.setBranchName(trimToNull(request.branchName()));
        entity.setCreatedBy(operator);
        entity.setVersion(0L);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);

        insertWithGeneratedTicketNo(entity);
        recordLog(entity.getId(), "CREATE", null, entity.getStatus(), operator, logNote, now);
        notifyAssignee(entity.getDevOwner(), operator, entity, "指派研发负责人", "您被指派为该迭代工单的研发负责人，请及时跟进。");
        return detail(entity.getId());
    }

    /** 对话建单结果（created=false 表示同业务线未终态工单命中签名幂等返回）。 */
    public record ChatCreateResult(boolean created, IterationTicketResponse ticket) { }

    /**
     * 数字员工会话内按需建单（统一 MCP 工具 create_issue）。
     * 来源员工、来源会话/轮次、来源报告与创建人全部由服务端从运行上下文自动补齐。
     */
    @Transactional
    public ChatCreateResult createFromChatRun(AgentRunEntity run, AgentDefinitionEntity agent,
                                              String title, String severity, String problemSummary,
                                              String evidenceSummary, String rootCause, String fixSuggestion,
                                              String businessLineCode, String environmentCode,
                                              String systemName, String repoName, String branchName, String signature) {
        String safeTitle = requireTitle(title);
        String safeSeverity = normalizeSeverity(severity, null);
        AgentRunSpec spec = parseRunSpec(run);
        String resolvedBl = resolveChatBusinessLine(businessLineCode, spec);
        BusinessLineEntity line = requireEnabledBusinessLine(resolvedBl);
        String resolvedEnv = resolveChatEnvironment(environmentCode, resolvedBl, spec, line);
        requireWritableLevel(safeSeverity, resolvedBl, resolvedEnv);
        String resolvedSystem = resolveChatSystemName(systemName, repoName, resolvedBl);

        String effectiveSig = trimToNull(signature);
        if (effectiveSig == null) {
            effectiveSig = "chat:" + sha256(safeTitle);
        } else if (effectiveSig.length() > 200) {
            effectiveSig = effectiveSig.substring(0, 200);
        }

        IterationTicketEntity existing = tickets.findActiveBySignature(resolvedBl, resolvedEnv, effectiveSig);
        if (existing != null) {
            return new ChatCreateResult(false, detail(existing.getId()));
        }

        LocalDateTime now = now();
        IterationTicketEntity entity = new IterationTicketEntity();
        entity.setTitle(safeTitle);
        entity.setSeverity(safeSeverity);
        entity.setStatus(IterationTicketStateRules.PENDING_DEV);
        entity.setBusinessLineCode(resolvedBl);
        entity.setEnvironmentCode(resolvedEnv);
        entity.setSystemName(resolvedSystem);
        entity.setSourceType("AGENT_CHAT");
        entity.setSourceAgentId(run.agentId());
        entity.setSourceAgentName(agent != null ? agent.name() : null);
        entity.setSourceConversationId(run.conversationId());
        entity.setSourceRunId(run.id());
        entity.setSourceReportId(findLatestReportId(run.id()));
        entity.setSignature(effectiveSig);
        entity.setProblemSummary(abbreviate(trimToNull(problemSummary), 4000));
        entity.setEvidenceSummary(abbreviate(trimToNull(evidenceSummary), 12000));
        entity.setRootCause(abbreviate(trimToNull(rootCause), 4000));
        entity.setFixSuggestion(abbreviate(trimToNull(fixSuggestion), 4000));
        entity.setOccurrenceCount(1);
        entity.setRepoName(abbreviate(trimToNull(repoName), 200));
        entity.setBranchName(abbreviate(trimToNull(branchName), 200));
        entity.setCreatedBy(run.requestedBy());
        entity.setVersion(0L);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);

        insertWithGeneratedTicketNo(entity);
        recordLog(entity.getId(), "CREATE", null, entity.getStatus(), run.requestedBy(),
                "数字员工「" + (agent != null ? agent.name() : run.agentId()) + "」在对话中按需创建迭代工单", now);
        return new ChatCreateResult(true, detail(entity.getId()));
    }

    /** 巡检自动建单的处理计数：新建 / 累加到未完结工单 / 命中人工关闭未重建 / 不符合建单条件。 */
    public record IngestResult(int created, int merged, int skipped, int ignored) { }

    private record Candidate(JsonNode finding, AgentScope scope, String signature, FindingDecision decision,
                             LocalDateTime firstSeenAt, String firstSeenSource, LocalDateTime lastSeenAt,
                             SignalBinding.Target signal) {
        String key() { return finding.path("key").asText(); }
        String severity() { return finding.path("severity").asText(); }
        PatrolReportAction action(Long ticketId) {
            return new PatrolReportAction(key(), scope, signature, decision.outcome(), severity(), ticketId,
                    signal == null ? null : signal.incidentId(), lastSeenAt);
        }
    }

    /** 同一轮次只受理一次。先保存工单及允许路由的决定，事务提交后由轮次钩子触发通报。 */
    @Transactional
    public IngestResult ingestReport(String runId) {
        IngestResult none = new IngestResult(0, 0, 0, 0);
        if (runId == null || runId.isBlank() || reportService == null) return none;
        AgentRunEntity run = agents.lockRun(runId);
        if (run == null || !"COMPLETED".equals(run.status())) return none;
        if (agents.findEventByKey(runId, INGEST_EVENT_KEY) != null) return none;
        var conversation = agents.findConversation(run.conversationId());
        if (conversation == null || AgentConversationEntity.TICKET_RECHECK.equals(conversation.source())) return none;
        JsonNode report = reportService.findings(runId);
        if (report == null || !"INSPECTION".equals(report.path("reportType").asText())) return none;
        var stored = reports.find(runId);
        String reportId = stored == null ? null : stored.id();
        LocalDateTime now = now();
        LocalDateTime submittedAt = stored == null || stored.createdAt() == null ? now : stored.createdAt();
        if (grading != null && grading.route(run, conversation, report, parseRunSpec(run).scopes(), submittedAt, now)) {
            agents.insertEvent(new AgentEventEntity(UUID.randomUUID().toString(), runId, INGEST_EVENT_KEY,
                    agents.nextEventOrdinalForUpdate(runId), "REPORT_TICKETS_INGESTED",
                    json.writeValueAsString(Map.of("managed", true, "actions", List.of())), "agent-runtime", now));
            return none;
        }
        // v3 必须经过事实判级，绝不使用建议值回退到 v2 的自动动作。
        if (report.path("schemaVersion").asInt(2) != 2) return none;
        var candidates = candidates(run, conversation, report, submittedAt, now);
        if (candidates.isEmpty()) return none;

        var agent = agents.findAgent(run.agentId());
        String agentName = agent != null ? agent.name() : run.agentId();
        var actions = new ArrayList<PatrolReportAction>();
        int created = 0, merged = 0, skipped = 0, ignored = 0;
        // v2 的独立报告至多一个明确范围，信号批次也只属于一个业务线与环境。
        var scope = candidates.getFirst().scope();
        var line = businessLines.findByCode(scope.businessLineCode());
        if (line == null || !Boolean.TRUE.equals(line.getEnabled())
                || !parseEnvironments(line.getSupportedEnvironments()).contains(scope.environmentCode())) {
            return new IngestResult(0, 0, 0, candidates.size());
        }
        boolean lineLocked = false;
        for (var candidate : candidates) {
            if (!scope.equals(candidate.scope())) {
                ignored++;
                continue;
            }
            boolean alert = patrolEvidence == null || patrolEvidence.permits(runId, candidate.key(), "ALERT");
            if (candidate.decision().outcome() == FindingDecision.Outcome.RESOLVED
                    || patrolEvidence != null && !patrolEvidence.permits(runId, candidate.key(), "TICKET")) {
                if (alert) actions.add(candidate.action(null));
                continue;
            }
            if (!lineLocked) {
                businessLines.lockIdByCode(scope.businessLineCode());
                lineLocked = true;
            }
            IterationTicketEntity latest = tickets.lockPatrolBySignature(scope.businessLineCode(), scope.environmentCode(),
                    candidate.signature());
            if (latest != null && latest.getAssessmentId() != null) {
                ignored++;
                continue;
            }
            if (latest != null && IterationTicketStateRules.CLOSED.equals(latest.getStatus())) {
                receipt(runId, candidate, "CLOSED", latest.getId());
                skipped++;
                if (alert) actions.add(candidate.action(null));
                continue;
            }
            if (latest != null && latest.getLastSeenAt() != null && candidate.lastSeenAt().isBefore(latest.getLastSeenAt())) {
                receipt(runId, candidate, "MERGED", latest.getId());
                ignored++;
                continue;
            }
            if (latest != null && !IterationTicketStateRules.RELEASED.equals(latest.getStatus())) {
                mergePatrol(latest, candidate, report, runId, reportId, now);
                receipt(runId, candidate, "MERGED", latest.getId());
                merged++;
                if (alert && latest.getSeverity().equals(candidate.severity())) actions.add(candidate.action(latest.getId()));
                continue;
            }
            var ticket = createPatrolTicket(run, line, report, reportId, candidate, agentName, latest != null, now);
            receipt(runId, candidate, "CREATED", ticket.getId());
            if (alert) actions.add(candidate.action(ticket.getId()));
            created++;
        }
        agents.insertEvent(new AgentEventEntity(UUID.randomUUID().toString(), runId, INGEST_EVENT_KEY,
                agents.nextEventOrdinalForUpdate(runId), "REPORT_TICKETS_INGESTED",
                json.writeValueAsString(Map.of("candidates", candidates.size(), "actions", actions)), "agent-runtime", now));
        log.info("Inspection tickets ingested. runId={}, created={}, merged={}, skipped={}, ignored={}",
                runId, created, merged, skipped, ignored);
        return new IngestResult(created, merged, skipped, ignored);
    }

    private List<Candidate> candidates(AgentRunEntity run, AgentConversationEntity conversation, JsonNode report,
                                       LocalDateTime submittedAt, LocalDateTime now) {
        List<AgentScope> scopes = parseRunSpec(run).scopes().stream().distinct().toList();
        boolean signal = AgentConversationEntity.SIGNAL.equals(conversation.source());
        Map<String, SignalBinding.Target> targets = signal ? signalBinding.targets(run) : Map.of();
        List<Candidate> result = new ArrayList<>();
        for (var finding : report.path("findings")) {
            String key = finding.path("key").asText("");
            var target = targets.get(key);
            AgentScope scope = signal ? (target == null ? null : target.scope()) : scopes.size() == 1 ? scopes.getFirst() : null;
            String signature = finding.path("signature").asText("").strip();
            if (scope == null || !scopes.contains(scope)) {
                agents.insertAudit(UUID.randomUUID().toString(), "RUN", run.id(), "PATROL_SCOPE_UNVERIFIED",
                        "agent-runtime", json.writeValueAsString(Map.of("key", key)), now);
                continue;
            }
            var decision = signal ? target.classify(report, finding, now)
                    : FindingDecision.classify(report, finding, scope, signature, null, now);
            if (decision.outcome() == FindingDecision.Outcome.UNVERIFIED) continue;
            boolean fromSignal = target != null && target.firstSeenAt() != null;
            LocalDateTime first = fromSignal ? target.firstSeenAt() : decision.firstObservation();
            LocalDateTime last = decision.lastObservation() == null ? submittedAt : decision.lastObservation();
            if (first == null) first = submittedAt;
            if (first.isAfter(last) || last.isAfter(now)) continue;
            result.add(new Candidate(finding, scope, signature, decision, first,
                    fromSignal ? "SIGNAL" : "REPORT", last, target));
        }
        return result;
    }

    private void receipt(String runId, Candidate candidate, String status, Long ticketId) {
        if (patrolEvidence != null) patrolEvidence.receipt(runId, candidate.key(), "TICKET", status, ticketId);
    }

    private void mergePatrol(IterationTicketEntity ticket, Candidate candidate, JsonNode report, String runId,
                             String reportId, LocalDateTime now) {
        String before = ticket.getSeverity();
        if (ticket.getFirstSeenAt() == null) {
            ticket.setFirstSeenAt(ticket.getCreatedAt());
            ticket.setFirstSeenSource("CREATED_AT");
        }
        boolean earlier = candidate.firstSeenAt().isBefore(ticket.getFirstSeenAt());
        if (earlier) {
            ticket.setFirstSeenAt(candidate.firstSeenAt());
            ticket.setFirstSeenSource(candidate.firstSeenSource());
        }
        boolean upgraded = candidate.severity().compareTo(before) < 0;
        if (upgraded) ticket.setSeverity(candidate.severity());
        updatePeak(ticket);
        if (earlier || upgraded) applyDueTimes(ticket, ticket.getFirstSeenAt());
        ticket.setSourceRunId(runId);
        ticket.setSourceReportId(reportId);
        ticket.setLastSeenAt(candidate.lastSeenAt());
        ticket.setEvidenceSummary(abbreviate(evidenceOf(report, candidate.key()), 12000));
        ticket.setUpdatedAt(now);
        // 信号入库时已关联并计数，核实报告只能补证。
        boolean counted = candidate.signal() != null && ticket.getId().equals(candidate.signal().relatedTicketId());
        if (tickets.mergePatrolFinding(ticket, counted ? 0 : 1) != 1) {
            throw new IllegalStateException("巡检工单已被更新，请重试");
        }
        if (upgraded) {
            if (baselineGuard != null) baselineGuard.invalidate(ticket);
            recordLog(ticket.getId(), "SEVERITY_UP", ticket.getStatus(), ticket.getStatus(), "system",
                    upgradeNote(ticket, before, now) + "，轮次 " + runId + "，发现 " + candidate.key(), now);
        }
    }

    private static void updatePeak(IterationTicketEntity ticket) {
        if (ticket.getPeakSeverity() == null || ticket.getSeverity().compareTo(ticket.getPeakSeverity()) < 0) {
            ticket.setPeakSeverity(ticket.getSeverity());
        }
    }

    private static String upgradeNote(IterationTicketEntity ticket, String before, LocalDateTime now) {
        boolean late = ticket.getAcknowledgedAt() == null && ticket.getRespondDueAt() != null
                && !ticket.getRespondDueAt().isAfter(now)
                || ticket.getResolveDueAt() != null && !ticket.getResolveDueAt().isAfter(now);
        return "巡检工单升档 " + before + " → " + ticket.getSeverity() + (late ? "（升级时已超窗）" : "");
    }

    private IterationTicketEntity createPatrolTicket(AgentRunEntity run, BusinessLineEntity line, JsonNode report,
                                                       String reportId, Candidate candidate, String agentName,
                                                       boolean seenAfterRelease, LocalDateTime now) {
        JsonNode finding = candidate.finding();
        String runId = run.id();
        String signature = candidate.signature();
        String environment = candidate.scope().environmentCode();
        IterationTicketIntroducerResponse introducer = resolveAttribution(line.getBusinessLineCode(), finding.path("introducer"));

        IterationTicketEntity entity = new IterationTicketEntity();
        entity.setTitle(requireTitle(finding.path("title").asText()));
        entity.setSeverity(finding.path("severity").asText().toUpperCase(Locale.ROOT));
        entity.setStatus(IterationTicketStateRules.PENDING_DEV);
        entity.setBusinessLineCode(line.getBusinessLineCode());
        entity.setEnvironmentCode(environment);
        entity.setSourceType(SOURCE_PATROL);
        entity.setSourceAgentId(run.agentId());
        entity.setSourceAgentName(agentName);
        entity.setSourceConversationId(run.conversationId());
        entity.setSourceRunId(run.id());
        entity.setSourceReportId(reportId);
        entity.setSignature(signature);
        entity.setProblemSummary(abbreviate(trimToNull(finding.path("trigger").asText()), 4000));
        entity.setEvidenceSummary(abbreviate(trimToNull(evidenceOf(report, finding.path("key").asText())), 12000));
        entity.setRootCause(abbreviate(trimToNull(finding.path("analysis").asText()), 4000));
        entity.setFixSuggestion(abbreviate(trimToNull(finding.path("recommendation").asText()), 4000));
        entity.setOccurrenceCount(1);
        entity.setFirstSeenAt(candidate.firstSeenAt());
        entity.setFirstSeenSource(candidate.firstSeenSource());
        entity.setInitialSeverity(entity.getSeverity());
        entity.setPeakSeverity(entity.getSeverity());
        entity.setLastSeenAt(candidate.lastSeenAt());
        entity.setIntroducerJson(introducer == null ? null : json.writeValueAsString(introducer));
        entity.setDevOwner(introducer == null ? null : introducer.matchedUserName());
        entity.setRepoName(abbreviate(introducer == null ? null : introducer.repository(), 200));
        entity.setSystemName(resolveChatSystemName(null, entity.getRepoName(), line.getBusinessLineCode()));
        entity.setCreatedBy(run.requestedBy());
        entity.setVersion(0L);
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);

        insertWithGeneratedTicketNo(entity);
        recordLog(entity.getId(), "CREATE", null, entity.getStatus(), run.requestedBy(),
                "数字员工「" + agentName + "」巡检报告自动建单" + (seenAfterRelease ? "（上线后再次发现）" : "")
                        + attributionNote(introducer), now);
        if (introducer != null && introducer.matchedUserName() != null) {
            afterCommit(() -> notifyAssignee(introducer.matchedUserName(), run.requestedBy(), entity, "巡检自动建单并指派给你",
                    "数字员工「" + agentName + "」巡检发现的问题已自动建单，疑似由你提交的代码引入，请及时跟进。"));
        }
        return entity;
    }

    /**
     * 问题引入人：线索带提交时经 GitLab 复核真实作者与提交时间（复核成功记 VERIFIED，否则保留报告值记 REPORTED），
     * 再按作者对 WorkHub 账号；对上则带出账号名。没有线索返回 null。GitLab 故障不影响建单，只降级为「待确认」。
     */
    private IterationTicketIntroducerResponse resolveAttribution(String businessLineCode, JsonNode introducer) {
        if (introducer == null || !introducer.isObject()) return null;
        String repository = abbreviate(trimToNull(text(introducer, "repository")), 200);
        String commit = trimToNull(text(introducer, "commit"));
        String committedAt = abbreviate(trimToNull(text(introducer, "committedAt")), 40);
        String authorName = abbreviate(trimToNull(text(introducer, "authorName")), 128);
        String authorEmail = abbreviate(trimToNull(text(introducer, "authorEmail")), 128);
        String status = "REPORTED";
        if (commit != null && blame != null) {
            try {
                var verified = blame.commitAuthor(businessLineCode, repository, commit);
                if (verified.isPresent()) {
                    commit = verified.get().id();
                    committedAt = abbreviate(verified.get().committedAt(), 40);
                    authorName = abbreviate(verified.get().authorName(), 128);
                    authorEmail = abbreviate(verified.get().authorEmail(), 128);
                    status = "VERIFIED";
                }
            } catch (RuntimeException ex) {
                log.warn("Commit verification failed; keep the author reported by the employee. businessLineCode={}, repository={}, reason={}",
                        businessLineCode, repository, ex.getMessage());
            }
        }
        if (commit == null && authorName == null && authorEmail == null) status = "NONE";

        String matchedUserName = null;
        String matchedDisplayName = null;
        if ((authorName != null || authorEmail != null) && accountMatcher != null) {
            try {
                var matched = accountMatcher.match(authorName, authorEmail, businessLineCode);
                if (matched.isPresent()) {
                    matchedUserName = matched.get().userName();
                    matchedDisplayName = matched.get().displayName();
                }
            } catch (RuntimeException ex) {
                log.warn("Developer account match failed; ticket stays unassigned. businessLineCode={}, author={}, reason={}",
                        businessLineCode, authorName, ex.getMessage());
            }
        }
        return new IterationTicketIntroducerResponse(repository,
                abbreviate(trimToNull(text(introducer, "file")), 500),
                introducer.path("line").isIntegralNumber() ? introducer.path("line").asInt() : null,
                commit, committedAt, authorName, authorEmail,
                abbreviate(trimToNull(text(introducer, "relatedRequirement")), 200),
                trimToNull(text(introducer, "basis")), status, matchedUserName, matchedDisplayName);
    }

    /** 挂在该问题上的证据（source：result 逐条）。 */
    private static String evidenceOf(JsonNode report, String findingKey) {
        StringBuilder evidence = new StringBuilder();
        for (JsonNode item : report.path("evidence")) {
            if ("FINDING".equals(item.path("targetType").asText()) && findingKey.equals(item.path("targetKey").asText())) {
                if (!evidence.isEmpty()) evidence.append('\n');
                evidence.append(item.path("source").asText()).append("：").append(item.path("result").asText());
            }
        }
        return evidence.toString();
    }

    private static String attributionNote(IterationTicketIntroducerResponse introducer) {
        if (introducer == null || introducer.authorName() == null && introducer.authorEmail() == null) return "";
        String author = introducer.authorName() != null ? introducer.authorName() : introducer.authorEmail();
        if (introducer.matchedUserName() != null) {
            String display = introducer.matchedDisplayName() == null || introducer.matchedDisplayName().equals(author)
                    ? introducer.matchedUserName() : introducer.matchedDisplayName();
            return "；疑似引入人 " + author + "，已指派给 " + display;
        }
        return "；疑似引入人 " + author + "（未对上账号，待人工指派）";
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isString() && !value.asText().isBlank() ? value.asText().trim() : null;
    }

    /** 数字员工会话内只读列出相关迭代工单（list_issues）。 */
    public List<IterationTicketResponse> listForChatRun(AgentRunEntity run, String scope, String status) {
        String normalizedScope = scope == null || scope.isBlank() ? "agent" : scope.trim().toLowerCase(Locale.ROOT);
        String st = trimToNull(status);
        List<IterationTicketEntity> rows = switch (normalizedScope) {
            case "conversation" -> tickets.listForAgent(null, run.conversationId(), null, st, 50);
            case "business_line" -> {
                AgentRunSpec spec = parseRunSpec(run);
                String bl = spec.scopes() != null && spec.scopes().size() == 1 ? spec.scopes().getFirst().businessLineCode() : null;
                yield tickets.listForAgent(bl == null ? run.agentId() : null, null, bl, st, 50);
            }
            default -> tickets.listForAgent(run.agentId(), null, null, st, 50);
        };
        Map<String, String> lineNames = businessLineNameMap();
        var finished = finishedAssessments(rows);
        return rows.stream().map(row -> toResponse(row, lineNames, List.of(), finished)).toList();
    }

    /** 编辑工单基础信息、问题分析与各阶段协作字段（乐观锁校验）。 */
    @Transactional
    public IterationTicketResponse update(Long id, IterationTicketUpdateRequest req, String operator) {
        IterationTicketEntity ticket = requireLockedTicket(id, req.expectedVersion());
        if (IterationTicketStateRules.isTerminal(ticket.getStatus())) {
            throw new IllegalArgumentException("已上线工单为终态，不允许修改");
        }
        if (ticket.getAssessmentId() != null && (req.severity() != null && !req.severity().equals(ticket.getSeverity())
                || req.environmentCode() != null && !req.environmentCode().equalsIgnoreCase(ticket.getEnvironmentCode())
                || req.evidenceSummary() != null && !Objects.equals(trimToNull(req.evidenceSummary()), ticket.getEvidenceSummary()))) {
            if (patrolAudit != null) patrolAudit.denied(operator, "EDIT", ticket.getAssessmentId(), "demand:ticket:operate");
            throw new org.springframework.security.access.AccessDeniedException("受管工单的等级、范围及证据须通过处置动作修改");
        }
        String previousSeverity = ticket.getSeverity();
        String previousEnvironment = ticket.getEnvironmentCode();
        if (req.title() != null) ticket.setTitle(requireTitle(req.title()));
        if (req.severity() != null) ticket.setSeverity(normalizeSeverity(req.severity(), ticket.getSeverity()));
        if (req.environmentCode() != null && !req.environmentCode().isBlank()) {
            ticket.setEnvironmentCode(req.environmentCode().trim().toUpperCase(Locale.ROOT));
        }
        if (req.systemName() != null) ticket.setSystemName(abbreviate(trimToNull(req.systemName()), 128));
        if (req.problemSummary() != null) ticket.setProblemSummary(trimToNull(req.problemSummary()));
        if (req.evidenceSummary() != null) ticket.setEvidenceSummary(trimToNull(req.evidenceSummary()));
        if (req.rootCause() != null) ticket.setRootCause(trimToNull(req.rootCause()));
        if (req.fixSuggestion() != null) ticket.setFixSuggestion(trimToNull(req.fixSuggestion()));
        if (req.devOwner() != null) ticket.setDevOwner(trimToNull(req.devOwner()));
        if (req.testOwner() != null) ticket.setTestOwner(trimToNull(req.testOwner()));
        if (req.acceptanceOwner() != null) ticket.setAcceptanceOwner(trimToNull(req.acceptanceOwner()));
        if (req.releaseOwner() != null) ticket.setReleaseOwner(trimToNull(req.releaseOwner()));
        if (req.repoName() != null) ticket.setRepoName(trimToNull(req.repoName()));
        if (req.branchName() != null) ticket.setBranchName(trimToNull(req.branchName()));
        if (req.commitSha() != null) ticket.setCommitSha(trimToNull(req.commitSha()));
        if (req.mrUrl() != null) ticket.setMrUrl(trimToNull(req.mrUrl()));
        if (req.devSummary() != null) ticket.setDevSummary(trimToNull(req.devSummary()));
        if (req.testEnvCode() != null) ticket.setTestEnvCode(upperOrNull(req.testEnvCode()));
        if (req.testSummary() != null) ticket.setTestSummary(trimToNull(req.testSummary()));
        if (req.acceptanceSummary() != null) ticket.setAcceptanceSummary(trimToNull(req.acceptanceSummary()));
        if (req.releaseVersion() != null) ticket.setReleaseVersion(trimToNull(req.releaseVersion()));
        if (req.releaseSummary() != null) ticket.setReleaseSummary(trimToNull(req.releaseSummary()));

        LocalDateTime now = now();
        boolean changeLevel = !previousSeverity.equals(ticket.getSeverity());
        boolean changeEnvironment = !Objects.equals(previousEnvironment, ticket.getEnvironmentCode());
        boolean patrol = ticket.trackedPatrol();
        if (patrol && changeLevel && ticket.getSeverity().compareTo(previousSeverity) > 0) {
            throw new IllegalArgumentException("巡检工单降级需要复核，不能直接修改");
        }
        if (patrol && changeEnvironment) {
            var line = requireEnabledBusinessLine(ticket.getBusinessLineCode());
            if (!parseEnvironments(line.getSupportedEnvironments()).contains(ticket.getEnvironmentCode())) {
                throw new IllegalArgumentException("业务线不支持所选环境");
            }
            var other = tickets.lockPatrolBySignature(ticket.getBusinessLineCode(), ticket.getEnvironmentCode(), ticket.getSignature());
            if (other != null && !Set.of(IterationTicketStateRules.RELEASED, IterationTicketStateRules.CLOSED).contains(other.getStatus())) {
                throw new IllegalArgumentException("目标环境已有同签名活动巡检工单");
            }
        }
        if (patrol && changeLevel) updatePeak(ticket);
        if (changeLevel || changeEnvironment) {
            requireWritableLevel(ticket.getSeverity(), ticket.getBusinessLineCode(), ticket.getEnvironmentCode());
            applyDueTimes(ticket, now);
        }
        ticket.setUpdatedAt(now);
        persistUpdated(ticket);
        recordLog(ticket.getId(), patrol && changeLevel ? "SEVERITY_UP" : "UPDATE", ticket.getStatus(), ticket.getStatus(),
                operator, patrol && changeLevel ? upgradeNote(ticket, previousSeverity, now) : "更新工单信息", now);
        return detail(ticket.getId());
    }

    /** 提测前主动执行一轮 AI 提测审核（当用户勾选开启 AI 提测审核时由前端调用）。 */
    @Transactional
    public IterationTicketResponse runSubmitTestReview(Long id, long expectedVersion, String operator) {
        IterationTicketEntity ticket = requireLockedTicket(id, expectedVersion);
        if (!Set.of(IterationTicketStateRules.DEVELOPING, IterationTicketStateRules.DEVELOPMENT_COMPLETED).contains(ticket.getStatus())) {
            throw new IllegalArgumentException("仅「开发中」或「开发完成」阶段可执行提测 AI 审核");
        }
        var outcome = automation.runSubmitTestAiReview(ticket);
        LocalDateTime now = now();
        ticket.setAutoTestReviewEnabled(true);
        ticket.setAiReviewStatus(outcome.status());
        ticket.setAiReviewSummary(outcome.summary());
        ticket.setAiReviewFindingsJson(outcome.findingsJson());
        ticket.setUpdatedAt(now);
        persistUpdated(ticket);
        recordLog(ticket.getId(), "AI_REVIEW", ticket.getStatus(), ticket.getStatus(), operator,
                "执行提测 AI 审核：" + outcome.status() + " · " + abbreviate(outcome.summary(), 200), now);
        return detail(ticket.getId());
    }

    /** 交付独立流转。只有处置已经结束，才允许另行关闭无需发布的交付单。误关重开仍须在处置侧复核。 */
    private Set<Long> finishedAssessments(List<IterationTicketEntity> rows) {
        var ids = rows.stream().filter(row -> row.getAssessmentId() != null).map(IterationTicketEntity::getId).toList();
        return ids.isEmpty() ? Set.of() : Set.copyOf(tickets.finishedAssessments(ids));
    }

    private static boolean allowedForAssessment(IterationTicketEntity ticket, String action, Set<Long> finished) {
        return ticket.getAssessmentId() == null || !"REOPEN".equals(action)
                && (!"CLOSE".equals(action) || finished.contains(ticket.getId()));
    }

    /** 统一阶段流转（开发/测试/验收/上线 + 回退/打回/关闭/重开；所有自动开关默认关闭）。 */
    @Transactional
    public IterationTicketResponse transition(Long id, IterationTicketTransitionRequest req, String operator) {
        IterationTicketEntity ticket = requireLockedTicket(id, req.expectedVersion());
        String fromStatus = ticket.getStatus();
        String action = req.action().trim().toUpperCase(Locale.ROOT);
        if (ticket.getAssessmentId() != null && ("REOPEN".equals(action)
                || "CLOSE".equals(action) && !allowedForAssessment(ticket, action, finishedAssessments(List.of(ticket))))) {
            if (patrolAudit != null) patrolAudit.denied(operator, action, ticket.getAssessmentId(), "demand:ticket:operate");
            throw new org.springframework.security.access.AccessDeniedException("受管工单请通过巡检处置结案或重开");
        }
        String nextStatus = IterationTicketStateRules.resolveNextStatus(
                fromStatus, action, req.targetStatus(), ticket.getDevCompletedAt() != null);
        LocalDateTime now = now();
        String logAction = "TRANSITION";
        StringBuilder logNote = new StringBuilder();

        // 通用可选负责人与字段回填
        if (req.devOwner() != null) ticket.setDevOwner(trimToNull(req.devOwner()));
        if (req.testOwner() != null) ticket.setTestOwner(trimToNull(req.testOwner()));
        if (req.acceptanceOwner() != null) ticket.setAcceptanceOwner(trimToNull(req.acceptanceOwner()));
        if (req.releaseOwner() != null) ticket.setReleaseOwner(trimToNull(req.releaseOwner()));
        if (req.repoName() != null) ticket.setRepoName(trimToNull(req.repoName()));
        if (req.branchName() != null) ticket.setBranchName(trimToNull(req.branchName()));
        if (req.commitSha() != null) ticket.setCommitSha(trimToNull(req.commitSha()));
        if (req.mrUrl() != null) ticket.setMrUrl(trimToNull(req.mrUrl()));
        if (req.devSummary() != null) ticket.setDevSummary(trimToNull(req.devSummary()));

        switch (action) {
            case IterationTicketStateRules.ACTION_START_DEV -> {
                if (ticket.getDevOwner() == null) ticket.setDevOwner(operator);
                boolean autoDev = Boolean.TRUE.equals(req.autoAiDev());
                ticket.setAutoDevEnabled(autoDev);
                if (autoDev) {
                    var launch = automation.startAiDevelopment(ticket, req.devAgentId(), req.note(), operator);
                    ticket.setDevAgentId(launch.agentId());
                    ticket.setDevConversationId(launch.conversationId());
                    ticket.setDevAiStatus("RUNNING");
                    logNote.append("开始开发（已开启自动 AI 开发，分支 ").append(launch.branchName()).append("）");
                } else {
                    logNote.append("开始开发（手工模式）");
                }
            }
            case IterationTicketStateRules.ACTION_MARK_DEV_COMPLETED -> {
                ticket.setDevCompletedAt(now);
                logNote.append("标记开发完成");
            }
            case IterationTicketStateRules.ACTION_SUBMIT_TEST -> {
                String testEnv = upperOrNull(req.testEnvCode());
                if (testEnv == null) testEnv = "TEST";
                if ("PROD".equals(testEnv)) {
                    throw new IllegalArgumentException("提测环境不能选择生产环境 PROD");
                }
                ticket.setTestEnvCode(testEnv);
                if (ticket.getTestOwner() == null) {
                    throw new IllegalArgumentException("提交测试时请选择测试负责人");
                }
                boolean autoReview = Boolean.TRUE.equals(req.autoAiReview());
                boolean autoZentao = Boolean.TRUE.equals(req.autoCreateZentao());
                boolean autoJenkins = Boolean.TRUE.equals(req.autoTriggerJenkins());
                ticket.setAutoTestReviewEnabled(autoReview);
                ticket.setAutoZentaoEnabled(autoZentao);
                ticket.setAutoJenkinsEnabled(autoJenkins);
                if (autoReview) {
                    if ("FAILED".equals(ticket.getAiReviewStatus()) && !Boolean.TRUE.equals(req.forceConfirm())) {
                        throw new IllegalArgumentException("提测 AI 审核未通过，请处理缺陷后重审，或勾选强制提测，或关闭 AI 提测审核");
                    }
                    if (!"PASSED".equals(ticket.getAiReviewStatus()) && !Boolean.TRUE.equals(req.forceConfirm())) {
                        var outcome = automation.runSubmitTestAiReview(ticket);
                        ticket.setAiReviewStatus(outcome.status());
                        ticket.setAiReviewSummary(outcome.summary());
                        ticket.setAiReviewFindingsJson(outcome.findingsJson());
                        if ("FAILED".equals(outcome.status())) {
                            throw new IllegalArgumentException("AI 提测审核未通过：" + outcome.summary() + "（如需跳过请关闭 AI 审核或勾选强制提测）");
                        }
                    }
                }
                if (autoZentao) {
                    var zentaoTask = automation.createZentaoTestTask(ticket, ticket.getTestOwner(), req.zentaoUrl());
                    ticket.setZentaoTestTaskNo(zentaoTask.taskNo());
                    ticket.setZentaoTestTaskUrl(zentaoTask.url());
                }
                if (autoJenkins) {
                    var jk = automation.triggerJenkinsTestBuild(ticket, req.jenkinsBindingId(), testEnv);
                    ticket.setJenkinsJobName(jk.jobName());
                    ticket.setJenkinsBuildUrl(jk.buildUrl());
                    ticket.setJenkinsBuildStatus(jk.buildStatus());
                }
                if (ticket.getDevCompletedAt() == null) ticket.setDevCompletedAt(now);
                // 打回原因已保存在 REJECT 日志。重提测时不能把该原因作为新一轮的测试结论。
                if ("FAIL".equals(ticket.getTestResult())) ticket.setTestSummary(null);
                ticket.setTestResult(null);
                logNote.append("提交测试（环境 ").append(testEnv)
                        .append(autoReview || autoZentao || autoJenkins ? "，启用自动化：" : "，纯手工提测");
                if (autoReview) logNote.append("AI审核 ");
                if (autoZentao) logNote.append("禅道测试单 ");
                if (autoJenkins) logNote.append("Jenkins构建 ");
                logNote.append(")");
            }
            case IterationTicketStateRules.ACTION_TEST_PASS -> {
                ticket.setTestResult("PASS");
                if (req.testSummary() != null || "FAIL".equals(ticket.getAcceptanceResult())) {
                    ticket.setTestSummary(trimToNull(req.testSummary()));
                }
                ticket.setTestedAt(now);
                boolean autoAccept = Boolean.TRUE.equals(req.autoAiAcceptance());
                ticket.setAutoAcceptanceEnabled(autoAccept);
                if (autoAccept) {
                    var launch = automation.startAiAcceptanceCheck(ticket, req.acceptanceAgentId(), req.note(), operator);
                    ticket.setAcceptanceAgentId(launch.agentId());
                    ticket.setAcceptanceConversationId(launch.conversationId());
                    logNote.append("测试通过，进入待验收（已开启 AI 验收核查）");
                } else {
                    logNote.append("测试通过，进入待验收（手工验收）");
                }
            }
            case IterationTicketStateRules.ACTION_TEST_REJECT -> {
                String reason = requireNote(req.note(), "测试打回必须填写打回原因");
                ticket.setTestResult("FAIL");
                ticket.setTestSummary(reason);
                logAction = "REJECT";
                logNote.append("测试不通过打回开发：").append(reason);
            }
            case IterationTicketStateRules.ACTION_ACCEPT_PASS -> {
                // 空意见也不能隐式沿用上一次的验收打回原因。首轮已保存的草稿仍可沿用。
                if (req.acceptanceSummary() != null || "FAIL".equals(ticket.getAcceptanceResult())) {
                    ticket.setAcceptanceSummary(trimToNull(req.acceptanceSummary()));
                }
                ticket.setAcceptanceResult("PASS");
                ticket.setAcceptedAt(now);
                logNote.append("验收通过，进入待上线");
            }
            case IterationTicketStateRules.ACTION_ACCEPT_REJECT -> {
                String reason = requireNote(req.note(), "验收打回必须填写打回原因");
                ticket.setAcceptanceResult("FAIL");
                ticket.setAcceptanceSummary(reason);
                logAction = "REJECT";
                logNote.append("验收不通过打回至「").append(IterationTicketStateRules.label(nextStatus)).append("」：").append(reason);
            }
            case IterationTicketStateRules.ACTION_RELEASE_DONE -> {
                if (req.releaseVersion() != null) ticket.setReleaseVersion(trimToNull(req.releaseVersion()));
                if (req.releaseSummary() != null) ticket.setReleaseSummary(trimToNull(req.releaseSummary()));
                ticket.setReleasedAt(now);
                boolean autoVerify = Boolean.TRUE.equals(req.autoPostReleaseCheck());
                ticket.setAutoReleaseCheckEnabled(autoVerify);
                if (autoVerify) {
                    var launch = automation.startPostReleaseCheck(ticket, req.releaseCheckAgentId(), req.note(), operator);
                    ticket.setReleaseCheckAgentId(launch.agentId());
                    ticket.setReleaseCheckConversationId(launch.conversationId());
                    logNote.append("确认上线完成（已开启上线后 AI 生产复查）");
                } else {
                    logNote.append("确认上线完成（手工模式）");
                }
            }
            case IterationTicketStateRules.ACTION_ROLLBACK_STAGE -> {
                String reason = requireNote(req.note(), "回退上一阶段必须填写回退原因");
                logAction = "ROLLBACK";
                logNote.append("回退至「").append(IterationTicketStateRules.label(nextStatus)).append("」（不触发自动化）：").append(reason);
            }
            case IterationTicketStateRules.ACTION_CLOSE -> {
                String reason = requireNote(req.note(), "关闭工单必须填写关闭原因");
                ticket.setClosedReason(reason);
                ticket.setClosedAt(now);
                logAction = "CLOSE";
                logNote.append("终止关闭：").append(reason);
            }
            case IterationTicketStateRules.ACTION_REOPEN -> {
                ticket.setClosedReason(null);
                ticket.setClosedAt(null);
                if (ticket.trackedPatrol()) {
                    var current = tickets.lockPatrolBySignature(ticket.getBusinessLineCode(), ticket.getEnvironmentCode(), ticket.getSignature());
                    if (current != null && !current.getId().equals(ticket.getId()) && !Set.of(IterationTicketStateRules.RELEASED, IterationTicketStateRules.CLOSED).contains(current.getStatus())) {
                        throw new IllegalArgumentException("已有同签名活动巡检工单，不能重复打开");
                    }
                } else {
                    ticket.setAcknowledgedAt(null);
                    ticket.setAcknowledgedBy(null);
                }
                applyDueTimes(ticket, now);
                logAction = "REOPEN";
                logNote.append("重新打开工单");
            }
            default -> { }
        }

        if (req.note() != null && !req.note().isBlank() && logNote.indexOf(req.note().trim()) < 0) {
            logNote.append("；备注：").append(req.note().trim());
        }
        ticket.setStatus(nextStatus);
        ticket.setUpdatedAt(now);
        persistUpdated(ticket);
        if (IterationTicketStateRules.ACTION_REOPEN.equals(action) && !ticket.trackedPatrol()) tickets.resetEscalation(ticket.getId());
        recordLog(ticket.getId(), logAction, fromStatus, nextStatus, operator, logNote.toString(), now);
        notifyStageTransition(ticket, action, nextStatus, operator);
        // REQ-8537152e：进入待上线、已上线起复查，关闭后起草应检项的提议。等流转提交之后再做，起不来也不影响这次流转
        if (ticketRecheck != null && (TicketRecheckService.isTrigger(nextStatus) || IterationTicketStateRules.CLOSED.equals(nextStatus))) {
            Long ticketId = ticket.getId();
            String status = nextStatus;
            afterCommit(() -> {
                try {
                    ticketRecheck.onTransitioned(ticketId, status);
                } catch (RuntimeException ex) {
                    // 流转已经提交：复查或回流出任何错都不能让这次流转看起来失败了
                    log.warn("Ticket recheck was not triggered after the transition. ticketId={}, status={}, reason={}",
                            ticketId, status, ex.getMessage());
                }
            });
        }
        return detail(ticket.getId());
    }

    /**
     * 事务提交之后执行；没有事务（比如单测里直接调用）时就地执行。
     * 提交回调里原事务的资源还没释放：就地做的话，这里发起的数据库访问会挂在已经提交的事务上，要到连接归还时才真正提交，
     * 紧接着被唤起的执行线程就读不到刚建的复查轮次。所以放到后台线程做，每一步各自提交。
     */
    private void afterCommit(Runnable action) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                if (afterCommitExecutor == null) action.run();
                else afterCommitExecutor.execute(action);
            }
        });
    }

    /**
     * REQ-8537152e：值班人或责任人确认工单。确认不改变主状态，只记录确认时间与人、停止响应超时的升级；
     * 重复确认或工单已关闭时直接返回当前详情。
     */
    @Transactional
    public IterationTicketResponse acknowledgeManaged(Long id, TicketAcknowledgementRequest body, String operator) {
        var ticket = requireTicket(id);
        if (ticket.getAssessmentId() == null) return acknowledge(id, body.expectedVersion(), operator);
        var command = json.createObjectNode().put("action", "ACK").put("requestId", body.requestId())
                .put("ticketVersion", body.expectedVersion()).put("expectedVersion", body.assessmentVersion())
                .put("nextAction", body.nextAction()).put("nextUpdateAt", body.nextUpdateAt() == null ? null : body.nextUpdateAt().toString());
        handling.executeForTicket(ticket.getAssessmentId(), id, cn.aslight.workhub.service.ops.grading.PatrolAction.parse(command), operator);
        return detail(id);
    }

    @Transactional
    public IterationTicketResponse acknowledge(Long id, long expectedVersion, String operator) {
        IterationTicketEntity ticket = requireLockedTicket(id, expectedVersion);
        if (ticket.getAssessmentId() != null) throw new IllegalArgumentException("受管工单须同时填写下一步和更新时间");
        if (ticket.getAcknowledgedAt() != null || IterationTicketStateRules.CLOSED.equals(ticket.getStatus())) {
            return detail(ticket.getId());
        }
        LocalDateTime now = now();
        ticket.setAcknowledgedAt(now);
        ticket.setAcknowledgedBy(operator);
        ticket.setUpdatedAt(now);
        persistUpdated(ticket);
        recordLog(ticket.getId(), TicketSlaService.ACTION_ACKNOWLEDGE, ticket.getStatus(), ticket.getStatus(), operator,
                "确认工单", now);
        return detail(ticket.getId());
    }

    /** 在工单详情页手动补触发某环节的 AI 自动化（开发 / 验收核查 / 上线后复查）。 */
    @Transactional
    public IterationTicketResponse triggerAiStage(Long id, IterationTicketAiTriggerRequest req, String operator) {
        IterationTicketEntity ticket = requireLockedTicket(id, req.expectedVersion());
        String stage = req.stage().trim().toUpperCase(Locale.ROOT);
        if (req.branchName() != null && !req.branchName().isBlank()) {
            ticket.setBranchName(req.branchName().trim());
        }
        LocalDateTime now = now();
        String fromStatus = ticket.getStatus();
        switch (stage) {
            case "DEV" -> {
                if (!Set.of(IterationTicketStateRules.PENDING_DEV, IterationTicketStateRules.DEVELOPING).contains(fromStatus)) {
                    throw new IllegalArgumentException("仅「待开发」或「开发中」工单可启动 AI 开发");
                }
                var launch = automation.startAiDevelopment(ticket, req.agentId(), req.extraInstruction(), operator);
                ticket.setAutoDevEnabled(true);
                ticket.setDevAgentId(launch.agentId());
                ticket.setDevConversationId(launch.conversationId());
                ticket.setDevAiStatus("RUNNING");
                if (IterationTicketStateRules.PENDING_DEV.equals(fromStatus)) {
                    ticket.setStatus(IterationTicketStateRules.DEVELOPING);
                }
                ticket.setUpdatedAt(now);
                persistUpdated(ticket);
                recordLog(ticket.getId(), "AI_DEV_START", fromStatus, ticket.getStatus(), operator,
                        "启动数字员工协助开发（分支 " + launch.branchName() + "）", now);
            }
            case "ACCEPTANCE" -> {
                if (!IterationTicketStateRules.PENDING_ACCEPTANCE.equals(fromStatus)) {
                    throw new IllegalArgumentException("仅「待验收」工单可启动 AI 验收核查");
                }
                var launch = automation.startAiAcceptanceCheck(ticket, req.agentId(), req.extraInstruction(), operator);
                ticket.setAutoAcceptanceEnabled(true);
                ticket.setAcceptanceAgentId(launch.agentId());
                ticket.setAcceptanceConversationId(launch.conversationId());
                ticket.setUpdatedAt(now);
                persistUpdated(ticket);
                recordLog(ticket.getId(), "AI_ACCEPT_START", fromStatus, fromStatus, operator,
                        "启动数字员工执行测试环境只读验收核查", now);
            }
            case "POST_RELEASE_CHECK" -> {
                if (!IterationTicketStateRules.RELEASED.equals(fromStatus)) {
                    throw new IllegalArgumentException("仅「已上线」工单可启动上线后 AI 生产复查");
                }
                var launch = automation.startPostReleaseCheck(ticket, req.agentId(), req.extraInstruction(), operator);
                ticket.setAutoReleaseCheckEnabled(true);
                ticket.setReleaseCheckAgentId(launch.agentId());
                ticket.setReleaseCheckConversationId(launch.conversationId());
                ticket.setUpdatedAt(now);
                persistUpdated(ticket);
                recordLog(ticket.getId(), "AI_VERIFY_START", fromStatus, fromStatus, operator,
                        "启动数字员工执行上线后生产复查", now);
            }
            default -> throw new IllegalArgumentException("不支持的 AI 触发阶段: " + stage);
        }
        return detail(ticket.getId());
    }

    /** REQ-8537152e：按通报策略写响应与解决到期时间；建单、改级别或环境、重新打开时调用，没有策略时保持为空。 */
    private void applyDueTimes(IterationTicketEntity ticket, LocalDateTime from) {
        if (slaService != null) slaService.applyDueTimes(ticket, from);
    }

    private void insertWithGeneratedTicketNo(IterationTicketEntity entity) {
        // 三个建单入口共用这里：建单时按通报策略写到期时间
        if (entity.getCreatedAt() != null) applyDueTimes(entity, entity.getCreatedAt());
        insertWithNumber(tickets, entity, LocalDate.now(clock));
    }

    static void insertWithNumber(IterationTicketMapper tickets, IterationTicketEntity entity, LocalDate date) {
        String prefix = "TK-" + date.format(NO_DATE) + "-";
        for (int attempt = 0; attempt < 5; attempt++) {
            String maxNo = tickets.findMaxTicketNoByPrefix(prefix);
            int nextSeq = 1;
            if (maxNo != null && maxNo.startsWith(prefix)) {
                try {
                    nextSeq = Integer.parseInt(maxNo.substring(prefix.length())) + 1;
                } catch (NumberFormatException ignored) { }
            }
            // 同一事务快照中冲突后仍可能看到相同的 MAX，逐次尝试后续编号。
            entity.setTicketNo(prefix + String.format("%03d", nextSeq + attempt));
            try {
                tickets.insert(entity);
                return;
            } catch (DuplicateKeyException ex) {
                if (attempt == 4) throw new IllegalStateException("生成工单编号冲突，请重试", ex);
            }
        }
    }

    private void persistUpdated(IterationTicketEntity ticket) {
        if (tickets.updateWithVersion(ticket) != 1) {
            throw new IllegalStateException("工单已被其他人更新，请刷新页面后重试");
        }
        if (baselineGuard!=null) baselineGuard.invalidate(ticket);
    }

    private IterationTicketEntity requireTicket(Long id) {
        IterationTicketEntity entity = tickets.findById(id);
        if (entity == null) throw new IllegalArgumentException("迭代工单不存在: " + id);
        return entity;
    }

    private IterationTicketEntity requireLockedTicket(Long id, long expectedVersion) {
        IterationTicketEntity entity = tickets.lockById(id);
        if (entity == null) throw new IllegalArgumentException("迭代工单不存在: " + id);
        if (entity.getVersion() != expectedVersion) {
            throw new IllegalStateException("工单版本已变化，请刷新页面后重试");
        }
        return entity;
    }

    private BusinessLineEntity requireEnabledBusinessLine(String code) {
        String normalized = trimToNull(code);
        if (normalized == null) throw new IllegalArgumentException("业务线编码不能为空");
        BusinessLineEntity entity = businessLines.findByCode(normalized);
        if (entity == null || !Boolean.TRUE.equals(entity.getEnabled())) {
            throw new IllegalArgumentException("业务线不存在或未启用: " + normalized);
        }
        return entity;
    }

    private String resolveChatBusinessLine(String requested, AgentRunSpec spec) {
        String req = trimToNull(requested);
        var allowed = spec != null && spec.scopes() != null
                ? spec.scopes().stream().map(s -> s.businessLineCode()).distinct().toList() : List.<String>of();
        if (req != null) {
            if (!allowed.isEmpty() && !allowed.contains(req)) {
                throw new IllegalArgumentException("所选业务线不在本轮的业务线范围内: " + req);
            }
            return req;
        }
        if (allowed.size() == 1) return allowed.getFirst();
        throw new IllegalArgumentException("当前数字员工覆盖多个业务线，请在建单时明确指定 businessLineCode");
    }

    private String resolveChatEnvironment(String requested, String blCode, AgentRunSpec spec, BusinessLineEntity line) {
        String req = upperOrNull(requested);
        var envs = spec.scopes().stream().filter(s -> blCode.equals(s.businessLineCode()))
                .map(s -> upperOrNull(s.environmentCode())).filter(Objects::nonNull).distinct().toList();
        if (req == null && envs.size() == 1) req = envs.getFirst();
        if (req == null) throw new IllegalArgumentException("请明确指定本轮授权的 environmentCode");
        if (!envs.contains(req) || !parseEnvironments(line.getSupportedEnvironments()).contains(req)) {
            throw new IllegalArgumentException("所选环境不在本轮该业务线的授权范围内");
        }
        return req;
    }

    private String resolveChatSystemName(String requestedSystem, String repoName, String blCode) {
        String direct = trimToNull(requestedSystem);
        if (direct != null) return abbreviate(direct, 128);
        String repo = trimToNull(repoName);
        if (repo == null || involvedSystems == null) return null;
        List<ProjectInvolvedSystemEntity> selectable = involvedSystems.findSelectableByBusinessLineCode(blCode);
        if (selectable == null) return null;
        for (ProjectInvolvedSystemEntity sys : selectable) {
            if (sys.getSystemName() != null && sys.getSystemName().equalsIgnoreCase(repo)) {
                return abbreviate(sys.getSystemName().trim(), 128);
            }
        }
        return null;
    }

    private AgentRunSpec parseRunSpec(AgentRunEntity run) {
        if (run == null || run.specificationJson() == null || run.specificationJson().isBlank()) {
            return new AgentRunSpec("", List.of());
        }
        try {
            return json.readValue(run.specificationJson(), AgentRunSpec.class);
        } catch (RuntimeException ex) {
            return new AgentRunSpec("", List.of());
        }
    }

    private String findLatestReportId(String runId) {
        if (reports == null || runId == null) return null;
        try {
            var report = reports.find(runId);
            return report == null ? null : report.id();
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private void recordLog(Long ticketId, String actionType, String from, String to, String operator, String note, LocalDateTime now) {
        logs.insert(new IterationTicketLogEntity(null, ticketId, actionType, from, to, operator, note, now));
    }

    private void notifyStageTransition(IterationTicketEntity ticket, String action, String nextStatus, String operator) {
        String targetUser = switch (nextStatus) {
            case IterationTicketStateRules.DEVELOPING -> ticket.getDevOwner();
            case IterationTicketStateRules.TESTING -> ticket.getTestOwner();
            case IterationTicketStateRules.PENDING_ACCEPTANCE -> ticket.getAcceptanceOwner();
            case IterationTicketStateRules.PENDING_RELEASE -> ticket.getReleaseOwner();
            case IterationTicketStateRules.RELEASED -> ticket.getCreatedBy();
            default -> null;
        };
        notifyAssignee(targetUser, operator, ticket,
                "状态更新为「" + IterationTicketStateRules.label(nextStatus) + "」",
                operator + " 执行了 " + action + "，工单当前进入「" + IterationTicketStateRules.label(nextStatus) + "」。");
    }

    private void notifyAssignee(String recipient, String operator, IterationTicketEntity ticket, String titleSuffix, String content) {
        if (notifications == null || recipient == null || recipient.isBlank() || recipient.equals(operator)) return;
        try {
            notifications.createSystemNotification(recipient, "ITERATION_TICKET",
                    "[迭代工单] " + ticket.getTicketNo() + " " + titleSuffix,
                    ticket.getTitle() + "：" + content,
                    ticket.getBusinessLineCode(), ticket.getEnvironmentCode(),
                    "ITERATION_TICKET:" + ticket.getId() + ":" + ticket.getStatus() + ":" + ticket.getVersion());
        } catch (RuntimeException ex) {
            log.warn("Failed to notify ticket assignee. ticketId={}, recipient={}, reason={}", ticket.getId(), recipient, ex.getMessage());
            return;
        }
        // REQ-8537152e：通报策略含企微时，同一条提醒补发到企微机器人；失败只记日志。
        if (slaService != null) {
            try {
                slaService.sendTicketWecom(ticket, "[迭代工单] " + ticket.getTicketNo() + " " + titleSuffix, content);
            } catch (RuntimeException ex) {
                log.warn("Failed to send ticket wecom notice. ticketId={}, reason={}", ticket.getId(), ex.getMessage());
            }
        }
    }

    private Map<String, String> businessLineNameMap() {
        Map<String, String> map = new HashMap<>();
        for (BusinessLineEntity bl : businessLines.findAll(null)) {
            map.put(bl.getBusinessLineCode(), bl.getBusinessLineName());
        }
        return map;
    }

    private IterationTicketResponse toResponse(IterationTicketEntity e, Map<String, String> lineNames,
                                               List<IterationTicketLogEntity> logEntities, Set<Long> finished) {
        List<IterationTicketResponse.LogItem> logItems = logEntities.stream()
                .map(l -> new IterationTicketResponse.LogItem(l.id(), l.actionType(), l.fromStatus(), l.toStatus(),
                        l.operatorUserName(), l.note(), l.createdAt()))
                .toList();
        return new IterationTicketResponse(
                e.getId(), e.getTicketNo(), e.getTitle(), e.getSeverity(), e.getStatus(),
                IterationTicketStateRules.label(e.getStatus()),
                e.getBusinessLineCode(), lineNames.getOrDefault(e.getBusinessLineCode(), e.getBusinessLineCode()),
                e.getEnvironmentCode(), e.getSystemName(), e.getSourceType(), e.getSourceAgentId(), e.getSourceAgentName(),
                e.getSourceConversationId(), e.getSourceRunId(), e.getSourceReportId(), e.getSignature(),
                e.getProblemSummary(), e.getEvidenceSummary(), e.getRootCause(), e.getFixSuggestion(),
                e.getDevOwner(), e.getTestOwner(), e.getAcceptanceOwner(), e.getReleaseOwner(),
                e.isAutoDevEnabled(), e.getRepoName(), e.getBranchName(), e.getCommitSha(), e.getMrUrl(), e.getDevSummary(),
                e.getDevAgentId(), e.getDevConversationId(), e.getDevAiStatus(), e.getDevCompletedAt(),
                e.getTestEnvCode(), e.isAutoTestReviewEnabled(), e.getAiReviewStatus(), e.getAiReviewSummary(), e.getAiReviewFindingsJson(),
                e.isAutoZentaoEnabled(), e.getZentaoTestTaskNo(), e.getZentaoTestTaskUrl(),
                e.isAutoJenkinsEnabled(), e.getJenkinsJobName(), e.getJenkinsBuildUrl(), e.getJenkinsBuildStatus(),
                e.getTestResult(), e.getTestSummary(), e.getTestedAt(),
                e.isAutoAcceptanceEnabled(), e.getAcceptanceAgentId(), e.getAcceptanceConversationId(),
                e.getAcceptanceResult(), e.getAcceptanceSummary(), e.getAcceptedAt(),
                e.isAutoReleaseCheckEnabled(), e.getReleaseVersion(), e.getReleaseSummary(), e.getReleasedAt(),
                e.getReleaseCheckAgentId(), e.getReleaseCheckConversationId(),
                e.getClosedReason(), e.getCreatedBy(), e.getVersion(), e.getCreatedAt(), e.getUpdatedAt(),
                e.getOccurrenceCount(), e.getLastSeenAt(), toIntroducer(e.getIntroducerJson()),
                IterationTicketStateRules.allowedActions(e.getStatus()).stream()
                        .filter(action -> allowedForAssessment(e, action, finished)).toList(), logItems,
                new TicketSlaInfo(e.getAcknowledgedAt(), e.getAcknowledgedBy(), e.getRespondDueAt(), e.getResolveDueAt(),
                        e.getEscalationLevel(), e.getLastEscalatedAt(), e.getClosedAt(),
                        e.trackedPatrol() && e.getFirstSeenAt() == null ? e.getCreatedAt() : e.getFirstSeenAt(),
                        e.trackedPatrol() && e.getFirstSeenAt() == null ? "CREATED_AT" : e.getFirstSeenSource(),
                        e.getInitialSeverity(), e.trackedPatrol() && e.getPeakSeverity() == null ? e.getSeverity() : e.getPeakSeverity(), e.getAssessmentId()));
    }

    private IterationTicketIntroducerResponse toIntroducer(String stored) {
        if (stored == null || stored.isBlank()) return null;
        try {
            return json.readValue(stored, IterationTicketIntroducerResponse.class);
        } catch (RuntimeException ex) {
            log.warn("Stored introducer of ticket cannot be parsed. reason={}", ex.getMessage());
            return null;
        }
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    private static String requireTitle(String title) {
        String safe = trimToNull(title);
        if (safe == null) throw new IllegalArgumentException("工单标题不能为空");
        return safe.length() > 300 ? safe.substring(0, 300) : safe;
    }

    private static String normalizeSeverity(String severity, String fallback) {
        String normalized = upperOrNull(severity);
        if (normalized == null) normalized = fallback;
        if (normalized == null || !SEVERITIES.contains(normalized)) {
            throw new IllegalArgumentException("严重级别必须为 P0 至 P3");
        }
        return normalized;
    }

    private static String normalizeEnvironment(String env, BusinessLineEntity line) {
        String upper = upperOrNull(env);
        if (upper != null) return upper;
        List<String> envs = parseEnvironments(line.getSupportedEnvironments());
        return envs.contains("PROD") ? "PROD" : (envs.isEmpty() ? "PROD" : envs.getFirst());
    }

    private static List<String> parseEnvironments(String raw) {
        if (raw == null || raw.isBlank()) return List.of("PROD", "TEST");
        return Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(s -> s.toUpperCase(Locale.ROOT))
                .distinct().toList();
    }

    private static String requireNote(String note, String message) {
        String trimmed = trimToNull(note);
        if (trimmed == null) throw new IllegalArgumentException(message);
        return trimmed;
    }

    private static String trimToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static String upperOrNull(String value) {
        String trimmed = trimToNull(value);
        return trimmed == null ? null : trimmed.toUpperCase(Locale.ROOT);
    }

    private static String abbreviate(String value, int max) {
        if (value == null) return null;
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }
}
