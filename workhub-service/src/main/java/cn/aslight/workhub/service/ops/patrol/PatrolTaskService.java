package cn.aslight.workhub.service.ops.patrol;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.agent.AgentReportMapper;
import cn.aslight.workhub.dao.ops.signal.PatrolRequiredCheckMapper;
import cn.aslight.workhub.dao.ops.signal.PatrolTaskMapper;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.ops.signal.PatrolRequiredCheckEntity;
import cn.aslight.workhub.model.ops.signal.PatrolTaskEntity;
import cn.aslight.workhub.service.agent.AgentReportService;
import cn.aslight.workhub.service.project.BusinessLineNames;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 巡检任务的统一记录与缺项计算（REQ-8537152e，T-10、T-11）。定时、即时派发、信号三类轮次都记成一条任务：
 * 创建任务时把这条业务线启用的应检清单做成快照，轮次结束后拿报告的 checks 逐项对照，报告没有或标为未验证的项记为缺项。
 * 缺项、超时与失败只落库；回报给巡检负责人由 {@link PatrolReconcileService} 决定。
 */
@Service
public class PatrolTaskService {
    private static final Logger log = LoggerFactory.getLogger(PatrolTaskService.class);
    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("yyyyMMdd");
    public static final String SCHEDULE = "SCHEDULE";
    public static final String SIGNAL = "SIGNAL";
    public static final String MANUAL = "MANUAL";
    static final String QUEUED = "QUEUED";
    static final String RUNNING = "RUNNING";
    static final String REPORTED = "REPORTED";
    static final String FAILED = "FAILED";
    static final String CANCELLED = "CANCELLED";
    /** 轮次的「等待资源」：环境检查没过、执行器停了或租约丢了。平台不会再动它，对巡检来说就是没交报告。 */
    static final String STRANDED = "WAITING_RESOURCE";
    /** 附在任务正文后面的应检清单文本上限，免得挤占任务本身的内容。 */
    static final int MAX_CHECKLIST_TEXT = 2400;

    private final PatrolTaskMapper tasks;
    private final PatrolRequiredCheckMapper checks;
    private final AgentReportService reports;
    private final AgentReportMapper reportMapper;
    private final AgentMapper agents;
    private final ObjectMapper json;
    private final TransactionTemplate tx;
    private final Clock clock;
    /** 定时与即时派发没有给截止时间时，任务在计划时间之后这么多分钟内要交报告。 */
    private int dueMinutes = 60;
    /** 业务线写给人看的文字（名称（编码））；单元测试里不接，不接时只写编码。 */
    private BusinessLineNames businessLineNames = BusinessLineNames.none();

    @Autowired(required = false)
    public void setBusinessLineNames(BusinessLineNames businessLineNames) {
        this.businessLineNames = businessLineNames;
    }

    @Autowired
    public PatrolTaskService(PatrolTaskMapper tasks, PatrolRequiredCheckMapper checks, AgentReportService reports,
                             AgentReportMapper reportMapper, AgentMapper agents, ObjectMapper json,
                             PlatformTransactionManager transactionManager) {
        this(tasks, checks, reports, reportMapper, agents, json, transactionManager, Clock.systemUTC());
    }

    /** 指定时钟的构造：其他包的测试基座用。 */
    public PatrolTaskService(PatrolTaskMapper tasks, PatrolRequiredCheckMapper checks, AgentReportService reports,
                      AgentReportMapper reportMapper, AgentMapper agents, ObjectMapper json,
                      PlatformTransactionManager transactionManager, Clock clock) {
        this.tasks = tasks;
        this.checks = checks;
        this.reports = reports;
        this.reportMapper = reportMapper;
        this.agents = agents;
        this.json = json;
        this.tx = new TransactionTemplate(transactionManager);
        this.clock = clock;
    }

    @Value("${workhub.patrol.task.due-minutes:60}")
    public void setDueMinutes(int dueMinutes) {
        this.dueMinutes = dueMinutes > 0 ? dueMinutes : 60;
    }

    // ---- 应检清单快照与文本 ----

    /** 这条业务线启用的检查项做成快照（JSON 数组），写进任务；没有启用的项时为空数组。 */
    public String snapshot(String line, String environment) {
        var array = json.createArrayNode();
        for (PatrolRequiredCheckEntity check : PatrolCheckService.resolveEnabled(checks, line, environment)) {
            var item = array.addObject();
            item.put("code", check.getCheckCode()).put("title", check.getTitle()).put("severity", check.getDefaultSeverity());
        }
        return array.toString();
    }

