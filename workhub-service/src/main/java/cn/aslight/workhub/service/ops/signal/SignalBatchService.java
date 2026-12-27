package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.agent.AgentReportMapper;
import cn.aslight.workhub.dao.ops.signal.SignalBatchMapper;
import cn.aslight.workhub.dao.ops.signal.SignalFingerprintMapper;
import cn.aslight.workhub.dao.ops.signal.SignalIncidentMapper;
import cn.aslight.workhub.dao.ops.signal.PatrolTaskMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketMapper;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.ops.signal.PatrolTaskEntity;
import cn.aslight.workhub.model.ops.signal.SignalBatchEntity;
import cn.aslight.workhub.model.ops.signal.SignalBatchItemEntity;
import cn.aslight.workhub.model.ops.signal.SignalFingerprintEntity;
import cn.aslight.workhub.model.ops.signal.SignalIncidentEntity;
import cn.aslight.workhub.model.ops.signal.SignalModels;
import cn.aslight.workhub.model.ticket.IterationTicketEntity;
import cn.aslight.workhub.service.agent.AgentReportService;
import cn.aslight.workhub.service.agent.FindingDecision;
import cn.aslight.workhub.service.ops.grading.PatrolReportDecisions;
import cn.aslight.workhub.service.ops.PatrolAlertRouting;
import cn.aslight.workhub.service.project.BusinessLineNames;
import tools.jackson.databind.JsonNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 信号核实批次的收口（REQ-8537152e）：轮次结束后把报告里的结论写回事件，决定哪些事件隔重派间隔再入批；
 * 每轮扫描对未结束的批次对账，处理失败、取消与迟迟不开始的批次，并按直通开关做兜底通报。
 *
 * <p>批次结束时的去向：
 * <ul>
 *   <li>报告已核实且解决，或已核实未解决且已有活动工单：不再派（工单接管，之后只累加工单的发生次数）。</li>
 *   <li>没有结论（报告没有覆盖这个事件）或仍未解决且没有工单：隔重派间隔再入批，每个事件最多派 maxDispatchPerIncident 次，
 *       超过后转人工（发一次站内信）。</li>
 * </ul>
 * 正在执行中的批次不触发兜底，因为一批多个事件本来就可能要分析很久。
 */
@Service
public class SignalBatchService {
    @Autowired
    private PatrolReportDecisions committed;
    @Autowired
    private cn.aslight.workhub.service.ops.grading.PatrolDecisionService decisions;

    private boolean managed(SignalBatchEntity batch) {
        return committed != null && committed.managed(batch.getBusinessLineCode(), batch.getEnvironmentCode());
    }

    private static final Logger log = LoggerFactory.getLogger(SignalBatchService.class);
    private static final String RUNNING = "RUNNING";
    private static final String CANCELLING = "CANCELLING";
    private static final String COMPLETED = "COMPLETED";
    private static final String QUEUED = "QUEUED";

    private final SignalBatchMapper batches;
    private final SignalIncidentMapper incidents;
    private final SignalFingerprintMapper dictionary;
    private final PatrolTaskMapper tasks;
    private final AgentMapper agents;
    private final AgentReportMapper reports;
    private final AgentReportService reportService;
    private final IterationTicketMapper tickets;
    private final SignalConfigService configs;
    private final SignalDefaults defaults;
    private final SignalNotifier notifier;
    private final TransactionTemplate tx;
    private final Clock clock;

    /** 业务线写给人看的文字（名称（编码））；单元测试里不接，不接时只写编码。 */
    private BusinessLineNames businessLineNames = BusinessLineNames.none();

    @Autowired(required = false)
    void setBusinessLineNames(BusinessLineNames businessLineNames) {
        this.businessLineNames = businessLineNames;
    }

    @Autowired
    public SignalBatchService(SignalBatchMapper batches, SignalIncidentMapper incidents, SignalFingerprintMapper dictionary,
                              PatrolTaskMapper tasks, AgentMapper agents, AgentReportMapper reports, AgentReportService reportService,
                              IterationTicketMapper tickets, SignalConfigService configs, SignalDefaults defaults,
                              SignalNotifier notifier, PlatformTransactionManager transactionManager) {
        this(batches, incidents, dictionary, tasks, agents, reports, reportService, tickets, configs, defaults, notifier,
                transactionManager, Clock.systemUTC());
    }

