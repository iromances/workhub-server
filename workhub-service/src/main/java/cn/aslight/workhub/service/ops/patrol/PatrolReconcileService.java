package cn.aslight.workhub.service.ops.patrol;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.agent.AgentOrgRelationMapper;
import cn.aslight.workhub.dao.agent.AgentOrgTaskMapper;
import cn.aslight.workhub.dao.ops.signal.PatrolRequiredCheckMapper;
import cn.aslight.workhub.dao.ops.signal.PatrolTaskMapper;
import cn.aslight.workhub.dao.ops.signal.SignalBatchMapper;
import cn.aslight.workhub.dao.ops.signal.SignalIncidentMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketMapper;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentOrgRelationEntity;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels.LineReconcile;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels.MissingCheck;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels.PatrolReconcileView;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels.SuperiorOption;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels.RequiredCheck;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels.TaskBrief;
import cn.aslight.workhub.model.ops.signal.PatrolRequiredCheckEntity;
import cn.aslight.workhub.model.ops.signal.PatrolTaskEntity;
import cn.aslight.workhub.service.agent.AgentExecutionCoordinator;
import cn.aslight.workhub.service.agent.AgentOrgTasks;
import cn.aslight.workhub.service.agent.AgentReportService;
import cn.aslight.workhub.service.agent.FindingDecision;
import cn.aslight.workhub.service.ops.grading.PatrolReportDecisions;
import cn.aslight.workhub.service.agent.PatrolReportAction;
import cn.aslight.workhub.service.project.BusinessLineNames;
import cn.aslight.workhub.service.ops.signal.SignalConfigService;
import cn.aslight.workhub.service.ops.signal.SignalDefaults;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 巡检负责人的对账与例外回报（REQ-8537152e，T-11，Design §2.12）。
 *
 * <p>常规回报只落库：负责人在自己的定时轮次里读到平台算好的对账结果（{@link #reconcileText}），不逐条开轮次。
 * 例外才即时回报，沿用组织关系的汇报会话给负责人开一轮：
 * <ul>
 *   <li>即时、每个任务一次：下属轮次失败、报告里有 P0 发现。</li>
 *   <li>每个对账窗口每个负责人至多一次：任务超时、缺项超过时限、批次积压，攒成一条回报。</li>
 * </ul>
 * 负责人没有配置组织关系时不回报，也不报错。即时派发（MANUAL）的任务有自己的回报机制，这里不再重复回报。
 */
@Service
public class PatrolReconcileService {
    @Autowired
    private PatrolReportDecisions committed;

    private static final Logger log = LoggerFactory.getLogger(PatrolReconcileService.class);
    /** 非紧急回报的标题前缀，用来限制每个对账窗口只唤起一次。 */
    static final String DIGEST_TITLE = "[巡检对账]";
    static final String URGENT_TITLE = "[巡检例外]";
    private static final int MAX_REPORT_CHARS = 3600;
    /** 一轮最多检查的未处理任务数；检查过的任务都会打上标记，正常情况下每轮只有个位数。 */
    private static final int UNHANDLED_LIMIT = 500;

    private final AgentMapper agents;
    private final AgentOrgRelationMapper relations;
    private final AgentOrgTaskMapper orgTasks;
    private final PatrolTaskMapper tasks;
    private final PatrolRequiredCheckMapper checks;
    private final AgentReportService reports;
    private final SignalIncidentMapper incidents;
    private final SignalBatchMapper batches;
    private final IterationTicketMapper tickets;
    private final SignalConfigService configs;
    private final SignalDefaults defaults;
    private final ObjectMapper json;
    private final Clock clock;
    /** 对账窗口（小时）：非紧急的例外在一个窗口里至多回报一次。 */
    private int windowHours = 24;

    /** 业务线写给人看的文字（名称（编码））；单元测试里不接，不接时只写编码。 */
    private BusinessLineNames businessLineNames = BusinessLineNames.none();

    @Autowired(required = false)
    public void setBusinessLineNames(BusinessLineNames businessLineNames) {
        this.businessLineNames = businessLineNames;
    }

    /** 给负责人开回报轮次与让它立刻执行的两个入口：延迟注入，避免与数字员工侧的依赖成环。 */
    @Autowired(required = false)
    @Lazy
    private AgentOrgTasks orgTaskService;
    @Autowired(required = false)
    @Lazy
    private AgentExecutionCoordinator coordinator;

    @Autowired
    public PatrolReconcileService(AgentMapper agents, AgentOrgRelationMapper relations, AgentOrgTaskMapper orgTasks,
                                  PatrolTaskMapper tasks, PatrolRequiredCheckMapper checks, AgentReportService reports,
                                  SignalIncidentMapper incidents, SignalBatchMapper batches, IterationTicketMapper tickets,
                                  SignalConfigService configs, SignalDefaults defaults, ObjectMapper json) {
        this(agents, relations, orgTasks, tasks, checks, reports, incidents, batches, tickets, configs, defaults, json, Clock.systemUTC());
    }

    /** 指定时钟的构造：其他包的测试基座用。 */
    public PatrolReconcileService(AgentMapper agents, AgentOrgRelationMapper relations, AgentOrgTaskMapper orgTasks,
                                  PatrolTaskMapper tasks, PatrolRequiredCheckMapper checks, AgentReportService reports,
                                  SignalIncidentMapper incidents, SignalBatchMapper batches, IterationTicketMapper tickets,
                                  SignalConfigService configs, SignalDefaults defaults, ObjectMapper json, Clock clock) {
        this.agents = agents;
        this.relations = relations;
        this.orgTasks = orgTasks;
        this.tasks = tasks;
        this.checks = checks;
        this.reports = reports;
        this.incidents = incidents;
        this.batches = batches;
        this.tickets = tickets;
        this.configs = configs;
        this.defaults = defaults;
        this.json = json;
        this.clock = clock;
    }

    @Autowired(required = false)
    @Lazy
    public void wire(AgentOrgTasks orgTaskService, AgentExecutionCoordinator coordinator) {
        this.orgTaskService = orgTaskService;
        this.coordinator = coordinator;
    }

    @Value("${workhub.patrol.reconcile.window-hours:24}")
    public void setWindowHours(int windowHours) {
        this.windowHours = windowHours > 0 ? windowHours : 24;
    }

    /** 一轮例外回报的结果。 */
    public record Exceptions(int immediate, int digests, int unreported) {
    }

    // ---- 对账视图 ----

    /** 负责人名下每条业务线在最近一个窗口里的对账：应交、已交、缺项、失败与超时、未结束的事件与工单。 */
    public PatrolReconcileView view(String superiorAgentId, Integer hours) {
        AgentDefinitionEntity superior = agents.findAgent(superiorAgentId);
        if (superior == null) throw new IllegalArgumentException("数字员工不存在: " + superiorAgentId);
        int window = hours == null ? windowHours : Math.max(1, Math.min(hours, 24 * 30));
        LocalDateTime now = now();
        LocalDateTime since = now.minusHours(window);
        List<PatrolTaskEntity> recent = tasks.listSince(since);
        List<LineReconcile> lines = new ArrayList<>();
        for (AgentOrgRelationEntity relation : relations.listSubordinates(superiorAgentId)) {
            AgentDefinitionEntity subordinate = agents.findAgent(relation.subordinateAgentId());
            if (subordinate == null) continue;
            List<PatrolTaskEntity> own = recent.stream().filter(task -> subordinate.id().equals(task.getAgentId())).toList();
            for (AgentScope scope : scopesOf(subordinate, relation, own)) {
                lines.add(lineOf(scope, subordinate, own, since, now));
            }
        }
        return new PatrolReconcileView(superior.id(), superior.name(), window, since, now, lines);
    }

    /** 有下属的数字员工（巡检负责人），对账视图按它选择。 */
    public List<SuperiorOption> superiors() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (AgentOrgRelationEntity relation : relations.listAll()) counts.merge(relation.superiorAgentId(), 1, Integer::sum);
        List<SuperiorOption> options = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : counts.entrySet()) {
            AgentDefinitionEntity agent = agents.findAgent(entry.getKey());
            if (agent != null) options.add(new SuperiorOption(agent.id(), agent.name(), agent.enabled(), entry.getValue()));
        }
        return options;
    }

    /** 附在负责人定时轮次正文后面的对账事实；不是任何人的上级或窗口里没有任务时返回空串。 */
    public String reconcileText(String superiorAgentId) {
        List<AgentOrgRelationEntity> subordinates = relations.listSubordinates(superiorAgentId);
        if (subordinates.isEmpty()) return "";
        PatrolReconcileView view = view(superiorAgentId, windowHours);
        if (view.lines().isEmpty()) return "";
        StringBuilder text = new StringBuilder("\n\n【巡检对账】平台按最近 ").append(view.windowHours()).append(" 小时算好的事实，供你判断。")
                .append("缺项、超时或失败需要补查时用 assign_subordinate_task 派发，查不了的升级给人。\n");
        for (LineReconcile line : view.lines()) {
            text.append("- 业务线 ").append(businessLineNames.label(line.businessLineCode())).append('/').append(line.environmentCode())
                    .append("（下属：").append(line.subordinateName()).append("）：");
            text.append("应交检查 ").append(line.requiredChecks().size()).append(" 项；");
            if (!line.schedule().isBlank()) text.append("定时：").append(line.schedule()).append("；");
            text.append("窗口内定时 ").append(line.scheduledTasks()).append(" 次，已交报告 ").append(line.reportedTasks()).append(" 次；");
            text.append("缺项 ").append(line.missing().size()).append(" 次；失败或超时 ").append(line.failedOrOverdue().size()).append(" 次；");
            text.append("未结束事件 ").append(line.activeIncidents()).append("（待派 ").append(line.pendingIncidents()).append("），未结束批次 ")
                    .append(line.unfinishedBatches()).append("，未关闭工单 ").append(line.openTickets());
            if (line.backlog()) text.append("；事件积压已超过阈值");
            text.append('\n');
            for (TaskBrief task : line.missing()) text.append("  · 缺项 ").append(task.taskNo()).append(' ').append(describe(task.missing())).append('\n');
            for (TaskBrief task : line.failedOrOverdue()) {
                text.append("  · ").append(PatrolTaskService.REPORTED.equals(task.status()) ? "缺项超过时限 " : "超时或失败 ")
                        .append(task.taskNo()).append("（").append(trigger(task.triggerType())).append("，状态 ").append(task.status()).append("）\n");
            }
        }
        return text.toString();
    }

    private LineReconcile lineOf(AgentScope scope, AgentDefinitionEntity subordinate, List<PatrolTaskEntity> own, LocalDateTime since, LocalDateTime now) {
        String line = scope.businessLineCode();
        String environment = scope.environmentCode();
        List<PatrolTaskEntity> ofLine = own.stream()
                .filter(task -> line.equals(task.getBusinessLineCode()) && environment.equals(task.getEnvironmentCode())).toList();
        List<RequiredCheck> required = PatrolCheckService.resolveEnabled(checks, line, environment).stream()
                .map(check -> new RequiredCheck(check.getCheckCode(), check.getTitle(), check.getDefaultSeverity())).toList();
        List<TaskBrief> missing = new ArrayList<>();
        List<TaskBrief> overdue = new ArrayList<>();
        int reported = 0;
        for (PatrolTaskEntity task : ofLine) {
            if (PatrolTaskService.REPORTED.equals(task.getStatus())) {
                reported++;
                if (missingOf(task) != null) missing.add(brief(task));
            } else if (PatrolTaskService.FAILED.equals(task.getStatus()) || PatrolTaskService.CANCELLED.equals(task.getStatus())
                    || (task.getDueAt() != null && task.getDueAt().isBefore(now))) {
                overdue.add(brief(task));
            }
        }
        long pending = incidents.countPending(line, environment);
        return new LineReconcile(line, environment, subordinate.id(), subordinate.name(), required, scheduleOf(subordinate),
                (int) ofLine.stream().filter(task -> PatrolTaskService.SCHEDULE.equals(task.getTriggerType())).count(), reported,
                missing, overdue, incidents.count(line, environment, "ACTIVE", null, null, null), pending,
                (int) batches.countUnfinished(line, environment), tickets.countOpenByScope(line, environment),
                pending > backlogThreshold(line, environment));
    }

    private int backlogThreshold(String line, String environment) {
        SignalConfigService.Resolved resolved = configs.resolve(line, environment);
        return resolved == null ? defaults.backlogThreshold() : resolved.params().backlogThreshold();
    }

    /** 负责人名下的业务线与环境：下属授权范围里的，加上它窗口内任务里出现过的；关系限定业务线时只看那一条。 */
    private List<AgentScope> scopesOf(AgentDefinitionEntity subordinate, AgentOrgRelationEntity relation, List<PatrolTaskEntity> own) {
        Set<AgentScope> scopes = new LinkedHashSet<>();
        scopes.addAll(configuredScopes(subordinate));
        for (PatrolTaskEntity task : own) {
            if (!"*".equals(task.getBusinessLineCode())) scopes.add(new AgentScope(task.getBusinessLineCode(), task.getEnvironmentCode()));
        }
        if (relation.limited()) scopes.removeIf(scope -> !relation.lineCode().equals(scope.businessLineCode()));
        return List.copyOf(scopes);
    }

    private List<AgentScope> configuredScopes(AgentDefinitionEntity agent) {
        if (agent.configurationJson() == null || agent.configurationJson().isBlank()) return List.of();
        try {
            AgentConfiguration configuration = json.readValue(agent.configurationJson(), AgentConfiguration.class);
            return configuration.scopes() == null ? List.of() : configuration.scopes();
        } catch (RuntimeException ex) {
            return List.of();
        }
    }

    private static String scheduleOf(AgentDefinitionEntity agent) {
        if (!agent.scheduleEnabled() || agent.cronExpression() == null) return "";
        return (agent.scheduleMode() == null ? "" : agent.scheduleMode() + " ") + agent.cronExpression()
                + (agent.zoneId() == null ? "" : " " + agent.zoneId());
    }

    // ---- 例外回报 ----

    /**
     * 每轮调用，只看还没做过例外检查的任务。下属轮次失败与 P0 发现即时回报，每个任务一次；
     * 超时、缺项超过时限、批次积压攒成一条，每个负责人每个对账窗口至多一次；已交报告且没有缺项和 P0 的检查过就不再看。
     * 只有真的发出回报才写 exception_reported_at；确认无需回报，或负责人没有配置组织关系、已停用、汇报到了上限而发不出的，
     * 只写 exception_checked_at（页面上仍显示未回报），也不报错。
     */
    public Exceptions reportExceptions() {
        if (orgTaskService == null) return new Exceptions(0, 0, 0);
        LocalDateTime now = now();
        LocalDateTime since = now.minusHours(windowHours);
        int immediate = 0;
        int unreported = 0;
        Map<String, List<PatrolTaskEntity>> overdueBySuperior = new LinkedHashMap<>();
        for (PatrolTaskEntity task : tasks.listUnhandled(now, UNHANDLED_LIMIT)) {
            try {
                Reason urgent = urgentReason(task);
                if (urgent != null) {
                    Target target = superiorOf(task.getAgentId(), task.getBusinessLineCode());
                    // 发不出的（没有上级、上级停用或汇报到了上限）不再重试：负责人按自己的定时对账兜底
                    if (target == null || orgTaskService.platformReport(target.superior().id(), task.getAgentId(), target.relation().id(),
                            task.getBusinessLineCode(), URGENT_TITLE + urgent.title(), urgent.content()) == null) {
                        unreported++;
                        tasks.markExceptionChecked(task.getId(), now);
                    } else {
                        immediate++;
                        tasks.markExceptionReported(task.getId(), now);
                    }
                } else if (!isOverdue(task, now)) {
                    // 已交报告、没有 P0 也没有缺项：检查过了，不再看。有缺项但还没过截止时间的留到超时再汇总回报
                    if (!PatrolTaskService.REPORTED.equals(task.getStatus()) || missingOf(task) == null) {
                        tasks.markExceptionChecked(task.getId(), now);
                    }
                } else {
                    Target target = superiorOf(task.getAgentId(), task.getBusinessLineCode());
                    if (target == null) {
                        tasks.markExceptionChecked(task.getId(), now);
                        unreported++;
                    } else {
                        overdueBySuperior.computeIfAbsent(target.superior().id(), key -> new ArrayList<>()).add(task);
                    }
                }
            } catch (RuntimeException ex) {
                log.warn("Patrol exception report failed. taskId={}, errorType={}, reason={}", task.getId(),
                        ex.getClass().getSimpleName(), ex.getMessage());
            }
        }
        // 非紧急的例外：每个负责人每个窗口至多一条
        int digests = 0;
        for (String superiorId : superiorIds(overdueBySuperior)) {
            List<PatrolTaskEntity> stillDue = overdueBySuperior.getOrDefault(superiorId, List.of()).stream()
                    .filter(task -> isOverdue(task, now)).toList();
            try {
                if (orgTasks.countReportsToSince(superiorId, DIGEST_TITLE, since) > 0) continue;
                List<AgentScope> backlog = backlogLines(superiorId);
                if (stillDue.isEmpty() && backlog.isEmpty()) continue;
                PatrolTaskEntity lead = stillDue.isEmpty() ? null : stillDue.getFirst();
                Target target = lead == null ? firstRelationOf(superiorId, backlog.getFirst())
                        : superiorOf(lead.getAgentId(), lead.getBusinessLineCode());
                if (target == null) continue;
                String line = lead != null ? lead.getBusinessLineCode() : backlog.getFirst().businessLineCode();
                String subordinateId = lead != null ? lead.getAgentId() : target.relation().subordinateAgentId();
                if (orgTaskService.platformReport(target.superior().id(), subordinateId, target.relation().id(), line,
                        DIGEST_TITLE + " 超时、缺项与积压", digestContent(stillDue, backlog)) != null) {
                    digests++;
                    // 发出了或确定发不出的都不再重试；窗口内被压下的留到下一轮再看
                    for (PatrolTaskEntity task : stillDue) tasks.markExceptionReported(task.getId(), now);
                } else {
                    unreported += stillDue.size();
                    for (PatrolTaskEntity task : stillDue) tasks.markExceptionChecked(task.getId(), now);
                }
            } catch (RuntimeException ex) {
                log.warn("Patrol digest report failed. superiorId={}, errorType={}, reason={}", superiorId,
                        ex.getClass().getSimpleName(), ex.getMessage());
                continue;
            }
        }
        if (immediate + digests > 0 && coordinator != null) coordinator.drain();
        return new Exceptions(immediate, digests, unreported);
    }

    /** 有下属的负责人：窗口里有超时任务的，加上它名下有业务线事件积压的。 */
    private List<String> superiorIds(Map<String, List<PatrolTaskEntity>> overdueBySuperior) {
        Set<String> ids = new LinkedHashSet<>(overdueBySuperior.keySet());
        for (AgentOrgRelationEntity relation : relations.listAll()) ids.add(relation.superiorAgentId());
        return List.copyOf(ids);
    }

    /** 负责人名下等待核实的事件超过积压阈值的业务线与环境。 */
    private List<AgentScope> backlogLines(String superiorId) {
        List<AgentScope> backlog = new ArrayList<>();
        for (AgentOrgRelationEntity relation : relations.listSubordinates(superiorId)) {
            AgentDefinitionEntity subordinate = agents.findAgent(relation.subordinateAgentId());
            if (subordinate == null) continue;
            for (AgentScope scope : scopesOf(subordinate, relation, List.of())) {
                if (incidents.countPending(scope.businessLineCode(), scope.environmentCode())
                        > backlogThreshold(scope.businessLineCode(), scope.environmentCode())) {
                    backlog.add(scope);
                }
            }
        }
        return backlog;
    }

    private Target firstRelationOf(String superiorId, AgentScope scope) {
        for (AgentOrgRelationEntity relation : relations.listSubordinates(superiorId)) {
            if (relation.limited() && !relation.lineCode().equals(scope.businessLineCode())) continue;
            AgentDefinitionEntity superior = agents.findAgent(superiorId);
            if (superior != null && superior.enabled()) return new Target(superior, relation);
        }
        return null;
    }

    /** 即时回报的原因：任务失败或被取消，或已交的报告里有 P0 发现；都不属于时返回 null。 */
    private Reason urgentReason(PatrolTaskEntity task) {
        boolean cancelled = PatrolTaskService.CANCELLED.equals(task.getStatus());
        if (cancelled || PatrolTaskService.FAILED.equals(task.getStatus())) {
            AgentRunEntity run = task.getRunId() == null ? null : agents.findRun(task.getRunId());
            String error;
            if (run == null) error = "轮次没有启动（任务创建后进程退出，或员工被停用、通道不可用）";
            else if ("COMPLETED".equals(run.status())) error = "轮次结束了，但没有提交正式报告";
            else error = run.errorMessage() == null ? "轮次状态 " + run.status() : run.errorMessage();
            return new Reason(" 下属轮次" + (cancelled ? "被取消" : "失败") + "：" + agentName(task.getAgentId()),
                    "下属 " + agentName(task.getAgentId()) + " 的" + trigger(task.getTriggerType()) + "任务 " + task.getTaskNo()
                            + "，业务线 " + scope(task) + "，没有正常结束。\n原因：" + cut(error, 600)
                            + "\n请判断是否需要重新派发或升级给人；需要补查用 assign_subordinate_task。");
        }
        AgentRunEntity run = task.getRunId() == null ? null : agents.findRun(task.getRunId());
        if (run == null || !"COMPLETED".equals(run.status())) return null;
        JsonNode report = reports.findings(task.getRunId());
        if (report == null || !report.path("findings").isArray()) return null;
        // 主管例外回报与值班通知使用同一次受理结果，禁止按未核实的原始 P0 或其他环境的发现上报。
        var scope = new AgentScope(task.getBusinessLineCode(), task.getEnvironmentCode());
        var event = agents.findEventByKey(run.id(), PatrolReportAction.EVENT_KEY);
        var urgent = PatrolReportAction.read(event, json).stream()
                .filter(action -> scope.equals(action.scope()) && action.outcome() == FindingDecision.Outcome.OPEN
                        && "P0".equals(action.severity())).toList();
        boolean managed = committed != null && committed.managed(scope.businessLineCode(), scope.environmentCode());
        var decisions = managed ? committed.read(run.id()) : java.util.Map.<String, PatrolReportDecisions.Committed>of();
        for (JsonNode finding : report.path("findings")) {
            var accepted = decisions.get(finding.path("key").asText(""));
            if (managed ? accepted != null && accepted.urgent(scope, finding)
                    : urgent.stream().anyMatch(action -> action.matches(finding))) {
                return new Reason(" P0 发现：" + cut(finding.path("title").asText(), 80),
                        "下属 " + agentName(task.getAgentId()) + " 的" + trigger(task.getTriggerType()) + "任务 " + task.getTaskNo()
                                + "，业务线 " + scope(task) + "，报告里有 P0 发现，请核对值班通知回执和关联工单。\n发现："
                                + cut(finding.path("title").asText(), 300) + "\n签名：" + finding.path("signature").asText()
                                + "\n请判断影响范围与是否需要立即处置。");
            }
        }
        return null;
    }

    /** 超时：过了截止时间还没交报告；或交了报告但缺项，过了截止时间仍没补上。 */
    private boolean isOverdue(PatrolTaskEntity task, LocalDateTime now) {
        if (task.getDueAt() == null || !task.getDueAt().isBefore(now)) return false;
        if (PatrolTaskService.REPORTED.equals(task.getStatus())) return missingOf(task) != null;
        return PatrolTaskService.QUEUED.equals(task.getStatus()) || PatrolTaskService.RUNNING.equals(task.getStatus());
    }

    private String digestContent(List<PatrolTaskEntity> overdue, List<AgentScope> backlog) {
        StringBuilder text = new StringBuilder("以下巡检任务已过截止时间仍未交报告或缺项未补，或事件等待核实已积压。")
                .append("请判断是否需要补查（assign_subordinate_task）或升级给人。\n");
        for (PatrolTaskEntity task : overdue) {
            text.append("- ").append(task.getTaskNo()).append("：").append(agentName(task.getAgentId())).append(' ').append(trigger(task.getTriggerType()))
                    .append("，业务线 ").append(scope(task)).append("，状态 ").append(task.getStatus()).append("，截止 ").append(task.getDueAt());
            List<MissingCheck> missing = missingOf(task);
            if (missing != null) text.append("，缺项 ").append(describe(missing));
            text.append('\n');
        }
        for (AgentScope scope : backlog) {
            text.append("- 业务线 ").append(businessLineNames.label(scope.businessLineCode())).append('/').append(scope.environmentCode()).append(" 有 ")
                    .append(incidents.countPending(scope.businessLineCode(), scope.environmentCode()))
                    .append(" 个事件等待核实，超过积压阈值。请检查该线的巡检员工是否可用，或临时调大每线会话位。\n");
        }
        return cut(text.toString(), MAX_REPORT_CHARS);
    }

    private record Reason(String title, String content) {
    }

    private record Target(AgentDefinitionEntity superior, AgentOrgRelationEntity relation) {
    }

    /** 这名员工在这条业务线上的直接上级；没有配置组织关系时返回 null。 */
    private Target superiorOf(String agentId, String line) {
        for (AgentOrgRelationEntity relation : relations.listSuperiors(agentId)) {
            if (relation.limited() && !relation.lineCode().equals(line)) continue;
            AgentDefinitionEntity superior = agents.findAgent(relation.superiorAgentId());
            if (superior != null && superior.enabled()) return new Target(superior, relation);
        }
        return null;
    }

    // ---- 小工具 ----

    private List<MissingCheck> missingOf(PatrolTaskEntity task) {
        return PatrolCheckJson.missing(task.getMissingJson(), json);
    }

    private TaskBrief brief(PatrolTaskEntity task) {
        return new TaskBrief(task.getId(), task.getTaskNo(), task.getTriggerType(), task.getStatus(), task.getDueAt(), task.getEndedAt(),
                missingOf(task), task.getExceptionReportedAt());
    }

    private static String describe(List<MissingCheck> missing) {
        StringBuilder text = new StringBuilder();
        for (MissingCheck item : missing) {
            if (!text.isEmpty()) text.append('、');
            text.append(item.code()).append(' ').append(item.title());
        }
        return text.toString();
    }

    private static String trigger(String type) {
        return PatrolTaskService.SCHEDULE.equals(type) ? "定时巡检" : PatrolTaskService.SIGNAL.equals(type) ? "信号核实" : "即时派发";
    }

    private String agentName(String agentId) {
        AgentDefinitionEntity agent = agents.findAgent(agentId);
        return agent == null ? String.valueOf(agentId) : agent.name();
    }

    /** 任务的范围：全部授权范围，或「业务线名称（编码）/环境」。 */
    private String scope(PatrolTaskEntity task) {
        return "*".equals(task.getBusinessLineCode()) ? "全部授权范围" : businessLineNames.label(task.getBusinessLineCode()) + "/" + task.getEnvironmentCode();
    }

    /** 截到 max 个字符以内：省略号也算在长度里。 */
    private static String cut(String value, int max) {
        return value == null || value.length() <= max ? String.valueOf(value) : value.substring(0, max - 1) + "…";
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }
}