    /** 给轮次正文补上的应检清单；没有启用的检查项时返回空串。员工没配置授权范围时不补。 */
    public String checklistText(String configurationJson) {
        StringBuilder text = new StringBuilder();
        for (AgentScope scope : scopesOf(configurationJson)) text.append(checklistText(scope.businessLineCode(), scope.environmentCode()));
        return cut(text.toString(), MAX_CHECKLIST_TEXT);
    }

    public String checklistText(String line, String environment) {
        List<PatrolRequiredCheckEntity> enabled = PatrolCheckService.resolveEnabled(checks, line, environment);
        if (enabled.isEmpty()) return "";
        StringBuilder text = new StringBuilder("\n\n应检清单：业务线 ").append(businessLineNames.label(line)).append(" 在 ").append(environment)
                .append(" 必须检查下面这些项，逐项写进报告的 checks，key 用给定的编号。\n");
        int ordinal = 0;
        for (PatrolRequiredCheckEntity check : enabled) {
            text.append(++ordinal).append(". ").append(check.getCheckCode()).append(' ').append(check.getTitle());
            if (check.getParamsJson() != null && !check.getParamsJson().isBlank()) text.append("；参数：").append(check.getParamsJson());
            if (check.getEvidenceRequirement() != null && !check.getEvidenceRequirement().isBlank()) text.append("；证据：").append(check.getEvidenceRequirement());
            text.append('\n');
        }
        text.append("没查、查不了或结论未验证的项如实写明，不要为了齐全标成通过；平台会按这份清单逐项核对缺项。");
        return cut(text.toString(), MAX_CHECKLIST_TEXT);
    }

    private List<AgentScope> scopesOf(String configurationJson) {
        if (configurationJson == null || configurationJson.isBlank()) return List.of();
        try {
            AgentConfiguration configuration = json.readValue(configurationJson, AgentConfiguration.class);
            return configuration.scopes() == null ? List.of() : configuration.scopes();
        } catch (RuntimeException ex) {
            return List.of();
        }
    }

    // ---- 记录 ----

    /**
     * 建一条任务。调用方在轮次入队后调用：任务记录失败只记日志，不影响已经发起的轮次。
     *
     * @param windowStart 本次覆盖的数据窗口起点，没有为空
     * @param windowEnd   本次覆盖的数据窗口终点，没有为空
     * @param dueAt       交报告的截止时间
     */
    public PatrolTaskEntity create(String triggerType, String line, String environment, String agentId, Long batchId, String runId,
                                   LocalDateTime windowStart, LocalDateTime windowEnd, LocalDateTime dueAt) {
        LocalDateTime now = now();
        PatrolTaskEntity task = new PatrolTaskEntity();
        task.setTriggerType(triggerType);
        task.setBusinessLineCode(line);
        task.setEnvironmentCode(environment);
        task.setWindowStart(windowStart);
        task.setWindowEnd(windowEnd);
        task.setRequiredChecksJson(snapshot(line, environment));
        task.setDueAt(dueAt);
        task.setAgentId(agentId);
        task.setBatchId(batchId);
        task.setStatus(QUEUED);
        task.setRunId(runId);
        task.setCreatedAt(now);
        for (int attempt = 1; ; attempt++) {
            task.setTaskNo(nextTaskNo(now));
            try {
                tasks.insert(task);
                return task;
            } catch (DuplicateKeyException ex) {
                // 同一天的任务编号被并发抢占（定时、信号分发同时建任务）：重新取号
                if (attempt >= 3) throw ex;
            }
        }
    }

