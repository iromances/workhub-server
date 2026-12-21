package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentScheduleRequest;
import cn.aslight.workhub.model.ticket.IterationTicketResponse;
import cn.aslight.workhub.service.ticket.IterationTicketService;
import cn.aslight.workhub.model.project.BusinessLineLabels;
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
 * 对话驱动闭环的桥（REQ-5e0a9e11 T-13，REQ-c051a911 改接，REQ-2c66af44 统一接入迭代工单）：
 * update_schedule / create_issue / list_issues。
 * 只作用于“本轮工具令牌定位到的轮次”所属的员工（{@link AgentChatRunLocator}）；操作人即轮次发起人，
 * 授权经 {@link AgentRunStore#toolContext} 与工作台的准入复核。
 */
@Service
public class AgentChatBridgeService {
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private final AgentMapper mapper;
    private final AgentWorkbenchService workbench;
    private final AgentRunStore store;
    private final IterationTicketService tickets;

    public AgentChatBridgeService(AgentMapper mapper, AgentWorkbenchService workbench,
                                  AgentRunStore store, IterationTicketService tickets) {
        this.mapper = mapper;
        this.workbench = workbench;
        this.store = store;
        this.tickets = tickets;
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

    /** 兼容四参重载（便捷调用或测试用）。 */
    @Transactional
    public Map<String, Object> createIssueForChatTurn(String title, String severity, String description, String signature) {
        return createIssueForChatTurn(title, severity, description, null, null, null, null, null, null, null, null, signature);
    }

    /**
     * MCP 工具 create_issue（REQ-2c66af44 统一指向「需求管理 → 工单中心」）：
     * 仅在用户于会话中明确要求对某次巡检问题创建工单时调用；同业务线未终态同签名工单幂等去重。
     */
    @Transactional
    public Map<String, Object> createIssueForChatTurn(String title, String severity, String problemSummary,
                                                      String evidenceSummary, String rootCause, String fixSuggestion,
                                                      String businessLineCode, String environmentCode,
                                                      String systemName, String repoName, String branchName, String signature) {
        var run = AgentChatRunLocator.requireRun(mapper, "create_issue");
        store.toolContext(run.id());
        var agent = mapper.findAgent(run.agentId());
        var result = tickets.createFromChatRun(run, agent, title, severity, problemSummary,
                evidenceSummary, rootCause, fixSuggestion, businessLineCode, environmentCode,
                systemName, repoName, branchName, signature);
        Map<String, Object> outcome = new LinkedHashMap<>();
        outcome.put("created", result.created());
        outcome.put("ticket", ticketSummary(result.ticket()));
        outcome.put("pagePath", "/demands/tickets?ticketId=" + result.ticket().id());
        outcome.put("note", result.created()
                ? "已在「需求管理 → 工单中心」创建工单 " + result.ticket().ticketNo() + "，请在回复中附上工单号与直达路径。"
                : "同业务线已存在相同签名的未完成工单，未重复创建；以下为既有工单当前状态。");
        return outcome;
    }

    /** MCP 工具 list_issues：只读列出当前员工/会话/业务线关联的迭代工单最新进展。 */
    public Map<String, Object> listIssuesForChatTurn(String scope, String status) {
        var run = AgentChatRunLocator.requireRun(mapper, "list_issues");
        List<IterationTicketResponse> items = tickets.listForChatRun(run, scope, status);
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("count", items.size());
        result.put("items", items.stream().map(this::ticketSummary).toList());
        return result;
    }

    public Map<String, Object> listIssuesForChatTurn() {
        return listIssuesForChatTurn(null, null);
    }

    private Map<String, Object> ticketSummary(IterationTicketResponse ticket) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("id", ticket.id());
        summary.put("ticketNo", ticket.ticketNo());
        summary.put("title", ticket.title());
        summary.put("severity", ticket.severity());
        summary.put("status", ticket.status());
        summary.put("statusLabel", ticket.statusLabel());
        summary.put("businessLineCode", ticket.businessLineCode());
        summary.put("businessLineLabel", BusinessLineLabels.format(ticket.businessLineCode(), ticket.businessLineName()));
        summary.put("environmentCode", ticket.environmentCode());
        summary.put("systemName", ticket.systemName());
        summary.put("devOwner", ticket.devOwner());
        summary.put("testOwner", ticket.testOwner());
        summary.put("branchName", ticket.branchName());
        summary.put("pagePath", "/demands/tickets?ticketId=" + ticket.id());
        summary.put("updatedAt", ticket.updatedAt());
        return summary;
    }

    private static Boolean parseEnabled(String enabled) {
        if (enabled == null || enabled.isBlank()) return null;
        String value = enabled.trim().toLowerCase(Locale.ROOT);
        if ("true".equals(value)) return Boolean.TRUE;
        if ("false".equals(value)) return Boolean.FALSE;
        throw new IllegalArgumentException("enabled 只能为 true 或 false");
    }

    static String formatInZone(java.time.LocalDateTime utc, String zoneId) {
        return utc == null ? null : utc.atOffset(ZoneOffset.UTC).atZoneSameInstant(ZoneId.of(zoneId)).format(STAMP);
    }
}