    SignalBatchService(SignalBatchMapper batches, SignalIncidentMapper incidents, SignalFingerprintMapper dictionary,
                       PatrolTaskMapper tasks, AgentMapper agents, AgentReportMapper reports, AgentReportService reportService,
                       IterationTicketMapper tickets, SignalConfigService configs, SignalDefaults defaults, SignalNotifier notifier,
                       PlatformTransactionManager transactionManager, Clock clock) {
        this.batches = batches;
        this.incidents = incidents;
        this.dictionary = dictionary;
        this.tasks = tasks;
        this.agents = agents;
        this.reports = reports;
        this.reportService = reportService;
        this.tickets = tickets;
        this.configs = configs;
        this.defaults = defaults;
        this.notifier = notifier;
        this.tx = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    /** 轮次结束钩子调用（AgentTurnHooks）：按轮次找到批次并收口。重复调用与对账并发都是幂等的。 */
    public void afterTurn(String runId) {
        SignalBatchEntity batch = batches.findByRunId(runId);
        if (batch == null || terminal(batch.getStatus())) return;
        AgentRunEntity run = agents.findRun(runId);
        boolean completed = run != null && COMPLETED.equals(run.status());
        settle(batch.getId(), completed, run == null ? null : run.errorMessage());
    }

    /** 每轮扫描对账：未结束批次的状态推进、失败收口、兜底通报。单个批次出错不影响其他批次。 */
    public void reconcile() {
        LocalDateTime now = now();
        for (SignalBatchEntity batch : batches.listUnfinished()) {
            try {
                reconcileOne(batch, now);
            } catch (RuntimeException ex) {
                log.warn("Signal batch reconcile failed. batchId={}, errorType={}, reason={}", batch.getId(),
                        ex.getClass().getSimpleName(), ex.getMessage());
            }
        }
    }

    private void reconcileOne(SignalBatchEntity batch, LocalDateTime now) {
        if (batch.getRunId() == null) {
            // 建了批次但没起轮次（两步之间进程退出）：过了兜底时限按失败收口
            if (!batch.getCreatedAt().plusMinutes(fallbackMinutes(batch)).isAfter(now)) {
                settle(batch.getId(), false, "批次创建后核实轮次未能启动");
            }
            return;
        }
        AgentRunEntity run = agents.findRun(batch.getRunId());
        if (run == null) return;
        switch (run.status()) {
            case RUNNING, CANCELLING -> running(batch);
            case COMPLETED -> settle(batch.getId(), true, null);
            case QUEUED -> queued(batch, now);
            default -> settle(batch.getId(), false, run.errorMessage());
        }
    }

    /** 起轮次失败的收口入口（分发服务在两步之间调用）。 */
    void fail(long batchId, String reason) {
        settle(batchId, false, reason);
    }

    private boolean terminal(String status) {
        return SignalSupport.BATCH_REPORTED.equals(status) || SignalSupport.BATCH_FAILED.equals(status)
                || SignalSupport.BATCH_CANCELLED.equals(status);
    }

    private void running(SignalBatchEntity batch) {
        LocalDateTime now = now();
        if (batches.markRunning(batch.getId(), now) == 1) {
            PatrolTaskEntity task = tasks.findByBatchId(batch.getId());
            if (task != null) tasks.updateStatus(task.getId(), RUNNING, null, null, now, null, null);
        }
    }

    /** 排队中的批次：过了兜底时限仍未开始执行就通报这批事件的要点，批次本身继续等。 */
    private void queued(SignalBatchEntity batch, LocalDateTime now) {
        if (!directNotifyEnabled(batch) || batch.getFallbackNotifiedAt() != null) return;
        if (batch.getCreatedAt().plusMinutes(fallbackMinutes(batch)).isAfter(now)) return;
        fallback(batch, now, "批次创建后 " + fallbackMinutes(batch) + " 分钟仍未开始执行（排队过深、员工停用或通道不可用）");
    }

    /**
     * 批次收口：写回每个事件的核实结论，决定是否重派，批次落到终态；失败的批次把巡检任务一并落失败并按直通开关兜底通报，
     * 有报告的批次把任务留给紧随其后的任务收口（按报告算缺项）。
     *
     * @param completed 轮次是否正常完成
     * @param failureReason 没有正常完成时的原因
     */
    void settle(long batchId, boolean completed, String failureReason) {
        tx.executeWithoutResult(transaction -> {
            SignalBatchEntity batch = batches.lockById(batchId);
            if (batch == null || terminal(batch.getStatus())) return;
            LocalDateTime now = now();
            String runId = batch.getRunId();
            boolean hasReport = completed && runId != null && reportService.count(runId) > 0;
            JsonNode findings = null;
            String reportId = null;
            String summary = null;
            if (hasReport) {
                findings = reportService.findings(runId);
                var report = reports.find(runId);
                reportId = report == null ? null : report.id();
                summary = SignalSupport.abbreviate(text(findings, "title") + "｜" + text(findings, "conclusion"), 1000);
            }
            String status = hasReport ? SignalSupport.BATCH_REPORTED : SignalSupport.BATCH_FAILED;
            // 失败原因是轮次的错误信息，可能带着整段报错：批次与事件的这两列都只有 1000 个字符，写库前截到列宽，
            // 否则收口事务整笔回滚，批次一直停在运行中、占着会话位（2026-12-20 批次 #26）
            String reason = hasReport ? null : SignalSupport.abbreviate(
                    failureReason == null ? "轮次结束但没有提交正式报告" : failureReason, 1000);
            SignalModels.SignalParams params = paramsOf(batch);
            boolean managed = managed(batch);
            var decisionsByKey = managed && hasReport ? committed.read(runId)
                    : Map.<String, PatrolReportDecisions.Committed>of();
            int redispatched = 0;
            int resolved = 0;
            for (SignalBatchItemEntity item : batches.listItems(batchId)) {
                SignalIncidentEntity incident = incidents.lockById(item.getIncidentId());
                if (incident == null || !Objects.equals(incident.getCurrentBatchId(), batchId)) continue;
                var target = SignalBinding.bind(batch, item, incident);
                if (target == null) {
                    incidents.detachBatch(incident.getId(), batchId);
                    continue;
                }
                JsonNode finding = hasReport ? findingOf(findings, target.signature()) : null;
                FindingDecision decision = target.classify(findings, finding, now);
                var accepted = decisionsByKey.get(target.key());
                if (managed) {
                    decision = accepted == null ? FindingDecision.pending("平台尚无本批核实决定")
                            : accepted.confirm(target, decision);
                }
                String result = switch (decision.outcome()) {
                    case RESOLVED -> SignalSupport.RESULT_RESOLVED;
                    case OPEN -> SignalSupport.RESULT_UNRESOLVED;
                    case UNVERIFIED -> SignalSupport.RESULT_UNVERIFIED;
                };
                boolean verified = decision.outcome() != FindingDecision.Outcome.UNVERIFIED;
                String conclusion = !hasReport ? reason : !verified ? decision.reason()
                        : SignalSupport.abbreviate(text(finding, "title") + "：" + text(finding, "analysis"), 1000);
                IterationTicketEntity ticket = tickets.findActivePatrol(incident.getBusinessLineCode(),
                        incident.getEnvironmentCode(), incident.getFingerprint());
                // P3 排期、无需开发的处置同样可接管，不能单凭没有工单再次派发。
                boolean needsVerification = !verified || !managed && ticket == null && decision.outcome() == FindingDecision.Outcome.OPEN;
                boolean again = needsVerification && incident.getDispatchCount() < defaults.maxDispatchPerIncident();
                LocalDateTime next = again ? now.plusMinutes(params.redispatchMinutes()) : null;
                incidents.settleAfterBatch(incident.getId(), again ? 1 : 0, next,
                        incident.getLastSeenAt() == null ? now : incident.getLastSeenAt(), verified ? now : null, result, conclusion, now);
                if (ticket != null && (!managed || accepted != null && verified
                        && Objects.equals(accepted.state().ticketId, ticket.getId()))) {
                    incidents.updateTicket(incident.getId(), ticket.getId(), now);
                }
                // 核实结论仅处理派发。ELK、任务与状态类事件需要各自的停止证据。
                if (SignalSupport.RESULT_RESOLVED.equals(result)) resolved++;
                if (SignalSupport.LOG.equals(incident.getSignalType()) && !SignalLifecycleService.elk(incident)
                        && !SignalSupport.XXL_JOB_TASK.equals(incident.getSourceCode())) {
                    if (SignalSupport.RESULT_RESOLVED.equals(result)) {
                        incidents.stop(incident.getId(), now, "system", "第三方日志核实通过", now, "VERIFIED");
                    } else {
                        incidents.stopIfQuiet(incident.getId(), now.minusMinutes(quietMinutes(incident, params)), now);
                    }
                }
                if (finding != null && target.key().equals(text(finding, "key"))) batches.updateItemFinding(item.getId(), text(finding, "key"));
                SignalFingerprintEntity dict = dictionary.find(incident.getBusinessLineCode(), incident.getEnvironmentCode(),
                        incident.getServiceName(), incident.getFingerprint());
                if (verified && dict != null) dictionary.bumpVerified(dict.getId(), now);
                if (again) redispatched++;
                if (!again && needsVerification) giveUp(batch, incident, now);
            }
            batches.finish(batchId, status, now, runId, reportId, summary, reason);
            // 巡检任务：失败的批次（起轮次失败或轮次异常结束）在这里直接落失败，没有报告也就没有缺项可算；
            // 有报告的留给紧随其后的任务收口，按报告算出缺项后在同一事务里落已报告，对账读不到中间状态
            PatrolTaskEntity task = tasks.findByBatchId(batchId);
            if (task != null && SignalSupport.BATCH_FAILED.equals(status)) {
                tasks.updateStatus(task.getId(), status, runId, null, null, now, null);
            }
            notifier.audit("SIGNAL_BATCH_FINISH", "SIGNAL_BATCH", String.valueOf(batchId),
                    Map.of("status", status, "reportId", String.valueOf(reportId), "incidents", batch.getIncidentCount(),
                            "redispatched", redispatched, "resolved", resolved, "reason", String.valueOf(reason)));
            if (SignalSupport.BATCH_FAILED.equals(status)) fallback(batch, now, reason);
        });
    }

    /** 报告里签名等于事件指纹的那条发现；没有返回 null。 */
    static JsonNode findingOf(JsonNode findings, String fingerprint) {
        JsonNode array = findings == null ? null : findings.path("findings");
        if (array == null || !array.isArray()) return null;
        for (JsonNode finding : array) {
            if (fingerprint.equals(text(finding, "signature"))) return finding;
        }
        return null;
    }

    private static String text(JsonNode node, String field) {
        return node == null ? "" : node.path(field).asText("");
    }

    /** 兜底通报：把这批事件的要点通报值班人。一个批次只兜底一次，直通开关关闭时不发。 */
    private void fallback(SignalBatchEntity batch, LocalDateTime now, String reason) {
        if (!directNotifyEnabled(batch)) return;
        var members = incidents.listByBatch(batch.getId()).stream()
                .filter(event -> SignalSupport.ACTIVE.equals(event.getStatus()) && Objects.equals(event.getLastBatchId(), batch.getId()))
                .toList();
        if (members.isEmpty() || batches.markFallback(batch.getId(), now, SignalSupport.abbreviate(reason, 255)) != 1) return;
        if (managed(batch)) {
            for (var member : members) decisions.requestVerification(member, batch.getId(), now.toInstant(ZoneOffset.UTC));
            return;
        }
        StringBuilder content = new StringBuilder();
        content.append("业务线 ").append(businessLineNames.label(batch.getBusinessLineCode()));
        if (batch.getEnvironmentCode() != null && !batch.getEnvironmentCode().isBlank()) {
            content.append("在 ").append(batch.getEnvironmentCode()).append(' ');
        }
        content.append("的信号核实批次 #").append(batch.getId()).append(" 需要人工处理：").append(reason).append('\n');
        content.append("事件要点：\n");
        int shown = 0;
        for (SignalIncidentEntity incident : members) {
            if (shown++ >= 8) {
                content.append("…另有 ").append(members.size() - 8).append(" 个事件\n");
                break;
            }
            content.append("- ").append(incident.getServiceName()).append("：").append(SignalSupport.abbreviate(firstLine(incident.getRepresentativeMessage()), 160));
            if (incident.getMessageTemplate() != null) content.append("（").append(SignalSupport.abbreviate(incident.getMessageTemplate(), 120)).append("）");
            content.append('\n');
        }
        PatrolAlertRouting.Result result = notifier.notice("[巡检]信号核实需要人工处理", SignalSupport.abbreviate(content.toString(), 1000),
                batch.getBusinessLineCode(), batch.getEnvironmentCode(), "P1", "BATCH_FALLBACK:" + batch.getId());
        notifier.audit("SIGNAL_BATCH_FALLBACK", "SIGNAL_BATCH", String.valueOf(batch.getId()), Map.of("reason", String.valueOf(reason),
                "sent", result.sent(), "inboxRecipients", result.inboxRecipients(), "wecom", String.valueOf(result.wecom())));
    }

    /** 一个事件核实多次仍没有结论：不再自动派，发一次站内信请人看。 */
    private void giveUp(SignalBatchEntity batch, SignalIncidentEntity incident, LocalDateTime now) {
        if (managed(batch)) {
            decisions.requestVerification(incident, batch.getId(), now.toInstant(ZoneOffset.UTC));
            return;
        }
        PatrolAlertRouting.Result result = notifier.notice("[巡检]事件核实多次仍无结论",
                "业务线 " + businessLineNames.label(incident.getBusinessLineCode()) + " 的服务 " + incident.getServiceName() + " 有一个事件已派给巡检员工核实 "
                        + incident.getDispatchCount() + " 次仍没有结论，平台不再自动派发，请人工看一下。\n指纹：" + incident.getFingerprint()
                        + "\n" + SignalSupport.abbreviate(firstLine(incident.getRepresentativeMessage()), 300),
                incident.getBusinessLineCode(), incident.getEnvironmentCode(), "P2", "SIGNAL_UNVERIFIED:" + incident.getId());
        notifier.audit("SIGNAL_INCIDENT_GIVE_UP", "SIGNAL_INCIDENT", String.valueOf(incident.getId()),
                Map.of("dispatchCount", incident.getDispatchCount(), "sent", result.sent()));
    }

    private boolean directNotifyEnabled(SignalBatchEntity batch) {
        SignalConfigService.Resolved resolved = configs.resolve(batch.getBusinessLineCode(), batch.getEnvironmentCode());
        return resolved != null && resolved.directNotifyEnabled();
    }

    private int fallbackMinutes(SignalBatchEntity batch) {
        return paramsOf(batch).fallbackMinutes();
    }

    /** 未解决的事件在批次收口后安静多久算停止，与归并任务的停止判断一致：回来的问题至少按「复发停止时间」算。 */
    private int quietMinutes(SignalIncidentEntity incident, SignalModels.SignalParams params) {
        SignalIncidentEntity previous = incident.getPreviousIncidentId() == null ? null : incidents.findById(incident.getPreviousIncidentId());
        return SignalSupport.cameBack(incident, previous, defaults.recurringStopMinutes())
                ? Math.max(params.stopMinutes(), defaults.recurringStopMinutes()) : params.stopMinutes();
    }

    private SignalModels.SignalParams paramsOf(SignalBatchEntity batch) {
        SignalConfigService.Resolved resolved = configs.resolveEnabled().get(SignalConfigService.keyOf(batch.getBusinessLineCode(), batch.getEnvironmentCode()));
        if (resolved != null) return resolved.params();
        SignalConfigService.Resolved any = configs.resolve(batch.getBusinessLineCode(), batch.getEnvironmentCode());
        return any == null ? defaults.params() : any.params();
    }

    private static String firstLine(String value) {
        if (value == null) return "";
        for (String line : value.split("\\R")) {
            if (!line.isBlank()) return line.strip();
        }
        return "";
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }
}
