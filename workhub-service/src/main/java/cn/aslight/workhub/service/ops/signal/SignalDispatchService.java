package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.agent.AgentOrgRelationMapper;
import cn.aslight.workhub.dao.ops.signal.SignalBatchMapper;
import cn.aslight.workhub.dao.ops.signal.SignalIncidentMapper;
import cn.aslight.workhub.dao.ops.signal.PatrolTaskMapper;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentOrgRelationEntity;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.ops.signal.PatrolTaskEntity;
import cn.aslight.workhub.model.ops.signal.SignalBatchEntity;
import cn.aslight.workhub.model.ops.signal.SignalBatchItemEntity;
import cn.aslight.workhub.model.ops.signal.SignalIncidentEntity;
import cn.aslight.workhub.model.ops.signal.SignalModels;
import cn.aslight.workhub.service.agent.AgentConversationService;
import cn.aslight.workhub.service.agent.AgentExecutionCoordinator;
import cn.aslight.workhub.service.ops.PatrolAlertRouting;
import cn.aslight.workhub.service.ops.patrol.PatrolTaskService;
import cn.aslight.workhub.service.project.BusinessLineNames;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 事件分发（REQ-8537152e，Design §2.8）：把需要处理的事件攒成一批，受每条业务线与全局的会话位约束，推给该线的值班会话，
 * 由平台起核实轮次。分发规则只有三条：
 * <ol>
 *   <li>攒批：凑满批大小上限立即发出，或者攒批窗口到了有多少发多少；硬信号不等待，排在最前。</li>
 *   <li>并发上限：每条业务线同时最多有若干个未结束的批次（会话位），全局也有上限。</li>
 *   <li>不重复派：已经在某个未结束批次里的事件不再进入新批次。</li>
 * </ol>
 *
 * <p>值班会话：每条业务线（按环境）一个长会话，批次的来源引用是 SIGNAL:业务线:环境:班次:代次；
 * 到了换班间隔或每会话批次数上限就换新的引用，也就开了新会话。事件表记录每个事件上次的核实结论，新会话据此知道历史。
 *
 * <p>分两步：先在一个事务里建批次、更新事件与任务记录；提交后再起轮次。起轮次失败不重试，批次标为失败并走兜底，
 * 事件隔重派间隔再入批。两步之间进程退出留下的批次由每轮扫描的对账收口。
 */
@Service
public class SignalDispatchService {
    @org.springframework.beans.factory.annotation.Autowired
    private cn.aslight.workhub.service.ops.grading.PatrolGradingSettings grading;

    private static final Logger log = LoggerFactory.getLogger(SignalDispatchService.class);
    static final String SOURCE_REF_PREFIX = "SIGNAL:";
    /** 信号核实任务的交报告时限（分钟），固定值；员工已没有单轮最长执行时间（REQ-09dc7a9d），不再据此上抬。 */
    private static final int SIGNAL_DUE_MINUTES = 30;

    private final SignalIncidentMapper incidents;
    private final SignalBatchMapper batches;
    private final PatrolTaskMapper tasks;
    private final SignalConfigService configs;
    private final SignalDefaults defaults;
    private final AgentMapper agents;
    private final AgentOrgRelationMapper relations;
    private final SignalNotifier notifier;
    private final SignalBatchService batchService;
    private final PatrolTaskService patrolTasks;
    private final TransactionTemplate tx;
    private final Clock clock;

    /** 业务线写给人看的文字（名称（编码））；单元测试里不接，不接时只写编码。 */
    private BusinessLineNames businessLineNames = BusinessLineNames.none();

    @Autowired(required = false)
    void setBusinessLineNames(BusinessLineNames businessLineNames) {
        this.businessLineNames = businessLineNames;
    }

    /** 起轮次用的会话服务与执行协调器：延迟注入，避免与数字员工侧的依赖成环。 */
    @Autowired(required = false)
    @Lazy
    private AgentConversationService conversations;
    @Autowired(required = false)
    @Lazy
    private AgentExecutionCoordinator coordinator;

    @org.springframework.beans.factory.annotation.Autowired
    public SignalDispatchService(SignalIncidentMapper incidents, SignalBatchMapper batches, PatrolTaskMapper tasks,
                                 SignalConfigService configs, SignalDefaults defaults, AgentMapper agents,
                                 AgentOrgRelationMapper relations, SignalNotifier notifier, SignalBatchService batchService,
                                 PatrolTaskService patrolTasks, PlatformTransactionManager transactionManager) {
        this(incidents, batches, tasks, configs, defaults, agents, relations, notifier, batchService, patrolTasks,
                transactionManager, Clock.systemUTC());
    }

