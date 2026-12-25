package cn.aslight.workhub.service.test;

import cn.aslight.workhub.dao.intake.IntakeHistoryMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.test.TestRoundMapper;
import cn.aslight.workhub.model.intake.IntakeHistoryEntity;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.test.TestRoundEntity;
import cn.aslight.workhub.model.test.TestRoundModels;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** REQ-e28a2785 T-17：「测试通过」门禁——没建轮次不卡、最近一轮没关要拦、P0/P1 测试缺陷要关或填理由放行并留痕。 */
class TestRoundGateServiceTest {
    private final TestRoundMapper rounds = mock(TestRoundMapper.class);
    private final IntakeMapper intakes = mock(IntakeMapper.class);
    private final IntakeHistoryMapper histories = mock(IntakeHistoryMapper.class);
    private final TestRoundGateService service = new TestRoundGateService(rounds, intakes, histories);

    @Test
    void intakeWithoutRoundsIsNotGated() {
        intake();
        when(rounds.findByIntakeId(303L)).thenReturn(List.of());

        TestRoundModels.GateResult gate = service.check(303L);

        assertTrue(gate.allowed());
        assertEquals(0, gate.roundCount());
        assertFalse(gate.waiverAllowed());
        assertFalse(gate.waived());

        service.requirePassable(303L, null, "tester");
        verify(rounds, never()).recordWaiver(anyLong(), anyString(), anyString());
        verifyNoInteractions(histories);
    }

    @Test
    void openLatestRoundBlocksAndCannotBeWaived() {
        intake();
        when(rounds.findByIntakeId(303L)).thenReturn(List.of(round(1L, "TR2026120001", TestRoundEntity.OPEN)));
        when(rounds.findBlockingTickets(303L)).thenReturn(List.of(ticket(9L, "TK-9", "P0", "OPEN")));

        TestRoundModels.GateResult gate = service.check(303L);

        assertFalse(gate.allowed());
        assertTrue(gate.latestRoundOpen());
        assertFalse(gate.waiverAllowed(), "轮次没收口不能靠填理由放行");
        assertEquals(List.of("TK-9"), gate.blockingTickets());
        assertEquals(2, gate.reasons().size());

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> service.requirePassable(303L, "客户急着上线，先放行", "tester"));
        assertTrue(ex.getMessage().contains("还没结束"));
        verify(rounds, never()).recordWaiver(anyLong(), anyString(), anyString());
        verifyNoInteractions(histories);
    }

    @Test
    void blockingTicketsNeedAReasonWhichIsKeptOnTheLatestRoundAndInTheIntakeHistory() {
        intake();
        TestRoundEntity closed = round(2L, "TR2026120002", TestRoundEntity.CLOSED);
        when(rounds.findByIntakeId(303L)).thenReturn(List.of(closed));
        when(rounds.findBlockingTickets(303L)).thenReturn(List.of(ticket(9L, "TK-9", "P0", "OPEN"), ticket(10L, "TK-10", "P1", "FIXED")));

        TestRoundModels.GateResult gate = service.check(303L);
        assertFalse(gate.allowed());
        assertFalse(gate.latestRoundOpen());
        assertTrue(gate.waiverAllowed(), "只被缺陷拦住时可以填理由放行");
        assertFalse(gate.waived());

        IllegalArgumentException tooShort = assertThrows(IllegalArgumentException.class,
                () -> service.requirePassable(303L, " 知道了 ", "tester"));
        assertTrue(tooShort.getMessage().contains("至少 5 个字"));
        assertTrue(tooShort.getMessage().contains("TK-9、TK-10"), "拒绝时带上是哪几张工单");

        when(rounds.findLatest(303L)).thenReturn(closed);
        service.requirePassable(303L, " 这两个是老问题，不在本次范围，另行跟进 ", "tester");

        verify(rounds).recordWaiver(eq(2L), eq("这两个是老问题，不在本次范围，另行跟进"), eq("tester"));
        ArgumentCaptor<IntakeHistoryEntity> history = ArgumentCaptor.forClass(IntakeHistoryEntity.class);
        verify(histories).insert(history.capture());
        assertEquals(303L, history.getValue().getIntakeId());
        assertEquals(TestRoundGateService.HISTORY_TYPE, history.getValue().getActionType());
        assertEquals("tester", history.getValue().getOperatorUserName());
        assertTrue(history.getValue().getDetailText().contains("TK-9、TK-10"));
        assertTrue(history.getValue().getDetailText().contains("另行跟进"));
    }

    @Test
    void closedTicketsDoNotBlockEvenWhenAWaiverWasRecordedBefore() {
        intake();
        TestRoundEntity closed = round(2L, "TR2026120002", TestRoundEntity.CLOSED);
        closed.setWaiverReason("上次的理由");
        when(rounds.findByIntakeId(303L)).thenReturn(List.of(closed));
        when(rounds.findBlockingTickets(303L)).thenReturn(List.of());

        TestRoundModels.GateResult gate = service.check(303L);

        assertTrue(gate.allowed());
        assertTrue(gate.waived());
        assertEquals("上次的理由", gate.waiverReason());
        service.requirePassable(303L, "不需要理由", "tester");
        verify(rounds, never()).recordWaiver(anyLong(), anyString(), anyString());
    }

    @Test
    void missingIntakeIsRejected() {
        when(intakes.findById(303L)).thenReturn(null);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> service.check(303L));

        assertTrue(ex.getMessage().contains("需求不存在"));
    }

    private void intake() {
        when(intakes.findById(303L)).thenReturn(new IntakeRecordEntity());
    }

    private static TestRoundEntity round(Long id, String no, String status) {
        TestRoundEntity round = new TestRoundEntity();
        round.setId(id);
        round.setRoundNo(no);
        round.setIntakeId(303L);
        round.setTitle("第 " + id + " 轮");
        round.setStatus(status);
        return round;
    }

    private static TestRoundModels.TicketRef ticket(Long id, String no, String severity, String status) {
        TestRoundModels.TicketRef ticket = new TestRoundModels.TicketRef();
        ticket.setId(id);
        ticket.setTicketNo(no);
        ticket.setSeverity(severity);
        ticket.setStatus(status);
        return ticket;
    }
}
