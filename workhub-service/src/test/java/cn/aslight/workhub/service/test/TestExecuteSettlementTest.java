package cn.aslight.workhub.service.test;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.test.TestRoundCaseMapper;
import cn.aslight.workhub.dao.test.TestRoundMapper;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.test.TestRoundEntity;
import cn.aslight.workhub.service.notification.NotificationService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * REQ-e28a2785 T-20：员工运行结束后的收口——没回写的用例标成执行出错，轮次执行状态落成终态，给启动人发站内信；
 * 钩子和对账同时跑到、或者对账重跑，都不会重复处理。
 */
class TestExecuteSettlementTest {
    private final TestRoundMapper rounds = mock(TestRoundMapper.class);
    private final TestRoundCaseMapper roundCases = mock(TestRoundCaseMapper.class);
    private final AgentMapper agents = mock(AgentMapper.class);
    private final IntakeMapper intakes = mock(IntakeMapper.class);
    private final NotificationService notifications = mock(NotificationService.class);
    private final TestExecuteSettlement service = new TestExecuteSettlement(rounds, roundCases, agents, intakes, notifications);

    @Test
    void completedRunMarksUnreportedCasesAsErrorAndTellsTheStarter() {
        TestRoundEntity round = executing("run-1");
        when(rounds.findByExecuteRunId("run-1")).thenReturn(round);
        when(agents.findRun("run-1")).thenReturn(run("COMPLETED", "tester"));
        when(rounds.finishExecution(5L, TestRoundEntity.EXEC_COMPLETED, null)).thenReturn(1);
        when(roundCases.markUnreportedError(5L, "run-1", TestExecuteSettlement.REASON_COMPLETED)).thenReturn(2);
        when(roundCases.countByRoundId(5L)).thenReturn(10);
        when(intakes.findById(303L)).thenReturn(intake());

        service.settle("run-1");

        verify(rounds).updateExecutionSummary(5L, "回写 8 条，没回写 2 条");
        verify(notifications).createSystemNotification(eq("tester"), eq("TEST_ROUND"), contains("TR2026120001"), contains("回写 8 条，没回写 2 条"),
                eq("BL000001"), eq("TEST"), eq("TEST_EXECUTE:5:run-1:COMPLETED"), eq("/demands/test-rounds/5"));
    }

    @Test
    void eachWayARunCanEndMapsToItsOwnExecuteStatusAndReason() {
        assertOutcome("FAILED", TestRoundEntity.EXEC_FAILED, TestExecuteSettlement.REASON_FAILED);
        assertOutcome("CANCELLED", TestRoundEntity.EXEC_CANCELLED, TestExecuteSettlement.REASON_CANCELLED);
        // 等待人工处理的运行对无人值守的测试来说就是终点，否则轮次会一直挂着「执行中」
        assertOutcome("WAITING_INPUT", TestRoundEntity.EXEC_FAILED, TestExecuteSettlement.REASON_WAITING);
        assertOutcome("WAITING_RESOURCE", TestRoundEntity.EXEC_FAILED, TestExecuteSettlement.REASON_WAITING);
    }

    @Test
    void aRunThatIsStillGoingOrARunRecordThatVanishedIsHandledDifferently() {
        when(rounds.findByExecuteRunId("run-1")).thenReturn(executing("run-1"));
        for (String status : List.of("QUEUED", "RUNNING", "CANCELLING")) {
            when(agents.findRun("run-1")).thenReturn(run(status, "tester"));
            service.settle("run-1");
        }
        verify(rounds, never()).finishExecution(anyLong(), anyString(), any());
        verifyNoInteractions(notifications);

        // 运行记录都没了：按异常结束收口，没有可通知的人
        when(agents.findRun("run-1")).thenReturn(null);
        when(rounds.finishExecution(5L, TestRoundEntity.EXEC_FAILED, null)).thenReturn(1);
        when(roundCases.countByRoundId(5L)).thenReturn(3);
        service.settle("run-1");
        verify(roundCases).markUnreportedError(5L, "run-1", TestExecuteSettlement.REASON_LOST);
        verify(rounds).updateExecutionSummary(5L, "回写 3 条，没回写 0 条");
        verifyNoInteractions(notifications);

        // 不是测试执行的运行：什么都不做
        service.settle("run-other");
        service.settle(null);
        verify(rounds, times(1)).finishExecution(anyLong(), anyString(), any());
    }