    SignalDispatchService(SignalIncidentMapper incidents, SignalBatchMapper batches, PatrolTaskMapper tasks,
                          SignalConfigService configs, SignalDefaults defaults, AgentMapper agents,
                          AgentOrgRelationMapper relations, SignalNotifier notifier, SignalBatchService batchService,
                          PatrolTaskService patrolTasks, PlatformTransactionManager transactionManager, Clock clock) {
        this.incidents = incidents;
        this.batches = batches;
        this.tasks = tasks;
        this.configs = configs;
        this.defaults = defaults;
        this.agents = agents;
        this.relations = relations;
        this.notifier = notifier;
        this.batchService = batchService;
        this.patrolTasks = patrolTasks;
        this.tx = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    /** 测试里注入会话服务与执行协调器。 */
    void wire(AgentConversationService conversations, AgentExecutionCoordinator coordinator) {
        this.conversations = conversations;
        this.coordinator = coordinator;
    }

    /** 一轮分发的结果：建了的批次数、派出去的事件数。 */
    public record Dispatched(int batches, int incidents) {
    }

    /** 取出待派事件，按业务线攒批并起轮次。 */
    public Dispatched dispatch() {
        LocalDateTime now = now();
        Map<String, SignalConfigService.Resolved> enabled = configs.resolveEnabled();
        List<SignalIncidentEntity> pending = incidents.listPending(now, 500);
        if (pending.isEmpty()) return new Dispatched(0, 0);
        Map<String, List<SignalIncidentEntity>> byLine = new LinkedHashMap<>();
        for (SignalIncidentEntity incident : pending) {
            String key = SignalConfigService.keyOf(incident.getBusinessLineCode(), incident.getEnvironmentCode());
            if (enabled.containsKey(key)) byLine.computeIfAbsent(key, k -> new ArrayList<>()).add(incident);
        }
        int batchCount = 0;
        int incidentCount = 0;
        for (Map.Entry<String, List<SignalIncidentEntity>> entry : byLine.entrySet()) {
            SignalConfigService.Resolved resolved = enabled.get(entry.getKey());
            SignalModels.SignalParams params = resolved.params();
            String line = resolved.businessLineCode();
            String environment = resolved.environmentCode();
            // 等待派发的事件超过积压阈值：通报“巡检积压”
            long waiting = incidents.countPending(line, environment);
            if (waiting > params.backlogThreshold()) backlogNotice(line, environment, waiting, now);
            List<SignalIncidentEntity> ready = readyIncidents(entry.getValue(), now, params);
            if (ready.isEmpty()) continue;
            String agentId = resolveAgent(resolved, line, environment);
            if (agentId == null) {
                notReady(line, environment, now);
                continue;
            }
            SignalBatchEntity batch = createBatch(line, environment, agentId, ready, params, now);
            if (batch == null) continue;
            batchCount++;
            incidentCount += ready.size();
            startTurn(batch);
        }
        return new Dispatched(batchCount, incidentCount);
    }

    /** 这一批要发出的事件：凑满一批立即发出，否则只取攒批窗口已到的；硬信号不等待。硬信号排最前，其余按首次出现先后。 */
    static List<SignalIncidentEntity> readyIncidents(List<SignalIncidentEntity> candidates, LocalDateTime now, SignalModels.SignalParams params) {
        boolean full = candidates.size() >= params.batchSize();
        Comparator<SignalIncidentEntity> order = Comparator
                .comparing((SignalIncidentEntity incident) -> !(isHard(incident) && incident.getDispatchCount() == 0))
                .thenComparing(SignalIncidentEntity::getFirstSeenAt);
        List<SignalIncidentEntity> ready = new ArrayList<>();
        for (SignalIncidentEntity incident : candidates.stream().sorted(order).toList()) {
            boolean due = incident.getNextDispatchAt() != null && !incident.getNextDispatchAt().isAfter(now);
            boolean windowElapsed = incident.getPendingSince() == null
                    || !incident.getPendingSince().plusSeconds(params.batchWindowSeconds()).isAfter(now);
            boolean immediate = isHard(incident) && incident.getDispatchCount() == 0;
            if (full || due || windowElapsed || immediate) {
                ready.add(incident);
                if (ready.size() >= params.batchSize()) break;
            }
        }
        return ready;
    }

    private static boolean isHard(SignalIncidentEntity incident) {
        return SignalSupport.REASON_HARD_SIGNAL.equals(incident.getReason());
    }

    /**
     * 建批次：事务内判断会话位、写批次与明细、把事件标为已派。没有空闲会话位时返回 null，事件继续等待。
     */
    private SignalBatchEntity createBatch(String line, String environment, String agentId, List<SignalIncidentEntity> ready,
                                          SignalModels.SignalParams params, LocalDateTime now) {
        List<SignalIncidentEntity> chosen = ready.subList(0, Math.min(ready.size(), params.batchSize()));
        return tx.execute(status -> {
            long lineUnfinished = batches.countUnfinished(line, environment);
            if (lineUnfinished >= params.lineSlots() || batches.countUnfinishedGlobal() >= params.globalSlots()) return null;
            Duty duty = duty(agentId, line, environment, params, now);
            SignalBatchEntity batch = new SignalBatchEntity();
            batch.setBusinessLineCode(line);
            batch.setEnvironmentCode(environment);
            batch.setAgentId(agentId);
            batch.setConversationId(duty.conversationId());
            batch.setSourceRef(duty.sourceRef());
            batch.setIncidentCount(chosen.size());
            batch.setStatus(SignalSupport.BATCH_QUEUED);
            batch.setHasHardSignal(chosen.stream().anyMatch(SignalDispatchService::isHard));
            batch.setCreatedAt(now);
            batch.setUpdatedAt(now);
            batches.insert(batch);
            int position = 0;
            for (SignalIncidentEntity incident : chosen) {
                position++;
                SignalBatchItemEntity item = new SignalBatchItemEntity();
                item.setBatchId(batch.getId());
                item.setIncidentId(incident.getId());
                item.setPosition(position);
                batches.insertItem(item);
                if (incidents.markDispatched(incident.getId(), batch.getId(), now) != 1) {
                    // 候选查询之后可能已恢复或被另一执行器领取，整批退回下一轮重选。
                    status.setRollbackOnly();
                    return null;
                }
            }
            // 巡检任务记录：带这条业务线的应检清单快照；报告提交后按快照逐项核对缺项
            patrolTasks.create(PatrolTaskService.SIGNAL, line, environment, agentId, batch.getId(), null, null, null,
                    patrolTasks.dueAfter(agents.findAgent(agentId), SIGNAL_DUE_MINUTES));
            notifier.audit("SIGNAL_BATCH_CREATE", "SIGNAL_BATCH", String.valueOf(batch.getId()), Map.of("line", line, "environment", environment,
                    "agentId", agentId, "incidentIds", chosen.stream().map(SignalIncidentEntity::getId).toList(), "sourceRef", duty.sourceRef()));
            return batch;
        });
    }

    /** 起核实轮次：失败不重试，批次标为失败并走兜底，事件隔重派间隔再入批。 */
    void startTurn(SignalBatchEntity batch) {
        if (conversations == null) {
            batchService.fail(batch.getId(), "平台未配置会话服务，无法起核实轮次");
            return;
        }
        List<SignalIncidentEntity> members = incidents.listByBatch(batch.getId());
        String content;
        String title;
        String owner;
        try {
            AgentDefinitionEntity agent = agents.findAgent(batch.getAgentId());
            if (agent == null) throw new IllegalStateException("巡检员工不存在");
            owner = agent.ownerName();
            String businessLine = businessLineNames.label(batch.getBusinessLineCode());
            title = SignalTurnPrompt.title(businessLine, batch.getEnvironmentCode(), batch.getId());
            content = SignalTurnPrompt.build(batch, members, defaults.subagentEnabled(), checklist(batch), businessLine,
                    grading != null && grading.live(batch.getBusinessLineCode(), batch.getEnvironmentCode()));
        } catch (RuntimeException ex) {
            batchService.fail(batch.getId(), ex.getMessage());
            return;
        }
        try {
            var turn = conversations.startPatrolTurn(batch.getAgentId(), AgentConversationEntity.SIGNAL, batch.getSourceRef(), title, content,
                    owner, new AgentScope(batch.getBusinessLineCode(), batch.getEnvironmentCode()));
            bindTurn(batch.getId(), turn.conversationId(), turn.run().id());
            if (coordinator != null) coordinator.drain();
        } catch (RuntimeException ex) {
            log.warn("Signal batch turn failed to start. batchId={}, reason={}", batch.getId(), ex.getMessage());
            batchService.fail(batch.getId(), "核实轮次未能创建：" + ex.getMessage());
        }
    }

    /** 附在核实任务后面的应检清单：读不到不影响核实，按没有清单处理。 */
    private String checklist(SignalBatchEntity batch) {
        try {
            return patrolTasks.checklistText(batch.getBusinessLineCode(), batch.getEnvironmentCode());
        } catch (RuntimeException ex) {
            log.warn("Patrol checklist was not appended. batchId={}, errorType={}, reason={}", batch.getId(),
                    ex.getClass().getSimpleName(), ex.getMessage());
            return "";
        }
    }

    private void bindTurn(long batchId, String conversationId, String runId) {
        LocalDateTime now = now();
        tx.executeWithoutResult(status -> {
            batches.bindTurn(batchId, conversationId, runId, now);
            PatrolTaskEntity task = tasks.findByBatchId(batchId);
            if (task != null) tasks.updateStatus(task.getId(), SignalSupport.BATCH_QUEUED, runId, null, null, null, null);
        });
    }

    /**
     * 值班会话：同一班次里批次数没到上限就续接上一次的会话，否则换新。上一次的会话还在回复中（每线会话位大于 1 时会出现）也换新，
     * 免得同一个会话里同时进行两轮。
     */
    Duty duty(String agentId, String line, String environment, SignalModels.SignalParams params, LocalDateTime now) {
        String prefix = SOURCE_REF_PREFIX + line + ":" + environment + ":";
        String period = Long.toString(now.toEpochSecond(ZoneOffset.UTC) / (params.shiftHours() * 3600L));
        String periodPrefix = prefix + period + ":";
        AgentConversationEntity latest = agents.findLatestConversationBySourcePrefix(agentId, AgentConversationEntity.SIGNAL, prefix);
        if (latest != null && latest.sourceRef() != null && latest.sourceRef().startsWith(periodPrefix)
                && batches.countByConversation(latest.id()) < params.shiftMaxBatches()
                && agents.countActiveRunsByConversation(latest.id()) == 0) {
            return new Duty(latest.sourceRef(), latest.id());
        }
        int generation = latest != null && latest.sourceRef() != null && latest.sourceRef().startsWith(periodPrefix)
                ? Integer.parseInt(latest.sourceRef().substring(periodPrefix.length())) + 1 : 1;
        return new Duty(periodPrefix + generation, null);
    }

    /** 值班会话的定位：来源引用与会话标识（换班时还没有会话）。 */
    record Duty(String sourceRef, String conversationId) {
    }

    /** 接收批次的巡检员工：信号配置里指定的优先；没有指定时取组织关系里负责该线的下属。两者都没有或都不可用返回 null。 */
    String resolveAgent(SignalConfigService.Resolved resolved, String line, String environment) {
        return resolveAgent(configs, relations, resolved, line, environment);
    }

    /** 同 {@link #resolveAgent(SignalConfigService.Resolved, String, String)}，归并任务判断事件要不要进入待派时也用它。 */
    static String resolveAgent(SignalConfigService configs, AgentOrgRelationMapper relations, SignalConfigService.Resolved resolved,
                               String line, String environment) {
        if (resolved.agentId() != null) {
            return configs.unavailableReason(resolved.agentId(), line, environment) == null ? resolved.agentId() : null;
        }
        for (AgentOrgRelationEntity relation : relations.listByLine(line)) {
            if (configs.unavailableReason(relation.subordinateAgentId(), line, environment) == null) return relation.subordinateAgentId();
        }
        return null;
    }

    /**
     * 这个范围没有能接收批次的巡检员工（员工停用、失去授权或被删除）：等着的事件不能一直等，退回普通的活跃事件，
     * 以后再来新信号时重新判断；写一条审计说明原因。归并任务用同一个判断，这类范围的事件从一开始就不进入待派，
     * 这里兜住员工中途变得不可用的情况，所以审计只会在变化时写一次。
     */
    private void notReady(String line, String environment, LocalDateTime now) {
        int withdrawn = incidents.withdrawPending(line, environment, now);
        notifier.audit("SIGNAL_LINE_NOT_READY", "SIGNAL_CONFIG", line + ":" + environment,
                Map.of("line", line, "environment", environment, "withdrawnIncidents", withdrawn,
                        "reason", "没有可用的巡检员工：事件不派人，硬信号照常直通通报。请在信号配置里指定，或在组织关系里给该业务线配下属"));
    }

    private void backlogNotice(String line, String environment, long waiting, LocalDateTime now) {
        PatrolAlertRouting.Result result = notifier.notice("[巡检]巡检积压", "业务线 " + businessLineNames.label(line)
                        + (environment == null || environment.isBlank() ? " " : "在 " + environment + " ") + "有 " + waiting
                        + " 个事件等待核实，超过了积压阈值。请检查巡检员工是否可用，或临时调大每线会话位。", line, environment, "P2",
                "SIGNAL_BACKLOG:" + line + ":" + environment + ":" + now.format(DateTimeFormatter.ofPattern("yyyyMMddHH")));
        notifier.audit("SIGNAL_BACKLOG_NOTIFY", "SIGNAL_CONFIG", line + ":" + environment,
                Map.of("waitingIncidents", waiting, "sent", result.sent(), "inboxRecipients", result.inboxRecipients()));
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }
}
