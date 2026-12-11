package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentIssueResponse;
import cn.aslight.workhub.model.agent.AgentScheduleRequest;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 对话驱动闭环的桥（REQ-5e0a9e11 T-13，REQ-c051a911 改接）：update_schedule / create_issue / list_issues。
 * 只作用于“本轮工具令牌定位到的轮次”所属的员工（{@link AgentChatRunLocator}）；操作人即轮次发起人，
 * 授权经 {@link AgentRunStore#toolContext} 与工作台的准入复核。定时只能经本工具，模型不得经 Shell 写服务器 crontab/schtasks
 * （工具描述明示，违规经审计可见）。
 */
@Service
public class AgentChatBridgeService {
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private final AgentMapper mapper;
    private final AgentWorkbenchService workbench;
    private final AgentRunStore store;
    private final AgentIssueService issues;

    public AgentChatBridgeService(AgentMapper mapper, AgentWorkbenchService workbench, AgentRunStore store, AgentIssueService issues) {
        this.mapper = mapper;
        this.workbench = workbench;
        this.store = store;
        this.issues = issues;
    }

    /**
     * MCP 工具 update_schedule：调整当前员工的定时。enabled=false 恢复手动（清周期、停调度）；启用必须给出合法的六字段 cron；
     * 只给 cron 即启用；都不给则保持现状，仅更新定时指令。instruction 给出时覆盖定时指令。
     */
    @Transactional
    public Map<String, Object> updateScheduleForChatTurn(String cron, String enabled, String instruction) {
        var run = AgentChatRunLocator.requireRun(mapper, "update_schedule");
        store.toolContext(run.id());
        Boolean enabledFlag = parseEnabled(enabled);
        String normalizedCron = cron == null || cron.isBlank() ? null : cron.trim();
        var agent = mapper.findAgent(run.agentId());
        String mode;
        String cronExpression;
        boolean active;
        if (enabledFlag != null && !enabledFlag) {
            mode = "MANUAL";
            cronExpression = null;
            active = false;
        } else if (enabledFlag != null || normalizedCron != null) {
            mode = "CRON";
            active = true;
            cronExpression = normalizedCron != null ? normalizedCron : agent.cronExpression();
            if (cronExpression == null || cronExpression.isBlank()) {
                throw new IllegalArgumentException("启用定时必须提供 cron 表达式（六字段 Spring cron，如 0 0 9 * * *）");
            }
        } else {
            // 只改指令：保持现有周期与启停
            mode = agent.scheduleMode() == null ? "MANUAL" : agent.scheduleMode();
            active = agent.scheduleEnabled();
            cronExpression = agent.cronExpression();
        }
        if (active && !CronExpression.isValidExpression(cronExpression)) {
            throw new IllegalArgumentException("cron 表达式不合法：" + cronExpression + "（须为六字段 Spring cron 表达式，如 0 0 9 * * *）");
        }
        var request = new AgentScheduleRequest(agent.scheduleVersion(), mode, cronExpression,
                agent.zoneId() == null || agent.zoneId().isBlank() ? "Asia/Shanghai" : agent.zoneId(),
                agent.misfirePolicy() == null || agent.misfirePolicy().isBlank() ? "RUN_ONCE" : agent.misfirePolicy(), active);
        // instruction 未给出时保留原定时指令（给出时覆盖，空串表示清除）
        String savedInstruction = instruction == null ? agent.scheduleInstruction() : instruction;
        var saved = workbench.updateSchedule(run.agentId(), request, savedInstruction, run.requestedBy(), run.requestedBy());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("agentId", run.agentId());
        result.put("enabled", saved.enabled());
        result.put("mode", saved.mode());
        result.put("cronExpression", saved.cronExpression());
        result.put("zoneId", saved.zoneId());
        result.put("nextRunAt", formatInZone(saved.nextRunAt(), saved.zoneId()));
        result.put("instruction", saved.instruction() == null ? "" : saved.instruction());
        result.put("note", saved.enabled()
                ? "定时已启用：到点时平台会新开一个会话并按定时指令执行。"
                : "定时未启用：恢复手动。需要定时执行时提供 cron 表达式。");
        return result;
    }

    /** MCP 工具 create_issue：在当前员工上建工单；签名与结构化摄取同口径去重（同一员工内），重复时返回既有工单并说明。 */
    @Transactional
    public Map<String, Object> createIssueForChatTurn(String title, String severity, String description, String signature) {
        var run = AgentChatRunLocator.requireRun(mapper, "create_issue");
        store.toolContext(run.id());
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
    public Map<String, Object> listIssuesForChatTurn() {
        var run = AgentChatRunLocator.requireRun(mapper, "list_issues");
        List<AgentIssueResponse> items = issues.list(null, null, null, null, run.agentId(), null, 50);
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

    /** 定时时间（库内为 UTC）按员工时区格式化，工具结果里不直接给 UTC 时刻，避免模型换算出错。 */
    static String formatInZone(java.time.LocalDateTime utc, String zoneId) {
        return utc == null ? null : utc.atOffset(ZoneOffset.UTC).atZoneSameInstant(ZoneId.of(zoneId)).format(STAMP);
    }
}
