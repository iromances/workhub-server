package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.service.ops.patrol.PatrolTaskService;
import cn.aslight.workhub.service.ticket.IterationTicketAutomationService;
import cn.aslight.workhub.service.ticket.IterationTicketService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.*;

/**
 * 轮次结束钩子（REQ-c051a911，REQ-2c66af44）：有正式报告的轮次先受理巡检工单、再按已提交的决定通报（v2.2）；
 * TICKET_DEV 会话按交付核验推进工单至开发完成。REQ-8537152e：信号核实的批次收口之后，巡检任务按报告算缺项并收口。
 */
class AgentTurnHooksTest {
    private static final LocalDateTime CREATED = LocalDateTime.of(2026, 12, 14, 8, 0);
    private final AgentMapper mapper = mock(AgentMapper.class);
    private final AgentReportService reports = mock(AgentReportService.class);
    private final AgentRunNotifier notifier = mock(AgentRunNotifier.class);
    private final IterationTicketService tickets = mock(IterationTicketService.class);
    private final IterationTicketAutomationService ticketAutomation = mock(IterationTicketAutomationService.class);
    private AgentTurnHooks hooks;

    @BeforeEach
    void setUp() {
        hooks = new AgentTurnHooks(mapper, reports, notifier, tickets, ticketAutomation);
    }

    @Test
    void completedTurnIngestsTicketsBeforeNotifying() {
        turn("COMPLETED", AgentConversationEntity.USER);
        when(reports.count("run-1")).thenReturn(2L);

        hooks.afterTurn("run-1");

        var order = inOrder(notifier, tickets);
        order.verify(tickets).ingestReport("run-1");
        order.verify(notifier).notifyCompletion("run-1");
        verifyNoInteractions(ticketAutomation);
    }

    @Test
    void completedTurnWithoutReportSkipsReportHooks() {
        turn("COMPLETED", AgentConversationEntity.SCHEDULE);
        when(reports.count("run-1")).thenReturn(0L);

        hooks.afterTurn("run-1");

        verifyNoInteractions(notifier, tickets, ticketAutomation);
    }

    @Test
    void ticketDevTurnSettlesWhetherOrNotItProducedAReport() {
        turn("COMPLETED", AgentConversationEntity.TICKET_DEV);
        when(reports.count("run-1")).thenReturn(0L);
        hooks.afterTurn("run-1");
        verify(ticketAutomation).settleDevTurn("run-1");

        turn("FAILED", AgentConversationEntity.TICKET_DEV);
        hooks.afterTurn("run-1");
        verify(ticketAutomation, times(2)).settleDevTurn("run-1");
        verifyNoInteractions(notifier, tickets);
    }

    @Test
    void unfinishedTurnSkipsReportHooks() {
        turn("FAILED", AgentConversationEntity.USER);
        hooks.afterTurn("run-1");
        verifyNoInteractions(reports, notifier, tickets, ticketAutomation);
    }

    @Test
    void intakeDevTurnIsLeftToTheIntakeProgressWatch() {
        turn("COMPLETED", AgentConversationEntity.INTAKE_DEV);
        when(reports.count("run-1")).thenReturn(0L);
        hooks.afterTurn("run-1");
        verifyNoInteractions(notifier, tickets, ticketAutomation);
    }

    @Test
    void hookFailureIsRetriedThenSwallowedSoTheDispatchLoopSurvives() {
        turn("COMPLETED", AgentConversationEntity.TICKET_DEV);
        when(reports.count("run-1")).thenReturn(1L);
        doThrow(new IllegalStateException("连接池已满")).when(notifier).notifyCompletion("run-1");

        assertDoesNotThrow(() -> hooks.afterTurn("run-1"));

        verify(notifier, times(3)).notifyCompletion("run-1");
        verify(ticketAutomation).settleDevTurn("run-1");
    }

    @Test
    void ingestFailurePreventsUncommittedNotifications() {
        turn("COMPLETED", AgentConversationEntity.SCHEDULE);
        when(reports.count("run-1")).thenReturn(1L);
        doThrow(new IllegalStateException("GitLab 访问失败")).when(tickets).ingestReport("run-1");

        assertDoesNotThrow(() -> hooks.afterTurn("run-1"));

        verifyNoInteractions(notifier);
        verify(tickets, times(3)).ingestReport("run-1");
    }

