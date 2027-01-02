package cn.aslight.workhub.service.ticket;

import cn.aslight.workhub.model.ops.grading.PatrolAssessment;
import cn.aslight.workhub.model.ops.grading.PatrolAttempt;
import cn.aslight.workhub.service.ops.grading.PatrolRechecks;
import cn.aslight.workhub.model.project.BusinessLineLabels;
import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.agent.AgentOrgRelationMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketLogMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketMapper;
import cn.aslight.workhub.dao.ticket.TicketRecheckMapper;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentOrgRelationEntity;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.agent.AgentRunSpec;
import cn.aslight.workhub.service.agent.FindingDecision;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.model.ops.signal.PatrolRequiredCheckEntity;
import cn.aslight.workhub.model.ticket.IterationTicketEntity;
import cn.aslight.workhub.model.ticket.IterationTicketLogEntity;
import cn.aslight.workhub.model.ticket.TicketRecheckEntity;
import cn.aslight.workhub.model.ticket.TicketRecheckModels.RecheckView;
import cn.aslight.workhub.model.ticket.TicketRecheckModels.TriggerRequest;
import cn.aslight.workhub.service.agent.AgentConversationService;
import cn.aslight.workhub.service.agent.AgentExecutionCoordinator;
import cn.aslight.workhub.service.agent.AgentReportService;
import cn.aslight.workhub.service.notification.NotificationService;
import cn.aslight.workhub.service.ops.ClosedLoopSwitches;
import cn.aslight.workhub.service.ops.patrol.PatrolCheckService;
import cn.aslight.workhub.service.ops.signal.SignalConfigService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import cn.aslight.workhub.service.ops.signal.SignalLifecycleService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 工单复查与基线回流（REQ-8537152e，T-12，Design §2.10）。
 *
 * <p><b>复查。</b>巡检自动建的工单进入待上线、已上线时各自动起一轮复查：来源 TICKET_RECHECK，由这条业务线的巡检员工执行，
 * 待上线在测试环境复核修复，已上线在工单所在环境确认线上已消除。报告里签名等于工单签名的发现判为已解决（已核实）记复查通过；
 * 未解决时记录复查结果，轮次失败或报告没有覆盖签名的按失败记录。同一工单在同一触发点只起一次复查。关闭工单仍由人操作。
 *
 * <p><b>回流。</b>工单结案后，平台把它的签名起草成一条应检项的提议，记在这条业务线的巡检负责人名下（没有负责人时记平台）：
 * 人关闭的工单在关闭时起草；已上线的工单是终态、不能再关闭，等上线后的复查判定通过再起草（复查没通过的不沉淀）。
 * 提议一律停用，人在应检清单里确认后才生效；人也可以从已上线、已关闭的工单页手动发起。
 *
 * <p>复查与自动回流都受业务开关 workhub.patrol.recheck.enabled 控制。流转之后的动作在事务提交后尽力执行，出错只记日志与轨迹，不影响流转。
 */
@Service
public class TicketRecheckService {
    @Autowired
    private SignalLifecycleService signalLifecycle;
    private static final Logger log = LoggerFactory.getLogger(TicketRecheckService.class);
    static final String QUEUED = "QUEUED";
    static final String RUNNING = "RUNNING";
    static final String RESOLVED = "RESOLVED";
    static final String UNRESOLVED = "UNRESOLVED";
    static final String FAILED = "FAILED";
    /** 回流提议的检查项类别。 */
    static final String BACKFLOW_CATEGORY = "工单回流";
    private static final String LOG_ACTION = "RECHECK";
    /** 复查记录建了却一直没绑上轮次，过了这么久按失败收口。 */
    private static final int START_TIMEOUT_MINUTES = 10;
    private static final String NO_AGENT = "没有可用的巡检员工：请在信号配置里为这条业务线指定，或在组织关系里给它配下属";

    private final IterationTicketMapper tickets;
    private final IterationTicketLogMapper logs;
    private final TicketRecheckMapper rechecks;
    private final AgentMapper agents;
    private final AgentReportService reports;
    private final AgentOrgRelationMapper relations;
    private final BusinessLineMapper businessLines;
    private final SignalConfigService configs;
    private final PatrolCheckService checks;
    private final ClosedLoopSwitches switches;
    private final NotificationService notifications;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final Clock clock;