    @Test
    void onlyTheFirstSettlementWinsAndASettledRoundIsLeftAlone() {
        TestRoundEntity round = executing("run-1");
        when(rounds.findByExecuteRunId("run-1")).thenReturn(round);
        when(agents.findRun("run-1")).thenReturn(run("COMPLETED", "tester"));
        when(rounds.finishExecution(eq(5L), eq(TestRoundEntity.EXEC_COMPLETED), isNull())).thenAnswer(invocation -> {
            if (!TestRoundEntity.EXEC_RUNNING.equals(round.getExecuteStatus())) return 0;
            round.setExecuteStatus(TestRoundEntity.EXEC_COMPLETED);
            return 1;
        });
        when(intakes.findById(303L)).thenReturn(intake());

        service.settle("run-1");
        service.settle("run-1");
        service.settle("run-1");

        // 钩子和对账同时跑到、或者对账重跑：没回写的用例只标一次，站内信只发一次
        verify(roundCases, times(1)).markUnreportedError(eq(5L), eq("run-1"), anyString());
        verify(rounds, times(1)).updateExecutionSummary(eq(5L), anyString());
        verify(notifications, times(1)).createSystemNotification(anyString(), anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString());

        TestRoundEntity settled = executing("run-2");
        settled.setExecuteStatus(TestRoundEntity.EXEC_COMPLETED);
        when(rounds.findByExecuteRunId("run-2")).thenReturn(settled);
        service.settle("run-2");
        verify(agents, never()).findRun("run-2");
    }

    @Test
    void reconcileSettlesExecutingRoundsWhoseRunsHaveEndedAndSkipsTheRest() {
        TestRoundEntity done = executing("run-1");
        TestRoundEntity stillRunning = executing("run-2");
        TestRoundEntity cancelled = executing("run-3");
        when(rounds.findExecuting()).thenReturn(List.of(done, stillRunning, cancelled));
        when(agents.findRun("run-1")).thenReturn(run("COMPLETED", "tester"));
        when(agents.findRun("run-2")).thenReturn(run("RUNNING", "tester"));
        when(agents.findRun("run-3")).thenReturn(run("CANCELLED", "tester"));
        when(rounds.finishExecution(anyLong(), anyString(), isNull())).thenReturn(1);
        when(intakes.findById(303L)).thenReturn(intake());

        assertEquals(2, service.reconcile());

        verify(roundCases).markUnreportedError(5L, "run-1", TestExecuteSettlement.REASON_COMPLETED);
        verify(roundCases).markUnreportedError(5L, "run-3", TestExecuteSettlement.REASON_CANCELLED);
        verify(roundCases, never()).markUnreportedError(eq(5L), eq("run-2"), anyString());
    }

    @Test
    void aNotificationThatFailsDoesNotUndoTheSettlement() {
        when(rounds.findByExecuteRunId("run-1")).thenReturn(executing("run-1"));
        when(agents.findRun("run-1")).thenReturn(run("COMPLETED", "tester"));
        when(rounds.finishExecution(5L, TestRoundEntity.EXEC_COMPLETED, null)).thenReturn(1);
        doThrow(new IllegalStateException("用户不存在")).when(notifications).createSystemNotification(
                anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString(), anyString());

        assertDoesNotThrow(() -> service.settle("run-1"));

        verify(rounds).updateExecutionSummary(eq(5L), anyString());
    }

    private void assertOutcome(String runStatus, String expectedExecuteStatus, String expectedReason) {
        TestRoundEntity round = executing("run-" + runStatus);
        when(rounds.findByExecuteRunId("run-" + runStatus)).thenReturn(round);
        when(agents.findRun("run-" + runStatus)).thenReturn(run(runStatus, "tester"));
        when(rounds.finishExecution(5L, expectedExecuteStatus, null)).thenReturn(1);
        when(intakes.findById(303L)).thenReturn(intake());

        service.settle("run-" + runStatus);

        verify(roundCases).markUnreportedError(5L, "run-" + runStatus, expectedReason);
        verify(notifications).createSystemNotification(eq("tester"), eq("TEST_ROUND"), anyString(), anyString(), anyString(), anyString(),
                eq("TEST_EXECUTE:5:run-" + runStatus + ":" + expectedExecuteStatus), anyString());
        // 负向检查：这个状态不会被记成别的执行状态
        for (String other : List.of(TestRoundEntity.EXEC_COMPLETED, TestRoundEntity.EXEC_FAILED, TestRoundEntity.EXEC_CANCELLED)) {
            if (!other.equals(expectedExecuteStatus)) verify(rounds, never()).finishExecution(anyLong(), eq(other), any());
        }
        clearInvocations(rounds, roundCases, notifications);
    }

    private static TestRoundEntity executing(String runId) {
        TestRoundEntity round = new TestRoundEntity();
        round.setId(5L);
        round.setRoundNo("TR2026120001");
        round.setIntakeId(303L);
        round.setTitle("第一轮");
        round.setRoundType(TestRoundEntity.FUNCTION);
        round.setEnvironmentCode("TEST");
        round.setStatus(TestRoundEntity.OPEN);
        round.setExecuteStatus(TestRoundEntity.EXEC_RUNNING);
        round.setExecuteRunId(runId);
        return round;
    }

    private static AgentRunEntity run(String status, String requestedBy) {
        return new AgentRunEntity("run", "agent-1", "trigger", requestedBy, "{}", "{}", "{}", status, 1, 0, false, null, null,
                null, null, null, 0, null, null, "conversation-1", "message-1", null);
    }

    private static IntakeRecordEntity intake() {
        IntakeRecordEntity intake = new IntakeRecordEntity();
        intake.setId(303L);
        intake.setBusinessLineCode("BL000001");
        intake.setRequirementName("保费分期登录改造");
        return intake;
    }
}