    @Test
    void orgTaskSettlementRunsForEveryTerminalTurnAndItsFailureDoesNotBlockTheRest() {
        // REQ-2f35ccc2：组织任务的收尾对每个到终态的轮次都尝试，任务与轮次对不上时什么都不做
        turn("FAILED", AgentConversationEntity.ORG_TASK);
        var orgTasks = mock(AgentOrgTasks.class);
        org.springframework.test.util.ReflectionTestUtils.setField(hooks, "orgTasks", orgTasks);
        hooks.afterTurn("run-1");
        verify(orgTasks).afterTurn("run-1");
        verifyNoInteractions(notifier, tickets, ticketAutomation);

        // 收尾失败重试后成功；同一次钩子里的预警与工单摄取照常
        turn("COMPLETED", AgentConversationEntity.USER);
        when(reports.count("run-1")).thenReturn(1L);
        doThrow(new IllegalStateException("数据库不可用")).doNothing().when(orgTasks).afterTurn("run-1");
        hooks.afterTurn("run-1");
        verify(orgTasks, times(3)).afterTurn("run-1");
        verify(notifier).notifyCompletion("run-1");
        verify(tickets).ingestReport("run-1");
    }

    @Test
    void patrolTaskSettlementRunsAfterTheSignalBatchSettlement() {
        // REQ-8537152e：信号核实的轮次先收口批次（事件结论、通报与建单），再由巡检任务按报告算缺项并落终态
        turn("COMPLETED", AgentConversationEntity.SIGNAL);
        when(reports.count("run-1")).thenReturn(1L);
        var signalBatches = mock(cn.aslight.workhub.service.ops.signal.SignalBatchService.class);
        var patrolTasks = mock(PatrolTaskService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(hooks, "signalBatches", signalBatches);
        org.springframework.test.util.ReflectionTestUtils.setField(hooks, "patrolTasks", patrolTasks);

        hooks.afterTurn("run-1");

        var order = inOrder(notifier, tickets, signalBatches, patrolTasks);
        order.verify(tickets).ingestReport("run-1");
        order.verify(notifier).notifyCompletion("run-1");
        order.verify(signalBatches).afterTurn("run-1");
        order.verify(patrolTasks).settle("run-1");
    }

    @Test
    void patrolTaskSettlementCoversEveryTerminalTurnAndItsFailureIsSwallowed() {
        // 定时、即时派发的轮次没有批次可收口；失败的轮次也要收口任务（记成失败与全部缺项）
        turn("FAILED", AgentConversationEntity.SCHEDULE);
        var patrolTasks = mock(PatrolTaskService.class);
        doThrow(new IllegalStateException("任务表被锁")).doNothing().when(patrolTasks).settle("run-1");
        org.springframework.test.util.ReflectionTestUtils.setField(hooks, "patrolTasks", patrolTasks);

        assertDoesNotThrow(() -> hooks.afterTurn("run-1"));

        verify(patrolTasks, times(2)).settle("run-1");
        verifyNoInteractions(notifier, tickets, ticketAutomation);
    }

    @Test
    void ticketRechecksOnlyWriteBackToTheOriginalTicket() {
        // REQ-8537152e：工单复查结果仅回写原单，不走普通巡检通报和建单路径
        turn("COMPLETED", AgentConversationEntity.TICKET_RECHECK);
        when(reports.count("run-1")).thenReturn(1L);
        var ticketRecheck = mock(cn.aslight.workhub.service.ticket.TicketRecheckService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(hooks, "ticketRecheck", ticketRecheck);

        hooks.afterTurn("run-1");

        verify(ticketRecheck).afterTurn("run-1");
        verifyNoInteractions(notifier, tickets, ticketAutomation);

        // 复查的轮次失败也要回写；回写失败重试后吞掉，不影响同一轮里的其他钩子
        turn("FAILED", AgentConversationEntity.TICKET_RECHECK);
        doThrow(new IllegalStateException("工单被锁")).doNothing().when(ticketRecheck).afterTurn("run-1");
        assertDoesNotThrow(() -> hooks.afterTurn("run-1"));
        verify(ticketRecheck, times(3)).afterTurn("run-1");

        // 其他来源的轮次不走这条回写
        turn("COMPLETED", AgentConversationEntity.SCHEDULE);
        hooks.afterTurn("run-1");
        verify(ticketRecheck, times(3)).afterTurn("run-1");
    }

    @Test
    void imTaskTurnsAreHandedToTheImSettlementAndOtherSourcesAreNot() {
        // REQ-f28567e3：会话里 @ 数字分身的轮次结束后把结果交回接入平台；成功、失败、被取消的轮次都要收口，其他来源的不调
        var imTasks = mock(cn.aslight.workhub.service.im.ImTaskService.class);
        org.springframework.test.util.ReflectionTestUtils.setField(hooks, "imTasks", imTasks);
        turn("COMPLETED", AgentConversationEntity.AGENT_TASK);
        hooks.afterTurn("run-1");
        turn("FAILED", AgentConversationEntity.AGENT_TASK);
        hooks.afterTurn("run-1");
        verify(imTasks, times(2)).settle("run-1");

        // 其他来源的轮次不调：这条是 COMPLETED 的定时轮次
        turn("COMPLETED", AgentConversationEntity.SCHEDULE);
        hooks.afterTurn("run-1");
        verify(imTasks, times(2)).settle("run-1");
    }

    @Test
    void imSettlementFailureIsRetriedThenSwallowedAndIsOptionalWhenNotWired() {
        // 交回失败只记日志并重试，不能让派发循环受影响；对账另由 Agent 接入连接器兜底
        var imTasks = mock(cn.aslight.workhub.service.im.ImTaskService.class);
        doThrow(new IllegalStateException("数据库不可用")).doNothing().when(imTasks).settle("run-1");
        org.springframework.test.util.ReflectionTestUtils.setField(hooks, "imTasks", imTasks);
        turn("COMPLETED", AgentConversationEntity.AGENT_TASK);
        assertDoesNotThrow(() -> hooks.afterTurn("run-1"));
        verify(imTasks, times(2)).settle("run-1");

        // 没有装配平台任务服务时（裁剪组装）照常结束
        org.springframework.test.util.ReflectionTestUtils.setField(hooks, "imTasks", null);
        assertDoesNotThrow(() -> hooks.afterTurn("run-1"));
        verify(imTasks, times(2)).settle("run-1");
    }

    @Test
    void testExecuteTurnsAreSettledAndNeverIngestPatrolTickets() {
        // REQ-e28a2785：测试执行的轮次结束后收口轮次（成功、失败都要）；即使员工提交了报告，也不走巡检式的建单和通报
        var testExecution = mock(cn.aslight.workhub.service.test.TestExecuteSettlement.class);
        org.springframework.test.util.ReflectionTestUtils.setField(hooks, "testExecution", testExecution);
        turn("COMPLETED", AgentConversationEntity.TEST_EXECUTE);
        when(reports.count("run-1")).thenReturn(1L);
        hooks.afterTurn("run-1");
        turn("FAILED", AgentConversationEntity.TEST_EXECUTE);
        hooks.afterTurn("run-1");
        verify(testExecution, times(2)).settle("run-1");
        verifyNoInteractions(notifier, tickets, ticketAutomation);

        // 其他来源的轮次不调
        turn("COMPLETED", AgentConversationEntity.SCHEDULE);
        hooks.afterTurn("run-1");
        verify(testExecution, times(2)).settle("run-1");

        // 没有装配测试收口服务时（裁剪组装）照常结束
        org.springframework.test.util.ReflectionTestUtils.setField(hooks, "testExecution", null);
        turn("COMPLETED", AgentConversationEntity.TEST_EXECUTE);
        assertDoesNotThrow(() -> hooks.afterTurn("run-1"));
    }

    private void turn(String status, String conversationSource) {
        var spec = new ObjectMapper().writeValueAsString(new AgentRunSpec("巡检", List.of(new AgentScope("BL000001", "PROD"))));
        when(mapper.findRun("run-1")).thenReturn(new AgentRunEntity("run-1", "agent-1", "trigger", "admin", "{}", spec, "{}",
                status, 1, 0, false, null, null, null, null, null, 0, CREATED, CREATED, "conversation-1", "message-1", null));
        when(mapper.findConversation("conversation-1")).thenReturn(conversationSource == null ? null
                : new AgentConversationEntity("conversation-1", "agent-1", "标题", null, null, 0, "admin", 0, CREATED, CREATED,
                conversationSource, null));
    }
}
