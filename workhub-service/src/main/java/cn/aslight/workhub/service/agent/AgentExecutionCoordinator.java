package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 数字员工的派发循环（REQ-c051a911）：每轮先处理到期的员工定时（建会话、入队），再恢复过期租约，然后领取排队轮次。
 * 同一员工最多同时执行 workhub.agent.concurrent-runs-per-employee 个轮次，同会话、涉及系统任务的记忆轮次与定时轮次各自串行（REQ-d3447596）。
 * 工作线程只承载本机执行，数据库才是轮次真相；重启或多实例不依赖内存去重。
 */
@Service
public class AgentExecutionCoordinator {
    @org.springframework.beans.factory.annotation.Autowired
    private cn.aslight.workhub.service.collaboration.PatrolExecution patrol;
    /** REQ-2f35ccc2：组织任务对账（轮次已结束而任务仍未结束的记录）；延迟注入，未配置时跳过。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private AgentOrgTasks orgTasks;
    /** REQ-79894896：A2A 任务对账（超时、漏掉的收尾、服务停用后的收尾）；延迟注入，未配置时跳过。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private A2aTasks a2aTasks;
    /** REQ-8537152e：工单复查对账（轮次已结束而复查没有结论的记录）；延迟注入，未配置时跳过。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private cn.aslight.workhub.service.ticket.TicketRecheckService ticketRecheck;
    /** REQ-e28a2785：测试轮次自动执行的对账（执行中而运行已结束的轮次）；延迟注入，未配置时跳过。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private cn.aslight.workhub.service.test.TestExecuteSettlement testExecution;
    private static final Logger log = LoggerFactory.getLogger(AgentExecutionCoordinator.class);
    private final AgentMapper mapper;
    private final AgentRunStore store;
    private final AgentScheduleDispatcher schedules;
    private final AgentChatExecutionService chatExecution;
    private final AgentTurnHooks hooks;
    private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService pulses = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().daemon().name("agent-heartbeat").factory());
    private final ConcurrentMap<String, Execution> local = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    public AgentExecutionCoordinator(AgentMapper mapper, AgentRunStore store, AgentScheduleDispatcher schedules,
                                     AgentChatExecutionService chatExecution, AgentTurnHooks hooks) {
        this.mapper = mapper;
        this.store = store;
        this.schedules = schedules;
        this.chatExecution = chatExecution;
        this.hooks = hooks;
        pulses.scheduleWithFixedDelay(this::heartbeat, 1, 5, TimeUnit.SECONDS);
    }

    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private cn.aslight.workhub.service.system.DynamicJobScheduler scheduler;
    private final AtomicBoolean waking = new AtomicBoolean();
    private final AtomicBoolean requested = new AtomicBoolean();

    /** 合并同一时刻的唤醒，轮询仍负责跨实例和失败兜底。 */
    void wake() {
        if (closed.get() || scheduler == null) return;
        requested.set(true);
        if (!waking.compareAndSet(false, true)) return;
        Thread.startVirtualThread(() -> {
            try {
                while (requested.getAndSet(false) && !closed.get()) {
                    if (scheduler.scheduledHere("AGENT_EXECUTION_DISPATCH")) drain();
                }
            } catch (RuntimeException ex) {
                log.warn("即时派发失败，等待定时派发。type={}", ex.getClass().getSimpleName());
            } finally {
                waking.set(false);
                if (requested.get()) wake();
            }
        });
    }

    /** 拒绝已提交后立即告知本机持租约的执行线程，其他实例通过心跳停止。 */
    void interruptBlocked(String id, String owner) {
        var current = local.get(id);
        if (current != null && current.claim.ownerToken().equals(owner)) current.interrupt();
    }

    public void tick() {
        if (closed.get()) return;
        schedules.dispatchDue();
        if (patrol != null) {
            try { patrol.tick(); }
            catch (RuntimeException ex) { log.warn("协作对账失败 {}", ex.getClass().getSimpleName()); }
        }
        if (orgTasks != null) {
            try { orgTasks.reconcile(); }
            catch (RuntimeException ex) { log.warn("组织任务对账失败 {}", ex.getClass().getSimpleName()); }
        }
        if (a2aTasks != null) {
            try { a2aTasks.reconcile(); }
            catch (RuntimeException ex) { log.warn("A2A 任务对账失败 {}", ex.getClass().getSimpleName()); }
        }
        if (ticketRecheck != null) {
            try { ticketRecheck.reconcile(); }
            catch (RuntimeException ex) { log.warn("工单复查对账失败 {}", ex.getClass().getSimpleName()); }
        }
        if (testExecution != null) {
            try { testExecution.reconcile(); }
            catch (RuntimeException ex) { log.warn("测试执行对账失败 {}", ex.getClass().getSimpleName()); }
        }
        var now = LocalDateTime.now(ZoneOffset.UTC);
        for (String run : mapper.findExpiredRunIds(now)) {
            try { store.recoverExpired(run); }
            catch (RuntimeException ex) { log.warn("Agent run recovery failed. runId={}, errorType={}", run, ex.getClass().getSimpleName()); }
        }
        drain();
    }

    /**
     * 只把已排队的轮次领出来执行，不做定时派发与对账。平台刚起完一轮（REQ-8537152e 的信号核实批次）时调用，
     * 不必等下一次 tick；与 tick 并发调用是安全的，领取在派发锁下进行。
     */
    public void drain() {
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
            chatExecution.execute(claim.id(), claim.ownerToken());
            // 轮次已到终态：先撤掉本轮的心跳监护再跑钩子。否则下一次心跳会因「轮次已不处于执行状态」按失约处理并中断本线程，
            // 把下面尽力执行的通报与巡检自动建单打断（访问 GitLab 等阻塞调用会抛 InterruptedException）。
            local.remove(claim.id(), execution);
            if (Thread.interrupted()) log.info("Cleared a pending interrupt before turn hooks. runId={}", claim.id());
            // 通报、工单摄取与修复流转在完成事务之外尽力执行，失败不影响轮次结果。
            hooks.afterTurn(claim.id());
        } catch (AgentRunStore.LeaseLost ex) {
            // 失租约执行器不能完成或复活轮次，交由持久化恢复流程处理。
            log.info("Agent worker lost ownership. runId={}", claim.id());
        } catch (RuntimeException ex) {
            Thread.interrupted();
            // 轮次的失败原因带着 cause 链最里层的真实原因：批次、事件页和日志都从这一句看问题出在哪
            String reason = AgentFailureReason.describe(ex);
            // 先把原因记进日志：下面收尾若再失败，异常信息就只剩这一处
            log.warn("Agent execution failed. runId={}, errorType={}, reason={}", claim.id(), ex.getClass().getSimpleName(), reason);
            try {
                var current = store.get(claim.id());
                if (current.externalHandle() == null) {
                    store.finish(claim.id(), claim.ownerToken(), "FAILED", null, reason);
                }
                // 有外部句柄时不推断调用已停止。心跳停止后，由恢复流程探测进程并收尾。
            } catch (RuntimeException failure) {
                log.warn("Agent execution stopped with unresolved state. runId={}, errorType={}, reason={}", claim.id(),
                        failure.getClass().getSimpleName(), failure.getMessage());
            }
        } finally {
            local.remove(claim.id(), execution);
            wake();
        }
    }

    /** 续租并按取消请求中断执行线程；只看仍在执行中的轮次（包级可见便于单测）。 */
    void heartbeat() {
        for (var execution : local.values()) {
            try {
                var run = store.heartbeat(execution.claim.id(), execution.claim.ownerToken(), execution.elapsed());
                if (run.cancelRequested()) execution.interrupt();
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
