package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentIssueResponse;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.agent.AgentScheduleRequest;
import cn.aslight.workhub.model.agent.AgentTaskEntity;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * REQ-5e0a9e11 T-13：对话驱动闭环的三个桥——update_duty_schedule / create_issue / list_issues。
 * 只作用于"当前唯一 RUNNING 对话轮次"的员工（{@link AgentChatRunLocator} 统一解析）；归属人经运行发起人天然保证
 * （对话轮次仅员工归属人或 agent:manage 可发起），不复用页面接口的权限/版本流程，但调度校验与落库同口径
 * （AgentSchedule.validate + mapper.updateSchedule）。定时只能经本工具，模型不得经 Shell 写服务器 crontab/schtasks
 * （工具描述明示，违规经审计可见）。
 */
@Service
public class AgentChatBridgeService {
    private final AgentMapper mapper;
    private final AgentIssueService issues;
    private final ObjectMapper json;
    private final Clock clock;

    @org.springframework.beans.factory.annotation.Autowired
    public AgentChatBridgeService(AgentMapper mapper, AgentIssueService issues, ObjectMapper json) {
        this(mapper, issues, json, Clock.systemUTC());
    }

    AgentChatBridgeService(AgentMapper mapper, AgentIssueService issues, ObjectMapper json, Clock clock) {
        this.mapper = mapper;
        this.issues = issues;
        this.json = json;
        this.clock = clock;
    }

    /**
     * MCP 工具 update_duty_schedule：调整当前运行员工的职责执行任务（request_key='duty'）调度。
     * enabled=false 或省略 cron 恢复手动（MANUAL、清 cron、停调度）；提供 cron（且未显式停用）则启用 CRON 周期。
     * enabled 以字符串传入（"true"/"false"，MCP 参数契约）。
     */
    @Transactional
    public Map<String, Object> updateDutyScheduleForChatRun(String cron, String enabled) {
        Boolean enabledFlag = parseEnabled(enabled);
        var run = AgentChatRunLocator.requireSingleActiveChatRun(mapper, "update_duty_schedule");
        var task = mapper.findTaskByKey(run.agentId(), AgentWorkbenchService.DUTY_TASK_REQUEST_KEY);
        if (task == null) throw new IllegalArgumentException("当前数字员工缺少职责执行任务，不能调整定时");
        boolean restore = enabledFlag == null ? cron == null || cron.isBlank() : !enabledFlag;
        if (!restore && (cron == null || cron.isBlank())) {
            throw new IllegalArgumentException("启用定时必须提供 cron 表达式");
        }
        if (!restore && !CronExpression.isValidExpression(cron.trim())) {
            throw new IllegalArgumentException("cron 表达式不合法：" + cron + "（须为六字段 Spring cron 表达式，如 0 0 9 * * *）");
        }
        // 与 PUT /api/agent-tasks/{id}/schedule 同口径的 AgentScheduleRequest；时区与错过策略沿用任务现值。
        var request = new AgentScheduleRequest(task.version(), restore ? "MANUAL" : "CRON",
                restore ? null : cron.trim(),
                task.zoneId() == null || task.zoneId().isBlank() ? "Asia/Shanghai" : task.zoneId(),
                task.misfirePolicy() == null || task.misfirePolicy().isBlank() ? "RUN_ONCE" : task.misfirePolicy(),
                !restore);
        AgentSchedule.validate(request);
        LocalDateTime nextRunAt = AgentSchedule.next(request, clock.instant());
        var locked = mapper.lockTask(task.id());
        if (locked == null || locked.version() != task.version()) throw new IllegalStateException("任务状态已变化，请重试");
        checkChanged(mapper.updateSchedule(new AgentTaskEntity(locked.id(), locked.agentId(), locked.requestKey(), locked.requestHash(),
                locked.specificationJson(), locked.requestedBy(), request.mode(), request.cronExpression(), request.zoneId(),
                request.misfirePolicy(), request.enabled(), nextRunAt, locked.version(), locked.createdAt(), now())));
        Map<String, Object> audit = new LinkedHashMap<>();
        audit.put("agentId", run.agentId());
        audit.put("initiatedBy", run.requestedBy());
        audit.put("previous", Map.of("mode", locked.scheduleMode(), "cron", locked.cronExpression() == null ? "" : locked.cronExpression(),
                "enabled", locked.scheduleEnabled()));
        audit.put("schedule", Map.of("mode", request.mode(), "cron", request.cronExpression() == null ? "" : request.cronExpression(),
                "zoneId", request.zoneId(), "misfirePolicy", request.misfirePolicy(), "enabled", request.enabled(),
                "nextRunAt", nextRunAt == null ? "" : nextRunAt.toString()));
        mapper.insertAudit(UUID.randomUUID().toString(), "SCHEDULE", task.id(), "UPDATE", "agent-runtime",
                json.writeValueAsString(audit), now());
        var result = new LinkedHashMap<String, Object>();
        result.put("taskId", task.id());
        result.put("mode", request.mode());
        result.put("cronExpression", request.cronExpression());
        result.put("enabled", request.enabled());
        result.put("zoneId", request.zoneId());
        result.put("nextRunAt", nextRunAt);
        return result;
    }

    /** MCP 工具 create_issue：在职责执行任务上建工单；签名与结构化摄取同口径去重，重复时返回既有工单并说明。 */
    @Transactional
    public Map<String, Object> createIssueForChatRun(String title, String severity, String description, String signature) {
        var run = AgentChatRunLocator.requireSingleActiveChatRun(mapper, "create_issue");
        var result = issues.createForChatRun(run, title, severity, description, signature);
        Map<String, Object> outcome = new LinkedHashMap<>();
        outcome.put("created", result.created());
        outcome.put("issue", issueSummary(issues.response(result.issue())));
        if (!result.created()) {
            outcome.put("note", "签名与既有工单重复，未重复创建；以下为既有工单当前状态");
        }
        return outcome;
    }

    /** MCP 工具 list_issues：只读列出当前员工的工单与当前状态（严重级别优先，最近更新在前）。 */
    public Map<String, Object> listIssuesForChatRun() {
        String agentId = AgentChatRunLocator.requireSingleActiveChatAgent(mapper, "list_issues");
        List<AgentIssueResponse> items = issues.list(null, null, null, null, agentId, null, 50);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("count", items.size());
        result.put("items", items.stream().map(this::issueSummary).toList());
        return result;
    }

    private Map<String, Object> issueSummary(AgentIssueResponse issue) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("id", issue.id());
        summary.put("title", issue.title());
        summary.put("severity", issue.severity());
        summary.put("status", issue.status());
        summary.put("domain", issue.domain());
        summary.put("businessLineCode", issue.businessLineCode());
        summary.put("environmentCode", issue.environmentCode());
        summary.put("occurrenceCount", issue.occurrenceCount());
        summary.put("lastSeenAt", issue.lastSeenAt());
        return summary;
    }

    private static Boolean parseEnabled(String enabled) {
        if (enabled == null || enabled.isBlank()) return null;
        String value = enabled.trim().toLowerCase(Locale.ROOT);
        if ("true".equals(value)) return Boolean.TRUE;
        if ("false".equals(value)) return Boolean.FALSE;
        throw new IllegalArgumentException("enabled 只能为 true 或 false");
    }

    private LocalDateTime now() { return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC); }

    private static void checkChanged(int rows) { if (rows != 1) throw new IllegalStateException("状态已变化，请刷新后重试"); }
}