    /** 起复查轮次用的会话服务、让它立刻执行的协调器、补发企微的时限服务：延迟注入，避免与数字员工侧的依赖成环。 */
    @Autowired(required = false)
    @Lazy
    private AgentConversationService conversations;
    @Autowired(required = false)
    @Lazy
    private AgentExecutionCoordinator coordinator;
    @Autowired(required = false)
    @Lazy
    private TicketSlaService sla;
    @Autowired
    @Lazy
    private PatrolRechecks managed;
    @Autowired
    @Lazy
    private cn.aslight.workhub.service.ops.grading.PatrolHandlingService handling;
    @Autowired
    private cn.aslight.workhub.dao.ops.grading.PatrolAttemptMapper managedAttempts;

    @Autowired
    public TicketRecheckService(IterationTicketMapper tickets, IterationTicketLogMapper logs, TicketRecheckMapper rechecks,
                                AgentMapper agents, AgentReportService reports, AgentOrgRelationMapper relations,
                                BusinessLineMapper businessLines, SignalConfigService configs, PatrolCheckService checks,
                                ClosedLoopSwitches switches, NotificationService notifications, ObjectMapper json,
                                PlatformTransactionManager transactionManager) {
        this(tickets, logs, rechecks, agents, reports, relations, businessLines, configs, checks, switches, notifications, json,
                transactionManager, Clock.systemUTC());
    }

