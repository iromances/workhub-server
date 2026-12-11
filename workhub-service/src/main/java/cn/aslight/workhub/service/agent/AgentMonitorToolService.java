package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.agent.AgentMonitorRunMapper;
import cn.aslight.workhub.dao.ops.AccountingMonitorMapper;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.ops.AccountingManualRunRequest;
import cn.aslight.workhub.service.ops.AccountingMonitorService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * MCP 工具 run_business_monitor（REQ-c051a911）：模型在对话里提交一个正式的业务监测批次并在上限内等待结果。
 * 身份来自本轮工具令牌定位到的轮次，而非模型参数；同一轮同一场景幂等（重复调用返回同一批次）。
 * 关联与提交同事务；监测批次独立执行，不因轮次结束而丢失。
 */
@Service
public class AgentMonitorToolService {
    /** 单次等待上限：超时返回“运行中”，模型可再次调用（同一轮同一场景返回同一批次）。 */
    static final long WAIT_LIMIT_SECONDS = 120;
    private static final long POLL_MILLIS = 2000;
    private static final Set<String> RUNNING = Set.of("PENDING", "RUNNING");

    private final AgentMapper mapper;
    private final AgentRunStore store;
    private final AgentAccessService access;
    private final AccountingMonitorMapper configs;
    private final AccountingMonitorService monitors;
    private final AgentMonitorRunMapper links;
    private final TransactionTemplate transaction;

    public AgentMonitorToolService(AgentMapper mapper, AgentRunStore store, AgentAccessService access,
                                   AccountingMonitorMapper configs, AccountingMonitorService monitors,
                                   AgentMonitorRunMapper links, TransactionTemplate transactionTemplate) {
        this.mapper = mapper;
        this.store = store;
        this.access = access;
        this.configs = configs;
        this.monitors = monitors;
        this.links = links;
        this.transaction = transactionTemplate;
    }

    public Map<String, Object> runForChatTurn(Long configId, LocalDate checkDate) {
        var run = AgentChatRunLocator.requireRun(mapper, "run_business_monitor");
        var context = store.toolContext(run.id());
        access.requireExecution(context, "monitor.scenario.execute", Set.of("ops:accounting:run", "ops:accounting:manage"));
        if (configId == null || configId <= 0) throw new IllegalArgumentException("configId 不能为空");
        var config = configs.findById(configId);
        if (config == null) throw new IllegalArgumentException("业务监测场景不存在");
        access.requireScope(context, new AgentScope(config.businessLineCode(), config.environmentCode()));
        Long monitorId = submit(run, context.requestedBy(), configId, checkDate);
        Map<String, Object> outcome = new LinkedHashMap<>();
        outcome.put("configId", configId);
        outcome.put("configName", config.displayName());
        outcome.put("monitorRunId", monitorId);
        long deadline = System.nanoTime() + WAIT_LIMIT_SECONDS * 1_000_000_000L;
        while (true) {
            var detail = monitors.detail(monitorId);
            String status = String.valueOf(detail.run().status());
            if (!RUNNING.contains(status)) {
                var rules = new ArrayList<Map<String, Object>>();
                for (var result : detail.results()) {
                    var rule = new LinkedHashMap<String, Object>();
                    rule.put("ruleCode", result.ruleCode());
                    rule.put("ruleName", result.ruleName());
                    rule.put("status", result.status());
                    rule.put("anomalyCount", result.anomalyCount());
                    rule.put("differenceAmount", result.differenceAmount());
                    rule.put("message", result.message() == null ? "" : result.message());
                    rules.add(rule);
                }
                outcome.put("completed", true);
                outcome.put("status", status);
                outcome.put("rules", rules);
                outcome.put("reportInstruction", "业务监测按本批次实际规则结果报告，FAILED/未执行/无样本不能判为正常；规则间差额不相加。");
                // 事件形态与原任务执行一致（含批次号），对话页据此展示规则结果并跳转核对批次。
                store.recordToolEvent(run.id(), "monitor:" + configId + ":result", "BUSINESS_MONITOR_RESULT",
                        Map.of("configId", configId, "monitorRunId", monitorId, "status", status, "rules", rules,
                                "run", Map.of("runNo", String.valueOf(detail.run().runNo()), "status", status)));
                return outcome;
            }
            // 轮次已结束（被停止或失联收尾）时不再等待；批次独立执行，关联已保存。
            AgentRunEntity current = mapper.findRun(run.id());
            if (current == null || !Set.of("RUNNING", "CANCELLING").contains(current.status()) || System.nanoTime() >= deadline) break;
            try {
                Thread.sleep(POLL_MILLIS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        outcome.put("completed", false);
        outcome.put("status", "RUNNING");
        outcome.put("note", "监测批次仍在执行，单次最多等待 " + WAIT_LIMIT_SECONDS + " 秒；稍后可再次调用本工具，同一轮同一场景返回同一批次。");
        return outcome;
    }

    /** 场景行锁内提交并登记关联，保证同一轮同一场景只提交一次。 */
    private Long submit(AgentRunEntity run, String requestedBy, Long configId, LocalDate checkDate) {
        Long monitorId = transaction.execute(status -> {
            if (configs.lockConfig(configId) == null) throw new IllegalArgumentException("业务监测场景不存在");
            Long saved = links.find(run.id(), configId);
            if (saved != null) return saved;
            var result = monitors.submitManual(new AccountingManualRunRequest(configId, checkDate, "agent:" + run.id() + ":" + configId), requestedBy);
            links.insert(run.id(), configId, result.id());
            return result.id();
        });
        store.recordToolEvent(run.id(), "monitor:" + configId + ":submitted", "BUSINESS_MONITOR_SUBMITTED",
                Map.of("configId", configId, "monitorRunId", monitorId));
        return monitorId;
    }
}
