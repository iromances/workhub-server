package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.*;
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
 * 轮次结束钩子（REQ-c051a911，REQ-2c66af44）：有正式报告的轮次先预警、再把巡检报告自动建成迭代工单（v2.2）；
 * TICKET_DEV 会话按交付核验推进工单至开发完成。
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
    void completedTurnWithReportNotifiesThenIngestsInspectionTickets() {
        turn("COMPLETED", AgentConversationEntity.USER);
        when(reports.count("run-1")).thenReturn(2L);

        hooks.afterTurn("run-1");

        var order = inOrder(notifier, tickets);
        order.verify(notifier).notifyCompletion("run-1");
        order.verify(tickets).ingestReport("run-1");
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
    void ingestFailureIsRetriedIndependentlyOfNotification() {
        turn("COMPLETED", AgentConversationEntity.SCHEDULE);
        when(reports.count("run-1")).thenReturn(1L);
        doThrow(new IllegalStateException("GitLab 访问失败")).when(tickets).ingestReport("run-1");

        assertDoesNotThrow(() -> hooks.afterTurn("run-1"));

        verify(notifier).notifyCompletion("run-1");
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

    private void turn(String status, String conversationSource) {
        var spec = new ObjectMapper().writeValueAsString(new AgentRunSpec("巡检", List.of(new AgentScope("BL000001", "PROD"))));
        when(mapper.findRun("run-1")).thenReturn(new AgentRunEntity("run-1", "agent-1", "trigger", "admin", "{}", spec, "{}",
                status, 1, 0, false, null, null, null, null, null, 0, CREATED, CREATED, "conversation-1", "message-1", null));
        when(mapper.findConversation("conversation-1")).thenReturn(conversationSource == null ? null
                : new AgentConversationEntity("conversation-1", "agent-1", "标题", null, null, 0, "admin", 0, CREATED, CREATED,
                conversationSource, null));
    }
}