    TicketRecheckService(IterationTicketMapper tickets, IterationTicketLogMapper logs, TicketRecheckMapper rechecks,
                         AgentMapper agents, AgentReportService reports, AgentOrgRelationMapper relations,
                         BusinessLineMapper businessLines, SignalConfigService configs, PatrolCheckService checks,
                         ClosedLoopSwitches switches, NotificationService notifications, ObjectMapper json,
                         PlatformTransactionManager transactionManager, Clock clock) {
        this.tickets = tickets;
        this.logs = logs;
        this.rechecks = rechecks;
        this.agents = agents;
        this.reports = reports;
        this.relations = relations;
        this.businessLines = businessLines;
        this.configs = configs;
        this.checks = checks;
        this.switches = switches;
        this.notifications = notifications;
        this.json = json;
        this.tx = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    /** 测试里注入会话服务与执行协调器。 */
    void wire(AgentConversationService conversations, AgentExecutionCoordinator coordinator) {
        this.conversations = conversations;
        this.coordinator = coordinator;
    }

    /** 工单进入这两个状态时自动起复查。 */
    public static boolean isTrigger(String status) {
        return IterationTicketStateRules.PENDING_RELEASE.equals(status) || IterationTicketStateRules.RELEASED.equals(status);
    }

    /**
     * 工单流转之后调用（事务提交后）：进入待上线、已上线起复查；人关闭的工单起草应检项的提议
     * （已上线的工单等复查通过后由 {@link #settle} 起草）。出错只记日志，不影响已经完成的流转。
     */
    public void onTransitioned(Long ticketId, String status) {
        try {
            if (isTrigger(status)) {
                trigger(ticketId, status, false);
            } else if (IterationTicketStateRules.CLOSED.equals(status)) {
                backflow(ticketId, null);
            }
        } catch (RuntimeException ex) {
            log.warn("Ticket recheck was not triggered. ticketId={}, status={}, errorType={}, reason={}", ticketId, status,
                    ex.getClass().getSimpleName(), ex.getMessage());
        }
    }

    /**
     * 在某个触发点起一轮复查。同一触发点只起一次：已有记录时直接返回它；上一回因为没有可用的巡检员工没起来的，
     * 人在页面上可以手动再试（retryFailed）。
     *
     * @return 这一轮复查的记录；开关关闭、工单没有签名或触发点不对时返回 null
     */
    public TicketRecheckEntity trigger(Long ticketId, String triggerStatus, boolean retryFailed) {
        if (!switches.recheck()) return null;
        IterationTicketEntity ticket = tickets.findById(ticketId);
        if (ticket == null || !isTrigger(triggerStatus) || isBlank(ticket.getSignature())) return null;
        if (ticket.getAssessmentId() != null) {
            managed.transitioned(ticket, triggerStatus);
            return null;
        }
        TicketRecheckEntity existing = rechecks.find(ticketId, triggerStatus);
        if (existing != null) {
            if (!retryFailed || existing.getRunId() != null || !FAILED.equals(existing.getStatus())) return existing;
            start(ticket, existing);
            return rechecks.findById(existing.getId());
        }
        LocalDateTime now = now();
        TicketRecheckEntity entity = new TicketRecheckEntity();
        entity.setTicketId(ticketId);
        entity.setTriggerStatus(triggerStatus);
        entity.setStatus(QUEUED);
        entity.setStartedAt(now);
        entity.setCreatedAt(now);
        try {
            rechecks.insert(entity);
        } catch (DuplicateKeyException ex) {
            // 同一触发点并发起了两次：用先到的那条
            return rechecks.find(ticketId, triggerStatus);
        }
        start(ticket, entity);
        return rechecks.findById(entity.getId());
    }

    public PatrolAttempt triggerManaged(Long ticketId, TriggerRequest request, String actor) {
        var ticket = tickets.findById(ticketId);
        if (ticket == null || ticket.getAssessmentId() == null) throw new IllegalArgumentException("工单未绑定处置");
        var body = json.createObjectNode().put("action", "RECHECK").put("requestId", request.requestId())
                .put("expectedVersion", request.expectedVersion()).put("triggerPoint", request.triggerStatus())
                .put("fixVersion", request.fixVersion()).put("evidence", request.evidence())
                .put("acceptanceCriteria", request.acceptanceCriteria());
        if (request.testEnvironment() != null) body.put("testEnvironment", request.testEnvironment());
        var result = handling.executeForTicket(ticket.getAssessmentId(), ticketId, cn.aslight.workhub.service.ops.grading.PatrolAction.parse(body), actor);
        return managedAttempts.find(result.attemptId);
    }

    /** 人手动发起：触发点不传时取工单当前的状态。 */
    public TicketRecheckEntity triggerManually(Long ticketId, TriggerRequest request) {
        IterationTicketEntity ticket = tickets.findById(ticketId);
        if (ticket == null) throw new IllegalArgumentException("工单不存在: " + ticketId);
        if (ticket.getAssessmentId() != null) throw new IllegalArgumentException("受管工单须关联整改版本和验收证据");
        String triggerStatus = request == null || isBlank(request.triggerStatus()) ? ticket.getStatus()
                : request.triggerStatus().strip().toUpperCase(Locale.ROOT);
        if (!isTrigger(triggerStatus)) {
            throw new IllegalArgumentException("只有待上线、已上线的工单可以复查，触发点须是 PENDING_RELEASE 或 RELEASED");
        }
        if (isBlank(ticket.getSignature())) throw new IllegalArgumentException("这张工单不是巡检自动建的，没有原发现与签名，不能复查");
        if (!switches.recheck()) throw new IllegalArgumentException("工单复查的开关没有打开（workhub.patrol.recheck.enabled）");
        TicketRecheckEntity recheck = trigger(ticketId, triggerStatus, true);
        if (recheck == null) throw new IllegalArgumentException("复查没有发起，请稍后重试");
        return recheck;
    }

    /** 起轮次：巡检员工取信号配置里指定的，没有再取组织关系里负责该线的下属，再没有取当初发现问题的员工。 */
    private void start(IterationTicketEntity ticket, TicketRecheckEntity recheck) {
        LocalDateTime now = now();
        if (conversations == null) {
            fail(recheck.getId(), "平台未配置会话服务，无法起复查轮次", now);
            return;
        }
        String environment = environmentOf(ticket, recheck.getTriggerStatus());
        if (isBlank(environment)) {
            String missing = "复查目标环境不明确，请补充测试环境后重试";
            fail(recheck.getId(), missing, now);
            record(ticket.getId(), missing);
            return;
        }
        String agentId = resolveAgent(ticket, environment);
        if (agentId == null) {
            fail(recheck.getId(), NO_AGENT, now);
            record(ticket.getId(), "进入「" + IterationTicketStateRules.label(recheck.getTriggerStatus()) + "」的复查没有发起：" + NO_AGENT);
            return;
        }
        AgentDefinitionEntity agent = agents.findAgent(agentId);
        try {
            var turn = conversations.startPatrolTurn(agentId, AgentConversationEntity.TICKET_RECHECK, String.valueOf(ticket.getId()),
                    TicketRecheckPrompt.title(ticket),
                    TicketRecheckPrompt.build(ticket, recheck.getTriggerStatus(), environment, businessLineLabel(ticket)),
                    agent.ownerName(), new AgentScope(ticket.getBusinessLineCode(), environment));
            rechecks.bind(recheck.getId(), turn.run().id(), agentId, turn.conversationId(), now);
            record(ticket.getId(), "进入「" + IterationTicketStateRules.label(recheck.getTriggerStatus()) + "」，已起第 " + ordinal(recheck)
                    + " 轮复查（" + agent.name() + "，" + environment + "）");
            if (coordinator != null) coordinator.drain();
        } catch (RuntimeException ex) {
            log.warn("Ticket recheck turn was not started. ticketId={}, trigger={}, reason={}", ticket.getId(),
                    recheck.getTriggerStatus(), ex.getMessage());
            fail(recheck.getId(), "复查轮次未能创建：" + ex.getMessage(), now());
            record(ticket.getId(), "进入「" + IterationTicketStateRules.label(recheck.getTriggerStatus()) + "」的复查轮次未能创建："
                    + abbreviate(ex.getMessage(), 300));
        }
    }

    /** 工单业务线写给人看的文字：名称（编码），主数据里查不到时是编码。 */
    private String businessLineLabel(IterationTicketEntity ticket) {
        BusinessLineEntity line = businessLines.findByCode(ticket.getBusinessLineCode());
        return BusinessLineLabels.format(ticket.getBusinessLineCode(), line == null ? null : line.getBusinessLineName());
    }

    /** 用这条复查记录的实际触发点校验绑定，禁止沿用同工单另一环境的上下文。 */
    public boolean authorizesMemory(String runId, AgentConversationEntity chat, AgentScope scope) {
        if (!AgentConversationEntity.TICKET_RECHECK.equals(chat.source()) || chat.sourceRef() == null) return false;
        if (chat.sourceRef().startsWith("patrol-attempt:")) {
            return managed != null && managed.authorizesMemory(runId, chat, scope);
        }
        var recheck = rechecks.findByRunId(runId);
        if (recheck == null || !Set.of(QUEUED, RUNNING).contains(recheck.getStatus())
                || !runId.equals(recheck.getRunId()) || !chat.agentId().equals(recheck.getAgentId())
                || !chat.id().equals(recheck.getConversationId())
                || !String.valueOf(recheck.getTicketId()).equals(chat.sourceRef())) return false;
        var ticket = tickets.findById(recheck.getTicketId());
        return ticket != null && ticket.getAssessmentId() == null && scope.equals(new AgentScope(ticket.getBusinessLineCode(),
                environmentOf(ticket, recheck.getTriggerStatus())));
    }

    /** 上线前只在明确的测试环境执行。上线后必须回到原问题所属环境。 */
    String environmentOf(IterationTicketEntity ticket, String triggerStatus) {
        if (!IterationTicketStateRules.PENDING_RELEASE.equals(triggerStatus)) return ticket.getEnvironmentCode();
        if (isBlank(ticket.getTestEnvCode())) return null;
        String test = ticket.getTestEnvCode().strip().toUpperCase(Locale.ROOT);
        return "PROD".equals(test) ? null : test;
    }

    private FindingDecision recheckDecision(AgentRunEntity run, TicketRecheckEntity attempt, IterationTicketEntity ticket,
                                            JsonNode report, JsonNode finding, LocalDateTime now) {
        if (report.path("findings").size() != 1 || !"r1".equals(finding.path("key").asText())) {
            return FindingDecision.pending("复查须有且仅有原签名对应的 r1 发现");
        }
        var scope = new AgentScope(ticket.getBusinessLineCode(), environmentOf(ticket, attempt.getTriggerStatus()));
        try {
            if (!List.of(scope).equals(json.readValue(run.specificationJson(), AgentRunSpec.class).scopes())) {
                return FindingDecision.pending("复查轮次与工单的目标环境不符");
            }
        } catch (RuntimeException ex) {
            return FindingDecision.pending("复查授权范围不可读");
        }
        return FindingDecision.classify(report, finding, scope, ticket.getSignature(), attempt.getStartedAt(), now);
    }

    private String resolveAgent(IterationTicketEntity ticket, String environment) {
        String line = ticket.getBusinessLineCode();
        for (String configEnvironment : new String[]{environment, ticket.getEnvironmentCode()}) {
            SignalConfigService.Resolved resolved = configs.resolve(line, configEnvironment);
            if (resolved != null && available(resolved.agentId(), line, environment)) return resolved.agentId();
        }
        for (AgentOrgRelationEntity relation : relations.listByLine(line)) {
            if (available(relation.subordinateAgentId(), line, environment)) return relation.subordinateAgentId();
        }
        return available(ticket.getSourceAgentId(), line, environment) ? ticket.getSourceAgentId() : null;
    }

    private boolean available(String agentId, String line, String environment) {
        return !isBlank(agentId) && configs.unavailableReason(agentId, line, environment) == null;
    }

    /** 仅由已记录的处置尝试调用。会话来源绑定尝试，避免重用旧环境的会话上下文。 */
    public String startAssessmentAttempt(PatrolAssessment a, PatrolAttempt row) {
        if (!switches.recheck() || conversations == null) throw new IllegalStateException("复查暂不可用");
        var ticket = a.ticketId == null ? new IterationTicketEntity() : tickets.findById(a.ticketId);
        if (a.ticketId == null) {
            ticket.setBusinessLineCode(a.businessLineCode);
            ticket.setEnvironmentCode(a.environmentCode);
            var source = a.runId == null ? null : agents.findRun(a.runId);
            if (source != null) ticket.setSourceAgentId(source.agentId());
        }
        String employee = resolveAgent(ticket, row.targetEnv());
        if (employee == null) throw new IllegalStateException(NO_AGENT);
        String prompt = "在授权范围内只读重跑原检查，核对业务指标和变更，禁止修改数据。\n"
                + "业务线 " + businessLineLabel(ticket) + "，执行环境 " + row.targetEnv() + "，原问题环境 " + a.environmentCode
                + "，整改版本 " + row.fixVersion() + "。\n签名 " + a.signature + "，问题 " + a.title
                + "。\n整改凭据 " + a.fixEvidence + "，验收条件 " + a.acceptanceCriteria
                + "。\n提交 INSPECTION 正式报告。只填一条 r1 发现，domain=" + a.domain
                + "，原样填写签名并附 FINDING 证据、来源、结果、环境和带时区的观测时间。"
                + "仅在已核实解决时使用 VERIFIED + RESOLVED。缺证、无样本或未覆盖原问题须标未核实。";
        var turn = conversations.startPatrolTurn(employee, AgentConversationEntity.TICKET_RECHECK, "patrol-attempt:" + row.id(),
                "巡检处置复查 #" + a.id + " · " + abbreviate(a.title, 70), prompt, agents.findAgent(employee).ownerName(),
                new AgentScope(a.businessLineCode, row.targetEnv()));
        return turn.run().id();
    }

    // ---- 回写与通知 ----

    /** 轮次结束钩子调用（AgentTurnHooks）：按报告回写这一轮复查。重复调用与对账并发都是幂等的。 */
    public void afterTurn(String runId) {
        if (runId == null) return;
        TicketRecheckEntity recheck = rechecks.findByRunId(runId);
        if (recheck != null) settle(recheck.getId());
        else if (managed != null) managed.afterTurn(runId);
    }

    /** 每个派发周期调用：轮次已结束而复查没有结论的补做回写；排队中的复查轮次已在执行则转为进行中。 */
    public int reconcile() {
        int settled = 0;
        LocalDateTime now = now();
        for (TicketRecheckEntity recheck : rechecks.listUnfinished()) {
            try {
                if (recheck.getRunId() == null) {
                    // 建了记录但轮次没起来（两步之间进程退出）：过一阵按失败收口
                    if (recheck.getStartedAt().plusMinutes(START_TIMEOUT_MINUTES).isBefore(now)) {
                        fail(recheck.getId(), "复查轮次没有启动（任务创建后进程退出）", now);
                    }
                    continue;
                }
                AgentRunEntity run = agents.findRun(recheck.getRunId());
                if (run == null) continue;
                if (isEnded(run)) {
                    settle(recheck.getId());
                    settled++;
                } else if (QUEUED.equals(recheck.getStatus()) && "RUNNING".equals(run.status())) {
                    rechecks.markRunning(recheck.getId());
                }
            } catch (RuntimeException ex) {
                log.warn("Ticket recheck reconcile failed. recheckId={}, errorType={}, reason={}", recheck.getId(),
                        ex.getClass().getSimpleName(), ex.getMessage());
            }
        }
        return settled;
    }

    private static boolean isEnded(AgentRunEntity run) {
        return "COMPLETED".equals(run.status()) || "FAILED".equals(run.status()) || "CANCELLED".equals(run.status());
    }

    private void settle(long recheckId) {
        tx.executeWithoutResult(status -> {
            TicketRecheckEntity recheck = rechecks.lockById(recheckId);
            if (recheck == null || terminal(recheck.getStatus()) || recheck.getRunId() == null) return;
            AgentRunEntity run = agents.findRun(recheck.getRunId());
            if (run == null || !isEnded(run)) return;
            IterationTicketEntity ticket = tickets.findById(recheck.getTicketId());
            LocalDateTime now = now();
            JsonNode report = "COMPLETED".equals(run.status()) && ticket != null ? reports.findings(run.id()) : null;
            JsonNode finding = ticket == null ? null : findingOf(report, ticket.getSignature());
            String outcome;
            LocalDateTime observedThrough = null;
            String summary = null;
            String reason = null;
            if (finding != null) {
                var decision = recheckDecision(run, recheck, ticket, report, finding, now);
                observedThrough = decision.lastObservation();
                outcome = decision.outcome() == FindingDecision.Outcome.RESOLVED ? RESOLVED : UNRESOLVED;
                summary = decision.reason() == null
                        ? abbreviate(finding.path("title").asText() + "：" + finding.path("analysis").asText(), 1000)
                        : "待补证：" + decision.reason();
            } else if ("COMPLETED".equals(run.status())) {
                outcome = FAILED;
                reason = report == null ? "轮次结束了，但没有提交正式报告" : "复查报告没有覆盖工单的签名";
            } else {
                outcome = FAILED;
                reason = run.errorMessage() == null ? "轮次状态 " + run.status() : run.errorMessage();
            }
            rechecks.finish(recheck.getId(), outcome, summary, abbreviate(reason, 500), now);
            if (ticket == null || ticket.getAssessmentId() != null) return;
            int ordinal = ordinal(recheck);
            String trigger = IterationTicketStateRules.label(recheck.getTriggerStatus());
            if (RESOLVED.equals(outcome)) {
                String findingTitle = abbreviate(finding.path("title").asText(), 200);
                record(ticket.getId(), "第 " + ordinal + " 轮复查（" + trigger + "）通过：" + findingTitle);
                // 已上线是终态：上线后的复查通过即结案，这时把签名沉淀成应检项的提议
                if (IterationTicketStateRules.RELEASED.equals(recheck.getTriggerStatus())) {
                    if (IterationTicketStateRules.RELEASED.equals(ticket.getStatus()) && ticket.getReleasedAt() != null
                            && observedThrough != null && !observedThrough.isBefore(ticket.getReleasedAt())) {
                        signalLifecycle.ticketResolved(ticket, "system", "上线后原环境复查通过", observedThrough, now);
                    }
                    try {
                        backflow(ticket.getId(), null);
                    } catch (RuntimeException ex) {
                        log.warn("Patrol check proposal was not drafted after the recheck passed. ticketId={}, reason={}",
                                ticket.getId(), ex.getMessage());
                    }
                }
                notify(ticket, recheck, "复查通过（第 " + ordinal + " 轮）",
                        "「" + trigger + "」的复查判定原问题已解决：" + findingTitle
                                + (IterationTicketStateRules.RELEASED.equals(recheck.getTriggerStatus()) ? "。已起草应检项提议，待确认。"
                                        : "。工单可以安排上线。"),
                        creators(ticket));
            } else if (UNRESOLVED.equals(outcome)) {
                record(ticket.getId(), "第 " + ordinal + " 轮复查（" + trigger + "）未解决：" + abbreviate(summary, 300)
                        + (ticket.patrolOrigin() ? "" : "，已通知责任人"));
                notify(ticket, recheck, "复查未解决（第 " + ordinal + " 轮）",
                        "「" + trigger + "」的复查判定原问题仍未解决：" + abbreviate(summary, 300) + "。请处理。", responsible(ticket));
            } else {
                record(ticket.getId(), "第 " + ordinal + " 轮复查（" + trigger + "）没有完成：" + abbreviate(reason, 300));
                notify(ticket, recheck, "复查没有完成（第 " + ordinal + " 轮）",
                        "「" + trigger + "」的复查没有完成：" + abbreviate(reason, 300), creators(ticket));
            }
        });
    }

    /** 报告里签名等于工单签名的那条发现；没有返回 null。 */
    static JsonNode findingOf(JsonNode report, String signature) {
        if (report == null || !report.path("findings").isArray() || signature == null) return null;
        for (JsonNode finding : report.path("findings")) {
            if (signature.equals(finding.path("signature").asText())) return finding;
        }
        return null;
    }

    /** 未解决时要通知的责任人：研发负责人、上线负责人与建单人。 */
    private static Set<String> responsible(IterationTicketEntity ticket) {
        Set<String> users = new LinkedHashSet<>();
        if (!isBlank(ticket.getDevOwner())) users.add(ticket.getDevOwner());
        if (!isBlank(ticket.getReleaseOwner())) users.add(ticket.getReleaseOwner());
        users.addAll(creators(ticket));
        return users;
    }

    private static Set<String> creators(IterationTicketEntity ticket) {
        Set<String> users = new LinkedHashSet<>();
        if (!isBlank(ticket.getCreatedBy())) users.add(ticket.getCreatedBy());
        return users;
    }

    /** 站内信发给每个人；通报策略含企微时同一条补发到企微机器人。发不发得出去都记下通知时间。 */
    private void notify(IterationTicketEntity ticket, TicketRecheckEntity recheck, String titleSuffix, String content, Set<String> users) {
        if (ticket.patrolOrigin()) return;
        String title = "[迭代工单] " + ticket.getTicketNo() + " " + titleSuffix;
        for (String user : users) {
            try {
                notifications.createSystemNotification(user, "ITERATION_TICKET", title, ticket.getTitle() + "：" + content,
                        ticket.getBusinessLineCode(), ticket.getEnvironmentCode(), "TICKET_RECHECK:" + recheck.getId() + ":" + user);
            } catch (RuntimeException ex) {
                log.warn("Ticket recheck notice was not sent. recheckId={}, user={}, reason={}", recheck.getId(), user, ex.getMessage());
            }
        }
        if (sla != null) {
            try {
                sla.sendTicketWecom(ticket, title, content);
            } catch (RuntimeException ex) {
                log.warn("Ticket recheck wecom notice was not sent. recheckId={}, reason={}", recheck.getId(), ex.getMessage());
            }
        }
        try {
            rechecks.markNotified(recheck.getId(), now());
        } catch (RuntimeException ex) {
            log.warn("Ticket recheck notice time was not recorded. recheckId={}, reason={}", recheck.getId(), ex.getMessage());
        }
    }

    private void fail(long recheckId, String reason, LocalDateTime now) {
        try {
            rechecks.finish(recheckId, FAILED, null, abbreviate(reason, 500), now);
        } catch (RuntimeException ex) {
            log.warn("Ticket recheck was not marked failed. recheckId={}, reason={}", recheckId, ex.getMessage());
        }
    }

    private static boolean terminal(String status) {
        return RESOLVED.equals(status) || UNRESOLVED.equals(status) || FAILED.equals(status);
    }

    /** 这一轮是这张工单的第几轮复查。 */
    private int ordinal(TicketRecheckEntity recheck) {
        int ordinal = 0;
        for (TicketRecheckEntity item : rechecks.listByTicket(recheck.getTicketId())) {
            if (item.getId() <= recheck.getId()) ordinal++;
        }
        return ordinal;
    }

    // ---- 基线回流 ----

    /**
     * 已结案（已关闭或已上线）的巡检工单的签名起草成应检项的提议（停用，等人确认）。
     * 提议人记这条业务线的巡检负责人，没有负责人时记平台。
     *
     * @param operator 人手动发起时的操作人；平台自动回流时为空（受开关控制）
     * @return 提议；已有同一编号的检查项时返回已有的那条
     */
    public PatrolRequiredCheckEntity backflow(Long ticketId, String operator) {
        if (operator == null && !switches.recheck()) return null;
        IterationTicketEntity ticket = tickets.findById(ticketId);
        if (ticket == null) throw new IllegalArgumentException("工单不存在: " + ticketId);
        if (ticket.getAssessmentId() != null && !managed.closed(ticket.getAssessmentId())) {
            throw new IllegalArgumentException("仅人工结案通过的处置可以生成应检项提议");
        }
        if (ticket.getAssessmentId() == null && !IterationTicketStateRules.CLOSED.equals(ticket.getStatus()) && !IterationTicketStateRules.RELEASED.equals(ticket.getStatus())) {
            throw new IllegalArgumentException("只有已上线、已关闭的工单才能沉淀为应检项");
        }
        if (isBlank(ticket.getSignature())) throw new IllegalArgumentException("这张工单不是巡检自动建的，没有签名，不能沉淀为应检项");
        String code = checkCodeOf(ticket.getSignature());
        boolean fresh = checks.find(ticket.getBusinessLineCode(), ticket.getEnvironmentCode(), code) == null;
        PatrolRequiredCheckEntity proposal = proposeCheck(ticket, operator == null ? proposerOf(ticket) : operator);
        if (proposal == null) return null;
        record(ticket.getId(), fresh
                ? "结案后已起草应检项提议 " + code + "（停用，人在应检清单里确认后才生效）" + (operator == null ? "" : "，" + operator + " 发起")
                : "结案后没有重复起草：应检清单里已有同编号的检查项 " + code);
        return proposal;
    }

    /** 只起草提议、不写轨迹：供人手动发起与自动回流共用。 */
    public PatrolRequiredCheckEntity proposeCheck(IterationTicketEntity ticket, String proposedBy) {
        String line = ticket.getBusinessLineCode();
        String environment = ticket.getEnvironmentCode();
        String code = checkCodeOf(ticket.getSignature());
        PatrolRequiredCheckEntity existing = checks.find(line, environment, code);
        if (existing != null) return existing;
        var params = json.createObjectNode();
        params.put("signature", ticket.getSignature());
        params.put("ticketId", ticket.getId());
        params.put("ticketNo", ticket.getTicketNo());
        String severity = Set.of("P0", "P1", "P2", "P3").contains(ticket.getSeverity()) ? ticket.getSeverity() : "P1";
        try {
            return checks.propose(line, environment, code, BACKFLOW_CATEGORY,
                    "确认已修复的问题不再出现：" + abbreviate(ticket.getTitle(), 170),
                    params.toString(), "查这个签名的事件最近 7 天有没有再次出现；再次出现即不通过，并关联原工单 " + ticket.getTicketNo(),
                    severity, ticket.getId(), proposedBy);
        } catch (RuntimeException ex) {
            log.warn("Patrol check proposal was not created. ticketId={}, errorType={}, reason={}", ticket.getId(),
                    ex.getClass().getSimpleName(), ex.getMessage());
            return null;
        }
    }

    /** 复查签名对应的检查项编号：SIG_ 加签名摘要的前 12 位，稳定且不暴露签名原文。 */
    static String checkCodeOf(String signature) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(signature.strip().getBytes(StandardCharsets.UTF_8));
            return "SIG_" + HexFormat.of().formatHex(digest).substring(0, 12).toUpperCase(Locale.ROOT);
        } catch (java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }

