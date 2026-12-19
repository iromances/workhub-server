package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.agent.AgentOrgRelationMapper;
import cn.aslight.workhub.dao.agent.AgentOrgTaskMapper;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentCounterpartView;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentOrgRelationEntity;
import cn.aslight.workhub.model.agent.AgentOrgTaskEntity;
import cn.aslight.workhub.model.agent.AgentOrgTaskView;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.agent.AgentRunSpec;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.service.ops.patrol.PatrolTaskService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * 组织任务（REQ-2f35ccc2）：上级派发、下属汇报，以及这些任务对应轮次的准入复核、结果落库、自动回报与对账。
 * <ul>
 *   <li>任务、会话、首条消息与轮次在同一事务里创建，任务的终态由轮次的终态推出。</li>
 *   <li>组织任务的轮次按关系准入，不要求发起人是目标员工的归属人（与协作平台受控轮次的先例一致），执行中持续复核。</li>
 *   <li>汇报会话（来源 ORG_REPORT）只读，其中不能再派发或汇报；单轮、单条关系与层级都有上限，链条有界。</li>
 * </ul>
 */
@Service
public class AgentOrgTasks {
    private static final Logger log = LoggerFactory.getLogger(AgentOrgTasks.class);
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    static final String ASSIGN_TOOL = "assign_subordinate_task";
    static final String REPORT_TOOL = "report_to_superior";
    static final String LIST_TOOL = "list_org_tasks";
    /** 一轮运行里经工具创建的组织任务上限。 */
    static final int MAX_PER_RUN = 5;
    /** 单条关系同时未结束的任务上限。 */
    static final int MAX_OPEN_PER_RELATION = 3;
    /** 单条关系每个 UTC 自然日创建的任务上限，含自动回报。 */
    static final int MAX_PER_DAY = 20;
    /** 派发最多向下传的层数；到这一层的任务仍可汇报。 */
    static final int MAX_HOP = 2;
    static final int CONTENT_MAX = 4000;
    static final int TITLE_MAX = 100;
    static final int RESULT_MAX = 4000;
    static final int ERROR_MAX = 1000;
    static final int PREVIEW_CHARS = 500;
    static final String SENT = "SENT";
    static final String SKIPPED = "SKIPPED";
    static final String OFF = "OFF";
    static final String READ_ONLY_REASON = "汇报会话内不能再派发或汇报";

    private final AgentMapper agents;
    private final AgentOrgTaskMapper tasks;
    private final AgentOrgRelationMapper relations;
    private final AgentConversationService conversations;
    private final AgentRunStore store;
    private final AgentAccessService access;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final Clock clock;
    /** REQ-8537152e：上级派发的任务记成巡检任务并附上应检清单；延迟注入，未配置时不记。 */
    @Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private PatrolTaskService patrolTasks;

    @Autowired
    public AgentOrgTasks(AgentMapper agents, AgentOrgTaskMapper tasks, AgentOrgRelationMapper relations,
                         AgentConversationService conversations, AgentRunStore store, AgentAccessService access,
                         ObjectMapper json, org.springframework.transaction.PlatformTransactionManager transactions) {
        this(agents, tasks, relations, conversations, store, access, json, transactions, Clock.systemUTC());
    }

    AgentOrgTasks(AgentMapper agents, AgentOrgTaskMapper tasks, AgentOrgRelationMapper relations,
                  AgentConversationService conversations, AgentRunStore store, AgentAccessService access,
                  ObjectMapper json, org.springframework.transaction.PlatformTransactionManager transactions, Clock clock) {
        this.agents = agents;
        this.tasks = tasks;
        this.relations = relations;
        this.conversations = conversations;
        this.store = store;
        this.access = access;
        this.json = json;
        // 收尾分两步各自提交：先落任务的终态与结果，再单独尝试回报，回报发不出不影响前者。
        this.tx = new TransactionTemplate(transactions);
        tx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.clock = clock;
    }

    // ---- 工具 ----