    /** 定时轮次：员工授权范围里的每个业务线与环境各记一条，窗口从上次定时执行到本次计划时间。 */
    public int recordScheduled(AgentDefinitionEntity agent, String runId) {
        LocalDateTime now = now();
        LocalDateTime planned = agent.nextRunAt() == null ? now : agent.nextRunAt();
        // 交报告的时限从轮次实际开始算：补跑错过的到期点时不至于一开始就算超时
        LocalDateTime due = planned.isAfter(now) ? planned.plusMinutes(dueMinutes) : dueAfter(agent, dueMinutes);
        List<AgentScope> scopes = scopesOf(agent.configurationJson());
        if (scopes.isEmpty()) {
            create(SCHEDULE, "*", "*", agent.id(), null, runId, agent.lastScheduledAt(), agent.nextRunAt(), due);
            return 1;
        }
        for (AgentScope scope : scopes) {
            create(SCHEDULE, scope.businessLineCode(), scope.environmentCode(), agent.id(), null, runId, agent.lastScheduledAt(), agent.nextRunAt(), due);
        }
        return scopes.size();
    }

    /**
     * 从现在起的截止时间。员工已没有单轮最长执行时间（REQ-09dc7a9d），时限只取配置的分钟数；
     * 轮次跑得比时限长时由对账按「过了截止时间还没交报告」列出，不会打断轮次。
     */
    public LocalDateTime dueAfter(AgentDefinitionEntity agent, int fallbackMinutes) {
        return now().plusMinutes(fallbackMinutes > 0 ? fallbackMinutes : dueMinutes);
    }

    /** 即时派发（上级经组织关系派给下属的受范围轮次）：范围就是所指的一个业务线与环境。 */
    public PatrolTaskEntity recordManual(String subordinateAgentId, AgentScope scope, String runId, LocalDateTime dueAt) {
        return create(MANUAL, scope.businessLineCode(), scope.environmentCode(), subordinateAgentId, null, runId, null, null,
                dueAt == null ? now().plusMinutes(dueMinutes) : dueAt);
    }

    private String nextTaskNo(LocalDateTime now) {
        String prefix = "PT" + now.format(DAY);
        String max = tasks.findMaxTaskNo(prefix + "-");
        long next = max == null ? 1 : Long.parseLong(max.substring(prefix.length() + 1)) + 1;
        return prefix + "-" + String.format("%04d", next);
    }

    // ---- 缺项与收口 ----

    /**
     * 轮次结束后按报告算缺项并落任务终态，两者在同一事务里写，对账读不到中间状态。
     * 没有任务的轮次什么都不做；已经收口的任务（比如批次起轮次失败时批次直接落的失败）只补缺项；重复调用与对账并发都是幂等的。
     */
    public void settle(String runId) {
        if (runId == null) return;
        List<PatrolTaskEntity> list = tasks.listByRun(runId);
        if (list.isEmpty()) return;
        AgentRunEntity run = agents.findRun(runId);
        if (run == null) return;
        boolean completed = "COMPLETED".equals(run.status());
        boolean stranded = STRANDED.equals(run.status());
        boolean ended = completed || stranded || FAILED.equals(run.status()) || CANCELLED.equals(run.status());
        if (!ended) {
            for (PatrolTaskEntity task : list) if (QUEUED.equals(task.getStatus()) && "RUNNING".equals(run.status())) running(task);
            return;
        }
        JsonNode report = completed ? reports.findings(runId) : null;
        var stored = report == null ? null : reportMapper.find(runId);
        String reportId = stored == null ? null : stored.id();
        LocalDateTime now = now();
        for (PatrolTaskEntity item : list) {
            tx.executeWithoutResult(status -> {
                PatrolTaskEntity task = tasks.lockById(item.getId());
                if (task == null) return;
                String missing = missingJson(task.getRequiredChecksJson(), report, enabledCodes(task.getBusinessLineCode(), task.getEnvironmentCode()));
                if (terminal(task.getStatus())) {
                    // 已经由别处落了终态（批次起轮次失败、轮次异常结束）：只补缺项
                    if (!Objects.equals(missing, task.getMissingJson())) tasks.updateMissing(task.getId(), missing);
                    return;
                }
                // 任务只有五种状态：搁置的轮次按失败落，原因在轮次上
                String next = completed ? (report != null ? REPORTED : FAILED) : stranded ? FAILED : run.status();
                tasks.updateStatus(task.getId(), next, null, reportId, null, now, null);
                if (!Objects.equals(missing, task.getMissingJson())) tasks.updateMissing(task.getId(), missing);
            });
        }
    }

