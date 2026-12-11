package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.*;

/** 轮次结束钩子（REQ-c051a911）：完成且提交过报告才预警与摄取工单；问题修复会话按交付核验结果推进；钩子失败不影响派发循环。 */
class AgentTurnHooksTest {
    private static final LocalDateTime CREATED = LocalDateTime.of(2026, 11, 12, 8, 0);
    private final AgentMapper mapper = mock(AgentMapper.class);
    private final AgentReportService reports = mock(AgentReportService.class);
    private final AgentRunNotifier notifier = mock(AgentRunNotifier.class);
    private final AgentIssueService issues = mock(AgentIssueService.class);
    private final AgentFixService fixes = mock(AgentFixService.class);
    private AgentTurnHooks hooks;

    @BeforeEach
    void setUp() {
        hooks = new AgentTurnHooks(mapper, reports, notifier, issues, fixes);
    }

    @Test
    void completedTurnWithReportNotifiesBeforeIngestingIssues() {
        turn("COMPLETED", AgentConversationEntity.USER);
        when(reports.count("run-1")).thenReturn(2L);

        hooks.afterTurn("run-1");

        InOrder order = inOrder(notifier, issues);
        order.verify(notifier).notifyCompletion("run-1");
        order.verify(issues).ingest("run-1");
        verifyNoInteractions(fixes);
    }

    @Test
    void completedTurnWithoutReportSkipsReportHooks() {
        turn("COMPLETED", AgentConversationEntity.SCHEDULE);
        when(reports.count("run-1")).thenReturn(0L);

        hooks.afterTurn("run-1");

        verifyNoInteractions(notifier, issues, fixes);
    }

    @Test
    void issueFixTurnSettlesWhetherOrNotItSucceededOrProducedAReport() {
        turn("COMPLETED", AgentConversationEntity.ISSUE_FIX);
        when(reports.count("run-1")).thenReturn(0L);
        hooks.afterTurn("run-1");
        verify(fixes).settleTurn("run-1");

        turn("FAILED", AgentConversationEntity.ISSUE_FIX);
        hooks.afterTurn("run-1");
        verify(fixes, times(2)).settleTurn("run-1");
        verifyNoInteractions(notifier, issues);
    }

    @Test
    void unfinishedTurnSkipsReportHooks() {
        turn("FAILED", AgentConversationEntity.USER);
        hooks.afterTurn("run-1");
        verifyNoInteractions(reports, notifier, issues, fixes);
    }

    @Test
    void intakeDevTurnIsLeftToTheIntakeProgressWatch() {
        turn("COMPLETED", AgentConversationEntity.INTAKE_DEV);
        when(reports.count("run-1")).thenReturn(0L);
        hooks.afterTurn("run-1");
        verifyNoInteractions(notifier, issues, fixes);
    }

    @Test
    void missingRunOrConversationIsIgnored() {
        hooks.afterTurn("missing");
        verifyNoInteractions(reports, notifier, issues, fixes);

        turn("COMPLETED", null);
        when(reports.count("run-1")).thenReturn(1L);
        hooks.afterTurn("run-1");
        verify(notifier).notifyCompletion("run-1");
        verify(issues).ingest("run-1");
        verifyNoInteractions(fixes);
    }

    /** 钩子在派发循环里执行：重试三次仍失败只能记日志，不能让循环线程退出，也不能挡住后面的钩子。 */
    @Test
    void hookFailureIsRetriedThenSwallowedSoTheDispatchLoopSurvives() {
        turn("COMPLETED", AgentConversationEntity.USER);
        when(reports.count("run-1")).thenReturn(1L);
        doThrow(new IllegalStateException("连接池已满")).when(notifier).notifyCompletion("run-1");

        assertDoesNotThrow(() -> hooks.afterTurn("run-1"));

        verify(notifier, times(3)).notifyCompletion("run-1");
        verify(issues).ingest("run-1");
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