    /** 提议人：当初发现问题的员工（或这条线配置的巡检员工）的上级里第一个启用着的；没有时记平台。 */
    private String proposerOf(IterationTicketEntity ticket) {
        String line = ticket.getBusinessLineCode();
        SignalConfigService.Resolved resolved = configs.resolve(line, ticket.getEnvironmentCode());
        String agentId = resolved != null && !isBlank(resolved.agentId()) ? resolved.agentId() : ticket.getSourceAgentId();
        if (isBlank(agentId)) return "平台";
        for (AgentOrgRelationEntity relation : relations.listSuperiors(agentId)) {
            AgentDefinitionEntity superior = agents.findAgent(relation.superiorAgentId());
            if (superior != null && superior.enabled()) return superior.name();
        }
        return "平台";
    }

    // ---- 查询 ----

    /** 一张工单的复查情况，以及它的签名有没有起草成应检项提议。 */
    public RecheckView view(long ticketId) {
        IterationTicketEntity ticket = tickets.findById(ticketId);
        if (ticket == null) throw new IllegalArgumentException("工单不存在: " + ticketId);
        List<TicketRecheckEntity> items = rechecks.listByTicket(ticketId);
        LocalDateTime passedAt = null;
        LocalDateTime recoveredAt = null;
        for (TicketRecheckEntity item : items) {
            if (!RESOLVED.equals(item.getStatus()) || item.getFinishedAt() == null) continue;
            if (passedAt == null || item.getFinishedAt().isAfter(passedAt)) passedAt = item.getFinishedAt();
            if (IterationTicketStateRules.RELEASED.equals(item.getTriggerStatus())
                    && (recoveredAt == null || item.getFinishedAt().isBefore(recoveredAt))) recoveredAt = item.getFinishedAt();
        }
        boolean proposed = !isBlank(ticket.getSignature())
                && checks.find(ticket.getBusinessLineCode(), ticket.getEnvironmentCode(), checkCodeOf(ticket.getSignature())) != null;
        List<PatrolAttempt> attempts = ticket.getAssessmentId() == null ? List.of() : managedAttempts.list(ticket.getAssessmentId());
        for (var row : attempts) {
            if (!RESOLVED.equals(row.status()) || row.completedAt() == null) continue;
            if (passedAt == null || row.completedAt().isAfter(passedAt)) passedAt = row.completedAt();
            if (ticket.getEnvironmentCode().equals(row.targetEnv()) && !"PENDING_RELEASE".equals(row.triggerPoint())
                    && (recoveredAt == null || row.completedAt().isBefore(recoveredAt))) recoveredAt = row.completedAt();
        }
        return new RecheckView(ticketId, items.size() + attempts.size(), passedAt, recoveredAt, proposed, items, attempts);
    }

    private void record(Long ticketId, String note) {
        try {
            logs.insert(new IterationTicketLogEntity(null, ticketId, LOG_ACTION, null, null, "system", note, now()));
        } catch (RuntimeException ex) {
            log.warn("Ticket recheck log was not written. ticketId={}, reason={}", ticketId, ex.getMessage());
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /** 截到 max 个字符以内：省略号也算在长度里，否则会多出一个字符，写不进对应宽度的列。 */
    private static String abbreviate(String value, int max) {
        if (value == null) return "";
        return value.length() <= max ? value : value.substring(0, max - 1) + "…";
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }
}