    /**
     * 每轮对账：未结束的任务里，轮次已经结束的补做收口（轮次结束钩子失败时兜底），轮次搁置在等待资源的按失败收口；
     * 排队中的任务轮次已在执行则转为进行中；建了任务但轮次没起来的，非信号任务过一阵按失败收口。
     */
    public int reconcile() {
        int settled = 0;
        LocalDateTime now = now();
        for (PatrolTaskEntity task : tasks.listUnfinished()) {
            try {
                AgentRunEntity run = task.getRunId() == null ? null : agents.findRun(task.getRunId());
                if (run == null) {
                    // 建了任务但轮次没起来（两步之间进程退出）。信号任务由批次收口处理，其余的过一阵按失败收口。
                    if (!SIGNAL.equals(task.getTriggerType()) && task.getCreatedAt().plusMinutes(10).isBefore(now)) {
                        String missing = allMissing(task);
                        tasks.updateMissing(task.getId(), missing);
                        tasks.updateStatus(task.getId(), FAILED, null, null, null, now, null);
                    }
                    continue;
                }
                boolean completed = "COMPLETED".equals(run.status());
                boolean stranded = STRANDED.equals(run.status());
                if (completed || stranded || FAILED.equals(run.status()) || CANCELLED.equals(run.status())) {
                    settle(run.id());
                    settled++;
                } else if (QUEUED.equals(task.getStatus()) && "RUNNING".equals(run.status())) {
                    running(task);
                }
            } catch (RuntimeException ex) {
                log.warn("Patrol task reconcile failed. taskId={}, errorType={}, reason={}", task.getId(),
                        ex.getClass().getSimpleName(), ex.getMessage());
            }
        }
        return settled;
    }

    private void running(PatrolTaskEntity task) {
        tasks.updateStatus(task.getId(), RUNNING, null, null, now(), null, null);
    }

    private String allMissing(PatrolTaskEntity task) {
        List<Map<String, String>> missing = new ArrayList<>();
        for (JsonNode item : array(task.getRequiredChecksJson())) {
            missing.add(Map.of("code", item.path("code").asText(), "title", item.path("title").asText(), "reason", "MISSING"));
        }
        return missing.isEmpty() ? null : json.writeValueAsString(missing);
    }

    private Set<String> enabledCodes(String line, String environment) {
        Set<String> codes = new HashSet<>();
        for (PatrolRequiredCheckEntity check : PatrolCheckService.resolveEnabled(checks, line, environment)) codes.add(check.getCheckCode());
        return codes;
    }

    /**
     * 缺项：快照里的检查项（创建之后被停用的不再计）在报告的 checks 里没有对应 key 的记 MISSING，结论为未验证的记 NOT_VERIFIED。
     * 没有报告时全部算缺项。没有缺项返回 null。
     */
    String missingJson(String requiredJson, JsonNode report, Set<String> enabledCodes) {
        if (enabledCodes.isEmpty()) return null;
        Map<String, JsonNode> reported = new LinkedHashMap<>();
        if (report != null && report.path("checks").isArray()) {
            for (JsonNode check : report.path("checks")) reported.putIfAbsent(check.path("key").asText(), check);
        }
        List<Map<String, String>> missing = new ArrayList<>();
        for (JsonNode item : array(requiredJson)) {
            String code = item.path("code").asText();
            if (!enabledCodes.contains(code)) continue;
            JsonNode check = reported.get(code);
            if (check == null) {
                missing.add(Map.of("code", code, "title", item.path("title").asText(), "reason", "MISSING"));
            } else if ("NOT_VERIFIED".equals(check.path("outcome").asText())) {
                missing.add(Map.of("code", code, "title", item.path("title").asText(), "reason", "NOT_VERIFIED"));
            }
        }
        return missing.isEmpty() ? null : json.writeValueAsString(missing);
    }

    private List<JsonNode> array(String requiredJson) {
        List<JsonNode> items = new ArrayList<>();
        if (requiredJson == null || requiredJson.isBlank()) return items;
        try {
            JsonNode parsed = json.readTree(requiredJson);
            if (parsed.isArray()) for (JsonNode item : parsed) items.add(item);
        } catch (RuntimeException ignored) {
            // 快照写坏了按没有检查项处理，不让一个任务拖垮收口
        }
        return items;
    }

    static boolean terminal(String status) {
        return REPORTED.equals(status) || FAILED.equals(status) || CANCELLED.equals(status);
    }

    private static String cut(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    private LocalDateTime now() {
        return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    }
}