    /**
     * MCP 工具 assign_subordinate_task：当前轮次的员工给直接下属派发任务，
     * 并在同一事务里给下属于新开一轮，范围限定为所指的一个业务线与环境。
     */
    @Transactional
    public Map<String, Object> assignForChatTurn(String subordinateAgentId, String businessLineCode, String environmentCode,
                                                 String task, String title, Integer dueMinutes, Boolean reportBack) {
        var run = requireRun(ASSIGN_TOOL);
        store.toolContext(run.id());
        requireWritable(run);
        String content = requireText(task, CONTENT_MAX, "任务内容不能为空");
        String heading = heading(content, title);
        if (dueMinutes != null && (dueMinutes < 5 || dueMinutes > 1440)) throw new IllegalArgumentException("截止时间须在 5 至 1440 分钟之间");
        var superior = requireAgent(run.agentId());
        var subordinate = requireAgent(subordinateAgentId);
        if (!subordinate.enabled()) throw new IllegalArgumentException("下属已停用");
        if (businessLineCode == null || businessLineCode.isBlank() || environmentCode == null || environmentCode.isBlank()) {
            throw new IllegalArgumentException("派发须指明一个业务线与环境");
        }
        var scope = new AgentScope(businessLineCode.strip(), environmentCode.strip());
        var relation = relations.listSubordinates(superior.id()).stream()
                .filter(candidate -> subordinate.id().equals(candidate.subordinateAgentId()))
                .filter(candidate -> !candidate.limited() || candidate.lineCode().equals(scope.businessLineCode()))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("该员工不是你的直接下属，或组织关系未覆盖这个业务线"));
        access.validateScopes(List.of(scope));
        var configuration = json.readValue(subordinate.configurationJson(), AgentConfiguration.class);
        boolean unrestricted = configuration.scopes() == null || configuration.scopes().isEmpty();
        if (!unrestricted && configuration.scopes().stream().noneMatch(scope::equals)) {
            throw new IllegalArgumentException("业务线与环境不在该员工的授权范围内");
        }
        requireQuota(relation, run.id());
        int hop = hopOf(run);
        if (hop > MAX_HOP) throw new IllegalArgumentException("派发最多向下传 " + MAX_HOP + " 层");
        LocalDateTime now = now();
        boolean report = reportBack == null || reportBack;
        var entity = new AgentOrgTaskEntity(UUID.randomUUID().toString(), AgentOrgTaskEntity.ASSIGN, relation.id(),
                superior.id(), subordinate.id(), scope.businessLineCode(), scope.environmentCode(), heading, content,
                dueMinutes == null ? null : now.plusMinutes(dueMinutes), report, null, run.id(), hop,
                AgentOrgTaskEntity.OPEN, null, null, null, null, run.requestedBy(), now, now);
        tasks.insert(entity);
        String message = assignmentMessage(entity, superior, zone(subordinate));
        String checklist = checklistFor(scope);
        // 使用者消息上限 12000；任务内容本身很长时不附清单，免得派发因此失败
        if (message.length() + checklist.length() <= 11900) message += checklist;
        var turn = conversations.startPatrolTurn(subordinate.id(), AgentConversationEntity.ORG_TASK, entity.id(),
                "上级派发：" + heading, message, run.requestedBy(), scope);
        bind(entity.id(), turn.conversationId(), turn.run().id());
        recordPatrolTask(subordinate.id(), scope, turn.run().id(), entity.dueAt());
        audit(superior.id(), "ASSIGN_TASK", actor(run), Map.of("taskId", entity.id(), "subordinateAgentId", subordinate.id(),
                "scope", scope.businessLineCode() + "/" + scope.environmentCode(), "hop", hop, "reportBack", report));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("taskId", entity.id());
        result.put("status", entity.status());
        result.put("subordinate", counterpart(subordinate.id()));
        result.put("scope", scope);
        result.put("dueAt", instant(entity.dueAt()));
        result.put("reportBack", report);
        result.put("conversationId", turn.conversationId());
        result.put("note", report ? "任务已排队，下属完成后结果会作为汇报回到你的会话。" : "任务已排队，结果不会自动回报；需要时用 list_org_tasks 查询。");
        return result;
    }

    /** 测试里注入巡检任务服务。 */
    void wirePatrol(PatrolTaskService patrolTasks) {
        this.patrolTasks = patrolTasks;
    }

    /** 派发的这条业务线与环境必须检查的项（REQ-8537152e）。读不到不影响派发。 */
    private String checklistFor(AgentScope scope) {
        if (patrolTasks == null) return "";
        try {
            return patrolTasks.checklistText(scope.businessLineCode(), scope.environmentCode());
        } catch (RuntimeException ex) {
            log.warn("Patrol checklist was not appended to the assigned task. scope={}/{}, errorType={}, reason={}",
                    scope.businessLineCode(), scope.environmentCode(), ex.getClass().getSimpleName(), ex.getMessage());
            return "";
        }
    }

    /** 把上级派发的任务记成巡检任务；截止时间沿用任务的截止。记录失败只记日志，不影响已经派出的任务。 */
    private void recordPatrolTask(String subordinateAgentId, AgentScope scope, String runId, LocalDateTime dueAt) {
        if (patrolTasks == null) return;
        try {
            patrolTasks.recordManual(subordinateAgentId, scope, runId, dueAt);
        } catch (RuntimeException ex) {
            log.warn("Patrol task was not recorded for the assigned task. runId={}, errorType={}, reason={}",
                    runId, ex.getClass().getSimpleName(), ex.getMessage());
        }
    }

    /** MCP 工具 report_to_superior：当前轮次的员工向直接上级汇报，并在同一事务里在上级新开一轮（不带范围）。 */
    @Transactional
    public Map<String, Object> reportForChatTurn(String superiorAgentId, String content, String title) {
        var run = requireRun(REPORT_TOOL);
        store.toolContext(run.id());
        requireWritable(run);
        String text = requireText(content, CONTENT_MAX, "汇报内容不能为空");
        String heading = heading(text, title);
        var subordinate = requireAgent(run.agentId());
        var superior = requireAgent(superiorAgentId);
        if (!superior.enabled()) throw new IllegalArgumentException("上级已停用");
        // 限定业务线的上级只接收本轮范围全部落在该业务线内的汇报。
        var relation = relations.listSuperiors(subordinate.id()).stream()
                .filter(candidate -> superior.id().equals(candidate.superiorAgentId()))
                .filter(candidate -> !candidate.limited() || insideLine(run, candidate.lineCode()))
                .findFirst().orElseThrow(() -> new IllegalArgumentException("该员工不是你的直接上级，或本轮范围不在其负责的业务线内"));
        requireQuota(relation, run.id());
        if (tasks.countOpenReportsTo(superior.id()) >= MAX_OPEN_PER_RELATION) {
            throw new IllegalArgumentException("上级未结束的汇报不能超过 " + MAX_OPEN_PER_RELATION + " 个");
        }
        LocalDateTime now = now();
        var entity = new AgentOrgTaskEntity(UUID.randomUUID().toString(), AgentOrgTaskEntity.REPORT, relation.id(),
                subordinate.id(), superior.id(), "", "", heading, text, null, false, null, run.id(), 1,
                AgentOrgTaskEntity.OPEN, null, null, null, null, run.requestedBy(), now, now);
        tasks.insert(entity);
        String message = reportMessage(entity, subordinate);
        var turn = conversations.startPatrolTurn(superior.id(), AgentConversationEntity.ORG_REPORT, entity.id(),
                "下属汇报：" + heading, message, run.requestedBy(), null);
        bind(entity.id(), turn.conversationId(), turn.run().id());
        audit(subordinate.id(), "REPORT_TO_SUPERIOR", actor(run), Map.of("taskId", entity.id(), "superiorAgentId", superior.id()));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("taskId", entity.id());
        result.put("status", entity.status());
        result.put("superior", counterpart(superior.id()));
        result.put("conversationId", turn.conversationId());
        result.put("note", "汇报已送达，上级会在新的会话里读到它。");
        return result;
    }

    /**
     * REQ-8537152e：平台替下属向它的直接上级发一条巡检回报（下属轮次失败、P0 发现、超时与缺项、批次积压），并给上级新开一轮。
     * 与自动回报同一套机制：写一条汇报任务，在上级的汇报会话里起一轮；发起人取上级的归属人。
     * 上级已停用或它未结束的汇报到了上限时发不出，返回 null，由负责人按自己的定时对账兜底。
     *
     * @return 这一轮的轮次标识；没发出时返回 null
     */
    @Transactional
    public String platformReport(String superiorAgentId, String subordinateAgentId, String relationId, String lineCode,
                                 String title, String content) {
        var superior = agents.findAgent(superiorAgentId);
        var subordinate = agents.findAgent(subordinateAgentId);
        if (superior == null || subordinate == null || !superior.enabled() || superior.ownerName() == null) return null;
        if (tasks.countOpenReportsTo(superior.id()) >= MAX_OPEN_PER_RELATION) return null;
        LocalDateTime now = now();
        String heading = cut(title.strip(), TITLE_MAX);
        var entity = new AgentOrgTaskEntity(UUID.randomUUID().toString(), AgentOrgTaskEntity.REPORT, relationId,
                subordinate.id(), superior.id(), lineCode == null ? "" : lineCode, "", heading, cut(content.strip(), CONTENT_MAX), null, false,
                null, null, 1, AgentOrgTaskEntity.OPEN, null, null, null, null, superior.ownerName(), now, now);
        tasks.insert(entity);
        var turn = conversations.startPatrolTurn(superior.id(), AgentConversationEntity.ORG_REPORT, entity.id(), heading,
                entity.content(), superior.ownerName(), null);
        bind(entity.id(), turn.conversationId(), turn.run().id());
        audit(superior.id(), "PATROL_REPORT", "system", Map.of("taskId", entity.id(), "subordinateAgentId", subordinate.id(),
                "line", String.valueOf(lineCode)));
        return turn.run().id();
    }

    /** MCP 工具 list_org_tasks：当前员工发出与收到的组织任务。 */
    public Map<String, Object> listForChatTurn(String status, Integer limit) {
        var run = requireRun(LIST_TOOL);
        store.toolContext(run.id());
        String filter = status == null || status.isBlank() ? null : status.strip().toUpperCase(Locale.ROOT);
        if (filter != null && !Set.of(AgentOrgTaskEntity.OPEN, AgentOrgTaskEntity.SUCCEEDED, AgentOrgTaskEntity.FAILED,
                AgentOrgTaskEntity.CANCELLED).contains(filter)) {
            throw new IllegalArgumentException("status 只能是 OPEN、SUCCEEDED、FAILED 或 CANCELLED");
        }
        int size = limit == null ? 10 : Math.max(1, Math.min(50, limit));
        var items = tasks.listByAgent(run.agentId(), filter, size).stream().map(task -> toolView(task, run.agentId())).toList();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("count", items.size());
        result.put("items", items);
        return result;
    }

    // ---- 准入复核 ----

    /**
     * 组织任务首条轮次入队时的准入：不看发起人是不是目标员工的归属人，改按任务与关系校验。
     * 由 {@link AgentWorkbenchService#enqueueScoped} 在会话来源为组织任务且会话还没有轮次时调用。
     */
    public void validateDispatch(AgentConversationEntity conversation, AgentDefinitionEntity agent, AgentScope scope, String user) {
        if (conversation == null || !AgentConversationEntity.orgSource(conversation.source())) {
            throw new AccessDeniedException("组织任务的轮次须带组织任务来源");
        }
        if (agent == null) throw new IllegalArgumentException("数字员工不存在");
        var task = tasks.lock(conversation.sourceRef());
        if (task == null || !task.open() || !task.toAgentId().equals(agent.id()) || task.runId() != null
                || !agent.id().equals(conversation.agentId())) {
            throw new IllegalArgumentException("组织任务不存在、已结束或已有轮次");
        }
        if (!relationValid(task)) throw new IllegalArgumentException("组织关系已解除");
        if (!agent.enabled()) throw new IllegalArgumentException("数字员工已停用");
        // 派发任务的范围须与任务所记的那一个业务线与环境一致，汇报任务不带范围。
        AgentScope expected = task.assignment() ? new AgentScope(task.lineCode(), task.envCode()) : null;
        if (!Objects.equals(expected, scope)) throw new IllegalArgumentException("本轮范围与组织任务不符");
        if (!Objects.equals(task.requestedBy(), user)) throw new IllegalArgumentException("组织任务的发起人与轮次发起人不符");
    }

    /**
     * 执行中的复核：轮次关联着未结束的组织任务时返回真，调用方据此不要求发起人是员工的归属人。
     * 任务已结束、范围被改或关系已解除时拒绝，轮次按失败收尾。
     */
    public boolean delegated(AgentToolContext context) {
        var task = tasks.findByRun(context.runId());
        if (task == null) return false;
        if (task == null || !task.open()) {
            throw new AccessDeniedException("组织任务已结束，本轮不再继续");
        }
        if (!task.toAgentId().equals(context.agentId())) {
            throw new AccessDeniedException("组织任务不属于本轮的数字员工");
        }
        if (task.assignment() && !context.spec().scopes().equals(List.of(new AgentScope(task.lineCode(), task.envCode())))) {
            throw new AccessDeniedException("本轮范围与组织任务不符");
        }
        if (!relationValid(task)) throw new AccessDeniedException("组织关系已解除，本轮不再继续");
        return true;
    }

    /** 当前请求对应的轮次是否来自汇报会话（只读）；没有令牌或轮次已结束时返回假，由调用侧另行校验。 */
    public boolean reportConversation() {
        String token = AgentChatRunLocator.currentTurnToken();
        if (token == null || token.isBlank()) return false;
        var run = agents.findActiveRunByToolToken(token);
        return run != null && AgentConversationEntity.ORG_REPORT.equals(sourceOf(run));
    }

    private boolean relationValid(AgentOrgTaskEntity task) {
        var relation = relations.find(task.relationId());
        if (relation == null) return false;
        return task.assignment()
                ? relation.superiorAgentId().equals(task.fromAgentId()) && relation.subordinateAgentId().equals(task.toAgentId())
                : relation.superiorAgentId().equals(task.toAgentId()) && relation.subordinateAgentId().equals(task.fromAgentId());
    }

    // ---- 结果落库、自动回报与对账 ----

    /** 轮次结束后由钩子调用：把任务置为终态并落结果，再尝试回报。重复触发只有一次生效。 */
    public void afterTurn(String runId) {
        var task = tasks.findByRun(runId);
        if (task != null) settle(task.id(), runId);
    }

    /** 每个派发周期调用：轮次已结束而任务仍未结束的记录逐个收尾，覆盖排队中被停止、服务重启等情况。 */
    public void reconcile() {
        for (var task : tasks.listOpen()) {
            if (task.runId() == null) continue;
            try {
                settle(task.id(), task.runId());
            } catch (RuntimeException ex) {
                log.warn("Agent org task reconcile failed. taskId={}, errorType={}", task.id(), ex.getClass().getSimpleName());
            }
        }
    }

    void settle(String taskId, String runId) {
        Boolean pendingReport = tx.execute(status -> finish(taskId, runId));
        if (!Boolean.TRUE.equals(pendingReport)) return;
        try {
            tx.execute(status -> { reportBack(taskId); return null; });
        } catch (RuntimeException ex) {
            // 回报发不出不影响原任务的结果：记为未发出，上级仍可用 list_org_tasks 读到结果。
            log.warn("Agent org task report-back was not sent. taskId={}, errorType={}, reason={}",
                    taskId, ex.getClass().getSimpleName(), ex.getMessage());
            tx.execute(status -> { tasks.markReported(taskId, SKIPPED, now()); return null; });
        }
    }

    /** 第一步：落终态与结果。返回真表示还需要尝试回报。 */
    private boolean finish(String taskId, String runId) {
        var task = tasks.lock(taskId);
        if (task == null || !task.open() || !runId.equals(task.runId())) return false;
        var run = agents.findRun(runId);
        if (run == null) return false;
        String status = switch (run.status() == null ? "" : run.status()) {
            case "COMPLETED" -> AgentOrgTaskEntity.SUCCEEDED;
            case "CANCELLED" -> AgentOrgTaskEntity.CANCELLED;
            case "FAILED", "WAITING_INPUT", "WAITING_RESOURCE" -> AgentOrgTaskEntity.FAILED;
            default -> null;
        };
        if (status == null) return false;
        LocalDateTime now = now();
        String result = AgentOrgTaskEntity.SUCCEEDED.equals(status) ? cut(run.resultText(), RESULT_MAX)
                : AgentOrgTaskEntity.CANCELLED.equals(status) ? null
                : cut(run.errorMessage() == null ? "轮次未正常结束（" + run.status() + "）" : run.errorMessage(), ERROR_MAX);
        if (tasks.finish(task.id(), status, result, now) != 1) return false;
        audit(task.fromAgentId(), "TASK_FINISHED", "system", Map.of("taskId", task.id(), "runId", runId, "status", status));
        if (!task.assignment()) return false;
        if (!task.reportBack()) {
            tasks.markReported(task.id(), OFF, now);
            return false;
        }
        return true;
    }

    /** 第二步：给上级写一条汇报任务并新开一轮。确定发不出的情况直接记下，不再尝试。 */
    private void reportBack(String taskId) {
        var task = tasks.lock(taskId);
        if (task == null || task.open() || !task.assignment() || task.reported() != null) return;
        // 派发任务的 from 是上级、to 是下属；回报反过来，从下属发到上级。
        var superior = agents.findAgent(task.fromAgentId());
        var subordinate = agents.findAgent(task.toAgentId());
        LocalDateTime now = now();
        if (subordinate == null || superior == null || !superior.enabled() || !relationValid(task)) {
            tasks.markReported(task.id(), SKIPPED, now);
            return;
        }
        String heading = "任务结果：" + task.title();
        var entity = new AgentOrgTaskEntity(UUID.randomUUID().toString(), AgentOrgTaskEntity.REPORT, task.relationId(),
                subordinate.id(), superior.id(), "", "", heading, resultMessage(task, subordinate, now), null, false,
                task.id(), null, 1, AgentOrgTaskEntity.OPEN, null, null, null, null, task.requestedBy(), now, now);
        tasks.insert(entity);
        var turn = conversations.startPatrolTurn(superior.id(), AgentConversationEntity.ORG_REPORT, entity.id(), heading,
                entity.content(), task.requestedBy(), null);
        bind(entity.id(), turn.conversationId(), turn.run().id());
        audit(task.fromAgentId(), "TASK_REPORT_BACK", "system", Map.of("taskId", task.id(), "reportTaskId", entity.id()));
        tasks.markReported(task.id(), SENT, now);
    }

    // ---- 查询与清理 ----

    /** 员工最近发出与收到的组织任务，供配置页展示。 */
    public List<AgentOrgTaskView> recentViews(String agentId, int limit) {
        return tasks.listByAgent(agentId, null, limit).stream().map(task -> view(task, agentId)).toList();
    }

    /** 该轮次若是组织任务的轮次，返回任务标识；否则为空。读报告时标注来源任务用。 */
    public String taskIdOfRun(String runId) {
        var task = tasks.findByRun(runId);
        return task == null ? null : task.id();
    }

    /** 删除会话时一并删除它的组织任务。须在调用方的事务内执行。 */
    public int deleteByConversation(String conversationId) { return tasks.deleteByConversation(conversationId); }

    /** 删除员工时一并删除它发出或收到的组织任务。须在调用方的事务内执行。 */
    public int deleteByAgent(String agentId) { return tasks.deleteByAgent(agentId); }

    // ---- 内部 ----

    private AgentOrgTaskView view(AgentOrgTaskEntity task, String viewer) {
        boolean sent = viewer.equals(task.fromAgentId());
        var run = task.runId() == null ? null : agents.findRun(task.runId());
        return new AgentOrgTaskView(task.id(), task.kind(), sent ? "SENT" : "RECEIVED",
                counterpart(sent ? task.toAgentId() : task.fromAgentId()),
                task.assignment() ? new AgentScope(task.lineCode(), task.envCode()) : null, task.title(), task.status(),
                run == null ? null : run.status(), overdue(task), task.reportBack(), task.createdAt(),
                task.open() ? null : task.updatedAt(), task.open() ? null : preview(task.resultText()), task.conversationId());
    }

    private Map<String, Object> toolView(AgentOrgTaskEntity task, String viewer) {
        var view = view(task, viewer);
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", view.id());
        item.put("kind", view.kind());
        item.put("direction", view.direction());
        item.put("counterpart", view.counterpart());
        item.put("scope", view.scope());
        item.put("title", view.title());
        item.put("status", view.status());
        item.put("runStatus", view.runStatus());
        item.put("overdue", view.overdue());
        item.put("reportBack", view.reportBack());
        item.put("createdAt", instant(view.createdAt()));
        item.put("finishedAt", instant(view.finishedAt()));
        item.put("resultPreview", view.resultPreview());
        item.put("conversationId", view.conversationId());
        return item;
    }

    private boolean overdue(AgentOrgTaskEntity task) {
        return task.open() && task.dueAt() != null && task.dueAt().isBefore(now());
    }

    private void requireQuota(AgentOrgRelationEntity relation, String runId) {
        if (tasks.countByOriginRun(runId) >= MAX_PER_RUN) {
            throw new IllegalArgumentException("本轮创建的组织任务不能超过 " + MAX_PER_RUN + " 个");
        }
        if (tasks.countOpenByRelation(relation.id()) >= MAX_OPEN_PER_RELATION) {
            throw new IllegalArgumentException("这条关系同时未结束的任务不能超过 " + MAX_OPEN_PER_RELATION + " 个");
        }
        if (tasks.countByRelationSince(relation.id(), now().toLocalDate().atStartOfDay()) >= MAX_PER_DAY) {
            throw new IllegalArgumentException("这条关系今天创建的任务不能超过 " + MAX_PER_DAY + " 个");
        }
    }

    /** 派发的层级：发起轮次所在会话来自上级派发时取其任务的层级加一，否则为 1。 */
    private int hopOf(AgentRunEntity run) {
        var conversation = conversationOf(run);
        if (conversation == null || !AgentConversationEntity.ORG_TASK.equals(conversation.source()) || conversation.sourceRef() == null) {
            return 1;
        }
        var parent = tasks.find(conversation.sourceRef());
        return parent == null ? 1 : parent.hop() + 1;
    }

    private void requireWritable(AgentRunEntity run) {
        if (AgentConversationEntity.ORG_REPORT.equals(sourceOf(run))) throw new IllegalArgumentException(READ_ONLY_REASON);
    }

    private String sourceOf(AgentRunEntity run) {
        var conversation = conversationOf(run);
        return conversation == null ? null : conversation.source();
    }

    private AgentConversationEntity conversationOf(AgentRunEntity run) {
        return run.conversationId() == null ? null : agents.findConversation(run.conversationId());
    }

    private boolean insideLine(AgentRunEntity run, String line) {
        var spec = json.readValue(run.specificationJson(), AgentRunSpec.class);
        return !spec.scopes().isEmpty() && spec.scopes().stream().allMatch(scope -> line.equals(scope.businessLineCode()));
    }

    private void bind(String taskId, String conversationId, String runId) {
        if (tasks.bind(taskId, conversationId, runId, now()) != 1) throw new IllegalStateException("组织任务状态已变化，请重试");
    }

    private AgentRunEntity requireRun(String tool) { return AgentChatRunLocator.requireRunByToken(agents, tool); }

    private AgentDefinitionEntity requireAgent(String agentId) {
        var agent = agents.findAgent(agentId);
        if (agent == null) throw new IllegalArgumentException("数字员工不存在");
        return agent;
    }

    private static String requireText(String value, int max, String emptyReason) {
        if (value == null || value.isBlank()) throw new IllegalArgumentException(emptyReason);
        String normalized = value.strip();
        if (normalized.length() > max) throw new IllegalArgumentException("内容超过 " + max + " 字符");
        return normalized;
    }

    /** 标题缺省取内容的前 30 字（换行与多余空白压成空格），最多 100 字。 */
    private static String heading(String content, String title) {
        if (title != null && !title.isBlank()) {
            String normalized = title.strip();
            if (normalized.length() > TITLE_MAX) throw new IllegalArgumentException("标题超过 " + TITLE_MAX + " 字符");
            return normalized;
        }
        String flat = content.strip().replaceAll("\\s+", " ");
        return flat.length() <= 30 ? flat : flat.substring(0, 30);
    }

    private static String cut(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }

    private static String preview(String value) {
        return value == null || value.length() <= PREVIEW_CHARS ? value : value.substring(0, PREVIEW_CHARS);
    }

    /** 给下属的首条消息：写明来源、范围、截止与任务，并说明结果会不会自动回报。 */
    static String assignmentMessage(AgentOrgTaskEntity task, AgentDefinitionEntity superior, ZoneId zone) {
        StringBuilder text = new StringBuilder("【上级派发的任务】\n来自你的上级「").append(superior.name()).append("」，按组织关系执行。\n")
                .append("业务线与环境：").append(task.lineCode()).append('/').append(task.envCode()).append('\n');
        text.append("截止：").append(task.dueAt() == null ? "未设截止"
                : task.dueAt().atOffset(ZoneOffset.UTC).atZoneSameInstant(zone).format(STAMP)).append('\n');
        text.append("任务：\n").append(task.content()).append("\n完成后在本会话给出结果。");
        text.append(task.reportBack() ? "结果会自动回报给上级。" : "结果不会自动回报；需要向上级说明情况时用 report_to_superior。");
        return text.toString();
    }

    static String reportMessage(AgentOrgTaskEntity task, AgentDefinitionEntity subordinate) {
        return "【下属汇报】\n来自你负责的数字员工「" + subordinate.name() + "」。\n内容：\n" + task.content()
                + "\n这是汇报会话：可以阅读、汇总和跟进，但不能再派发任务或发起汇报。";
    }

    /** 自动回报的首条消息：写明任务、终态与结果或原因，超过截止时间的加注。 */
    static String resultMessage(AgentOrgTaskEntity task, AgentDefinitionEntity subordinate, LocalDateTime now) {
        String state = switch (task.status()) {
            case AgentOrgTaskEntity.SUCCEEDED -> "已完成";
            case AgentOrgTaskEntity.FAILED -> "执行失败";
            default -> "已停止";
        };
        StringBuilder text = new StringBuilder("【任务结果】\n你派给「").append(subordinate.name()).append("」的任务《").append(task.title()).append("》")
                .append(state);
        if (task.dueAt() != null && task.dueAt().isBefore(now)) text.append("（超过截止时间）");
        text.append("。\n").append(AgentOrgTaskEntity.FAILED.equals(task.status()) ? "原因：\n" : "结果：\n");
        text.append(task.resultText() == null ? "（没有留下内容）" : task.resultText());
        return text.toString();
    }

    private AgentCounterpartView counterpart(String agentId) {
        var agent = agents.findAgent(agentId);
        return new AgentCounterpartView(agentId, agent == null ? "已删除的数字员工" : agent.name(), agent != null && agent.enabled());
    }

    private static ZoneId zone(AgentDefinitionEntity agent) {
        return ZoneId.of(agent.zoneId() == null || agent.zoneId().isBlank() ? "Asia/Shanghai" : agent.zoneId());
    }

    private static String actor(AgentRunEntity run) { return "agent/" + run.agentId() + "/by/" + run.requestedBy(); }

    private static String instant(LocalDateTime time) { return time == null ? null : time.toInstant(ZoneOffset.UTC).toString(); }

    private void audit(String objectId, String action, String actor, Object payload) {
        agents.insertAudit(UUID.randomUUID().toString(), "AGENT", objectId, action, actor, json.writeValueAsString(payload), now());
    }

    private LocalDateTime now() { return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC); }
}
