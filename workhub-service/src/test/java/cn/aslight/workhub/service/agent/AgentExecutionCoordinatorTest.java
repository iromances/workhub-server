package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class AgentExecutionCoordinatorTest {
    private static final String RATE_LIMIT = "ZCode 对话执行失败；错误类型 rate_limit_error：Upstream rate limit exceeded, please retry later";

    /** 协议失败时外层只是一句固定文案：写进轮次失败原因的要带上 cause 链最里层的真实原因（例如上游限流）。 */
    @Test
    void failureReasonCarriesTheRootCauseOfAWrappedError() {
        var store = mock(AgentRunStore.class);
        var run = mock(AgentRunEntity.class);
        when(run.id()).thenReturn("run-1");
        when(run.ownerToken()).thenReturn("owner-1");
        when(store.claim()).thenReturn(run, (AgentRunEntity) null);
        when(store.get("run-1")).thenReturn(run);
        var chat = mock(AgentChatExecutionService.class);
        doThrow(new IllegalStateException("CLI 协议执行失败", new IllegalArgumentException(RATE_LIMIT))).when(chat).execute("run-1", "owner-1");
        var coordinator = new AgentExecutionCoordinator(mock(AgentMapper.class), store, mock(AgentScheduleDispatcher.class),
                chat, mock(AgentTurnHooks.class));
        try {
            coordinator.tick();
            verify(store, timeout(5000)).finish("run-1", "owner-1", "FAILED", null, "CLI 协议执行失败；原因：" + RATE_LIMIT);
        } finally { coordinator.close(); }
    }

    /** 没有 cause 的异常照旧只记它自己的消息。 */
    @Test
    void failureReasonWithoutACauseIsTheMessageItself() {
        var store = mock(AgentRunStore.class);
        var run = mock(AgentRunEntity.class);
        when(run.id()).thenReturn("run-2");
        when(run.ownerToken()).thenReturn("owner-2");
        when(store.claim()).thenReturn(run, (AgentRunEntity) null);
        when(store.get("run-2")).thenReturn(run);
        var chat = mock(AgentChatExecutionService.class);
        doThrow(new IllegalStateException("对话上下文超过上限")).when(chat).execute("run-2", "owner-2");
        var coordinator = new AgentExecutionCoordinator(mock(AgentMapper.class), store, mock(AgentScheduleDispatcher.class),
                chat, mock(AgentTurnHooks.class));
        try {
            coordinator.tick();
            verify(store, timeout(5000)).finish("run-2", "owner-2", "FAILED", null, "对话上下文超过上限");
        } finally { coordinator.close(); }
    }

    @Test
    void drainsMoreThanOldGlobalMaximumInOneTick() {
        var store = mock(AgentRunStore.class);
        var sequence = new AtomicInteger();
        when(store.claim()).thenAnswer(invocation -> {
            int index = sequence.getAndIncrement();
            if (index >= 40) return null;
            var run = mock(AgentRunEntity.class);
            when(run.id()).thenReturn("run-" + index);
            when(run.ownerToken()).thenReturn("owner-" + index);
            return run;
        });
        // 不调用模型；只观察本轮调度是否把所有已领取任务交给执行器。
        doThrow(new AgentRunStore.LeaseLost("test stop")).when(store).requireActive(anyString(), anyString());
        var coordinator = new AgentExecutionCoordinator(mock(AgentMapper.class), store, mock(AgentScheduleDispatcher.class),
                mock(AgentChatExecutionService.class), mock(AgentTurnHooks.class));
        try {
            coordinator.tick();
            verify(store, times(41)).claim();
            verify(store, timeout(5000).times(40)).requireActive(anyString(), anyString());
        } finally { coordinator.close(); }
    }

    @Test
    void afterTurnHooksRunOutsideHeartbeatMonitoring() throws Exception {
        var store = mock(AgentRunStore.class);
        var run = mock(AgentRunEntity.class);
        when(run.id()).thenReturn("run-1");
        when(run.ownerToken()).thenReturn("owner-1");
        when(store.claim()).thenReturn(run, (AgentRunEntity) null);
        var chat = mock(AgentChatExecutionService.class);
        var hooks = mock(AgentTurnHooks.class);
        var interrupted = new AtomicBoolean();
        var inHook = new CountDownLatch(1);
        doAnswer(invocation -> {
            inHook.countDown();
            try {
                Thread.sleep(1500);
            } catch (InterruptedException ex) {
                interrupted.set(true);
                Thread.currentThread().interrupt();
            }
            return null;
        }).when(hooks).afterTurn("run-1");
        var coordinator = new AgentExecutionCoordinator(mock(AgentMapper.class), store, mock(AgentScheduleDispatcher.class),
                chat, hooks);
        try {
            coordinator.tick();
            assertTrue(inHook.await(5, TimeUnit.SECONDS), "钩子应已开始执行");
            // 轮次完成后的一次心跳：旧实现会按「轮次已不处于执行状态」判定失约并中断工作线程，把钩子里的阻塞调用打断
            coordinator.heartbeat();
            verify(hooks, timeout(5000).times(1)).afterTurn("run-1");
            assertFalse(interrupted.get(), "轮次结束后的钩子不应再被心跳中断");
        } finally { coordinator.close(); }
    }

    @Test
    void tickReconcilesOrgTasksAndSurvivesItsFailure() {
        // REQ-2f35ccc2：每个派发周期对账一次；对账出错只记日志，不影响领取与恢复
        var store = mock(AgentRunStore.class);
        var orgTasks = mock(AgentOrgTasks.class);
        var coordinator = new AgentExecutionCoordinator(mock(AgentMapper.class), store, mock(AgentScheduleDispatcher.class),
                mock(AgentChatExecutionService.class), mock(AgentTurnHooks.class));
        try {
            org.springframework.test.util.ReflectionTestUtils.setField(coordinator, "orgTasks", orgTasks);
            coordinator.tick();
            verify(orgTasks).reconcile();
            doThrow(new IllegalStateException("数据库不可用")).when(orgTasks).reconcile();
            assertDoesNotThrow(coordinator::tick);
            verify(orgTasks, times(2)).reconcile();
            verify(store, times(2)).claim();
        } finally { coordinator.close(); }
    }

    /** REQ-09dc7a9d：运行时长限制已删除。心跳只在请求停止时中断，不再读取员工配置去比较累计耗时。 */
    @Test
    void heartbeatInterruptsOnlyWhenStopIsRequested() throws Exception {
        var store = mock(AgentRunStore.class);
        var run = mock(AgentRunEntity.class);
        when(run.id()).thenReturn("run-1");
        when(run.ownerToken()).thenReturn("owner-1");
        when(store.claim()).thenReturn(run, (AgentRunEntity) null);
        when(store.heartbeat(anyString(), anyString(), anyLong())).thenReturn(run);
        var chat = mock(AgentChatExecutionService.class);
        var stopped = new CountDownLatch(1);
        var executing = new CountDownLatch(1);
        doAnswer(invocation -> {
            executing.countDown();
            try {
                Thread.sleep(10_000);
            } catch (InterruptedException ex) {
                stopped.countDown();
                Thread.currentThread().interrupt();
            }
            return null;
        }).when(chat).execute("run-1", "owner-1");
        var coordinator = new AgentExecutionCoordinator(mock(AgentMapper.class), store, mock(AgentScheduleDispatcher.class),
                chat, mock(AgentTurnHooks.class));
        try {
            coordinator.tick();
            assertTrue(executing.await(5, TimeUnit.SECONDS), "轮次应已开始执行");
            // 未请求停止：续租后放行，不碰配置，执行线程不被中断
            coordinator.heartbeat();
            verify(store).heartbeat(eq("run-1"), eq("owner-1"), anyLong());
            verify(store, never()).context(any());
            assertFalse(stopped.await(300, TimeUnit.MILLISECONDS), "未请求停止时执行线程不应被中断");
            // 请求停止：心跳中断执行线程
            when(run.cancelRequested()).thenReturn(true);
            coordinator.heartbeat();
            assertTrue(stopped.await(5, TimeUnit.SECONDS), "请求停止后执行线程应被中断");
        } finally { coordinator.close(); }
    }
}
