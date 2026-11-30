package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.service.ai.AiProviderConfigService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** 工作线程只承载本机执行，数据库才是任务真相；重启或多实例不依赖内存去重。 */
@Service
public class AgentExecutionCoordinator {
    private static final Logger log = LoggerFactory.getLogger(AgentExecutionCoordinator.class);
    private AgentMonitorExecutionService monitorExecution;
    @org.springframework.beans.factory.annotation.Autowired
    public void setMonitorExecution(AgentMonitorExecutionService service) { this.monitorExecution = service; }
    private AgentChatExecutionService chatExecution;
    /** REQ-5e0a9e11：对话轮次执行服务；可选注入，未装配时对话轮次按资源不可用收尾（测试与裁剪组装不受影响）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setChatExecution(AgentChatExecutionService service) { this.chatExecution = service; }
    private AgentConversationPostbackService postbacks;
    /** REQ-5e0a9e11 T-14：职责执行轮次回贴归属人会话；可选注入，未装配时跳过（不影响轮次结果）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPostbacks(AgentConversationPostbackService service) { this.postbacks = service; }
    private final AgentMapper mapper;
    private final AgentWorkbenchService workbench;
    private final AgentRunStore store;
    private final AiProviderConfigService providers;
    private final AgentRunNotifier runNotifier;
    private final AgentIssueService issueService;
    private final Map<String, AgentExecutionAdapter> adapters;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService pulses = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("agent-heartbeat").factory());
    private final ConcurrentMap<String, Execution> local = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    public AgentExecutionCoordinator(AgentMapper mapper, AgentWorkbenchService workbench, AgentRunStore store,
                                     AiProviderConfigService providers, AgentRunNotifier runNotifier,
                                     AgentIssueService issueService, List<AgentExecutionAdapter> adapters) {
        this.mapper = mapper;
        this.workbench = workbench;
        this.store = store;
        this.providers = providers;
        this.runNotifier = runNotifier;
        this.issueService = issueService;
        Map<String, AgentExecutionAdapter> registered = new HashMap<>();
        adapters.forEach(adapter -> {
            if (registered.putIfAbsent(adapter.channelType(), adapter) != null) throw new IllegalArgumentException("执行通道重复: " + adapter.channelType());
        });
        this.adapters = Map.copyOf(registered);
        pulses.scheduleWithFixedDelay(this::heartbeat, 1, 5, TimeUnit.SECONDS);
    }

    public void tick() {
        if (closed.get()) return;
        var now = LocalDateTime.now(ZoneOffset.UTC);
        for (String task : mapper.findDueTaskIds(now)) {
            try { workbench.dispatchScheduledTask(task); }
            catch (RuntimeException ex) { log.warn("Agent scheduled task was not enqueued. taskId={}, errorType={}", task, ex.getClass().getSimpleName()); }
        }
        for (String run : mapper.findExpiredRunIds(now)) {
            try { store.recoverExpired(run); }
            catch (RuntimeException ex) { log.warn("Agent run recovery failed. runId={}, errorType={}", run, ex.getClass().getSimpleName()); }
        }
        while (!closed.get()) {
            AgentRunEntity claimed = store.claim();
            if (claimed == null) break;
            var execution = new Execution(claimed);
            local.put(claimed.id(), execution);
            try {
                workers.submit(() -> execute(execution));
            } catch (RejectedExecutionException ex) {
                local.remove(claimed.id());
                store.finish(claimed.id(), claimed.ownerToken(), "WAITING_RESOURCE", null, "执行器正在停止，请稍后重试");
            }
        }
    }

    private void execute(Execution execution) {
        execution.thread = Thread.currentThread();
        var claim = execution.claim;
        try {
            store.requireActive(claim.id(), claim.ownerToken());
            // REQ-5e0a9e11 运行分流：对话轮次走专用执行服务，跳过监测准备、预警通知与问题摄取；
            // 心跳/取消/租约/预算机制与任务轮次共用（本方法外层 catch/finally 与 heartbeat 不区分交互类型）。
            if ("CHAT".equals(claim.interaction())) {
                if (chatExecution == null) {
                    store.finish(claim.id(), claim.ownerToken(), "WAITING_RESOURCE", null, "对话执行服务未装配，请联系管理员");
                    return;
                }
                chatExecution.execute(claim.id(), claim.ownerToken());
                return;
            }
            var provider = providers.getEnabledById(store.context(claim).configuration().providerConfigId());
            var adapter = adapters.get(provider.getChannelType());
            if (adapter == null) {
                store.finish(claim.id(), claim.ownerToken(), "WAITING_RESOURCE", null, "所选 AI 通道缺少可用执行适配器: " + provider.getChannelType());
                return;
            }
            if (monitorExecution != null) monitorExecution.prepare(claim.id(), claim.ownerToken());
            adapter.execute(claim.id(), claim.ownerToken());
            // 巡检通知：仅在运行完成且报告含 P0/P1 时发送；失败不影响运行结果（内部吞异常）。
            runNotifier.notifyCompletion(claim.id());
            // 结构化问题摄取（REQ-4d361388）：结果含 problems 时聚合入工单表；失败不影响运行结果。
            // 巡检结束瞬间连接池可能被 CLI 密集查询占满（同通知器），瞬时事务异常退避重试三次。
            for (int attempt = 1; attempt <= 3; attempt++) {
                try {
                    if (attempt > 1) Thread.sleep(2000L * attempt);
                    issueService.ingest(claim.id());
                    break;
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (RuntimeException ex) {
                    if (attempt == 3) log.warn("Agent issue ingest failed. runId={}, errorType={}", claim.id(), ex.getClass().getSimpleName());
                }
            }
            // REQ-5e0a9e11 T-14：职责执行轮次回贴归属人会话——轮次完成事务之外尽力执行，失败只记日志，
            // 不影响轮次结果、预警与工单摄取（回贴服务内部对非 duty 任务与非终态静默跳过）。
            if (postbacks != null) {
                try {
                    postbacks.postTaskRunReceipt(claim.id());
                } catch (RuntimeException ex) {
                    log.warn("Agent duty run receipt postback failed. runId={}, errorType={}",
                            claim.id(), ex.getClass().getSimpleName());
                }
            }
        } catch (AgentRunStore.LeaseLost ex) {
            // 失租约执行器不能完成或复活任务，交由持久化恢复流程处理。
            log.info("Agent worker lost ownership. runId={}", claim.id());
        } catch (RuntimeException ex) {
            Thread.interrupted();
            try {
                var current = store.get(claim.id());
                if (current.externalHandle() == null) {
                    String state = ex instanceof AgentRunStore.BudgetExceeded ? "WAITING_INPUT" : "FAILED";
                    store.finish(claim.id(), claim.ownerToken(), state, null, ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage());
                }
                // 有外部句柄时不推断调用已停止。心跳停止后，由恢复流程显式标记待对账。
            } catch (RuntimeException failure) {
                log.warn("Agent execution stopped with unresolved state. runId={}, errorType={}", claim.id(), failure.getClass().getSimpleName());
            }
        } finally {
            local.remove(claim.id(), execution);
        }
    }

    private void heartbeat() {
        for (var execution : local.values()) {
            try {
                var run = store.heartbeat(execution.claim.id(), execution.claim.ownerToken(), execution.elapsed());
                if (run.cancelRequested() || execution.elapsed() >= store.context(run).configuration().maxRunSeconds() * 1000L) execution.interrupt();
            } catch (RuntimeException ex) {
                // 数据库或租约不可用时立即停止本机继续行动，不能自发续租或转交另一个模型。
                execution.interrupt();
            } catch (Throwable error) {
                // 心跳线程是单线程调度器，任何逃逸异常都会静默终止全部后续心跳，导致健康执行被误判失联。
                execution.interrupt();
                log.warn("Agent heartbeat stopped by unexpected error. runId={}, errorType={}", execution.claim.id(), error.getClass().getSimpleName());
            }
        }
    }

    @PreDestroy
    public void close() {
        closed.set(true);
        pulses.shutdownNow();
        local.values().forEach(Execution::interrupt);
        workers.shutdownNow();
    }

    private static final class Execution {
        private final AgentRunEntity claim;
        private final long started = System.nanoTime();
        private volatile Thread thread;
        private Execution(AgentRunEntity claim) { this.claim = claim; }
        private long elapsed() { return claim.elapsedMillis() + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started); }
        private void interrupt() { if (thread != null) thread.interrupt(); }
    }
}
