package cn.aslight.workhub.service.test;

import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.test.TestCaseMapper;
import cn.aslight.workhub.dao.test.TestRoundCaseMapper;
import cn.aslight.workhub.dao.test.TestRoundMapper;
import cn.aslight.workhub.model.attachment.AttachmentResponse;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.test.TestCaseEntity;
import cn.aslight.workhub.model.test.TestRoundCaseEntity;
import cn.aslight.workhub.model.test.TestRoundEntity;
import cn.aslight.workhub.model.test.TestRoundModels;
import cn.aslight.workhub.model.ticket.IterationTicketCreateRequest;
import cn.aslight.workhub.model.ticket.IterationTicketResponse;
import cn.aslight.workhub.service.attachment.AttachmentService;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.ticket.IterationTicketService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** REQ-e28a2785 T-18：一键提缺陷——只有失败或阻塞的用例能提，工单内容跟着需求和用例走，同一条只能提一张。 */
class TestDefectServiceTest {
    private final TestRoundMapper rounds = mock(TestRoundMapper.class);
    private final TestRoundCaseMapper roundCases = mock(TestRoundCaseMapper.class);
    private final TestCaseMapper cases = mock(TestCaseMapper.class);
    private final IntakeMapper intakes = mock(IntakeMapper.class);
    private final AttachmentService attachments = mock(AttachmentService.class);
    private final IterationTicketService tickets = mock(IterationTicketService.class);
    private final PermissionContextService permissions = mock(PermissionContextService.class);
    private final TestDefectService service = new TestDefectService(rounds, roundCases, cases, intakes, attachments, tickets, permissions);

    @Test
    void failedCaseBecomesATestBugTicketThatCarriesTheIntakeAndTheCase() {
        openRound();
        when(roundCases.findById(77L)).thenReturn(row(77L, 11L, TestRoundCaseEntity.FAIL));
        when(cases.findById(11L)).thenReturn(aCase(11L, "TC2026120011", "登录失败", "P0", "saps"));
        when(intakes.findById(303L)).thenReturn(intake());
        when(attachments.listTestRoundEvidence(77L)).thenReturn(List.of());
        IterationTicketResponse first = ticket(900L, "TK-20261225-001");
        when(tickets.createTestDefect(any(), eq(303L), eq(5L), eq(77L), eq("tester"))).thenReturn(first);
        when(roundCases.setTicket(77L, 900L)).thenReturn(1);

        TestRoundModels.DefectResponse defect = service.report(5L, 77L, "tester");

        assertEquals(900L, defect.ticketId());
        assertEquals("TK-20261225-001", defect.ticketNo());
        ArgumentCaptor<IterationTicketCreateRequest> request = ArgumentCaptor.forClass(IterationTicketCreateRequest.class);
        verify(tickets).createTestDefect(request.capture(), eq(303L), eq(5L), eq(77L), eq("tester"));
        IterationTicketCreateRequest created = request.getValue();
        assertEquals("[测试缺陷] 登录失败", created.title());
        assertEquals("P0", created.severity(), "P0 用例的缺陷也是 P0");
        assertEquals("BL000001", created.businessLineCode());
        assertEquals("TEST", created.environmentCode(), "环境跟轮次走");
        assertEquals("dev1", created.devOwner(), "研发负责人是需求的研发负责人");
        assertEquals("tester", created.testOwner(), "测试负责人是点按钮的人");
        assertEquals("saps", created.systemName(), "涉及系统跟用例走");
        assertTrue(created.problemSummary().contains("TR2026120001"));
        assertTrue(created.problemSummary().contains("TC2026120011"));
        assertTrue(created.problemSummary().contains("执行失败"));
        assertTrue(created.evidenceSummary().contains("/demands/test-rounds/5"), "证据指回轮次页");
        assertNull(created.rootCause(), "根因留空，由研发填");
        assertNull(created.repoName(), "仓库和分支由研发决定");
    }

    @Test
    void blockedCaseWithLowerPriorityBecomesAP2TicketAndKeepsTheAgentReason() {
        openRound();
        TestRoundCaseEntity row = row(78L, 12L, TestRoundCaseEntity.BLOCKED);
        row.setAiReason("测试环境的短信通道没开");
        row.setRemark("阻塞");
        when(roundCases.findById(78L)).thenReturn(row);
        when(cases.findById(12L)).thenReturn(aCase(12L, "TC2026120012", "短信验证码登录", "P2", null));
        when(intakes.findById(303L)).thenReturn(intake());
        when(attachments.listTestRoundEvidence(78L)).thenReturn(List.of(mock(AttachmentResponse.class)));
        IterationTicketResponse blocked = ticket(901L, "TK-20261225-002");
        when(tickets.createTestDefect(any(), eq(303L), eq(5L), eq(78L), eq("tester"))).thenReturn(blocked);
        when(roundCases.setTicket(78L, 901L)).thenReturn(1);

        service.report(5L, 78L, "tester");

        ArgumentCaptor<IterationTicketCreateRequest> request = ArgumentCaptor.forClass(IterationTicketCreateRequest.class);
        verify(tickets).createTestDefect(request.capture(), eq(303L), eq(5L), eq(78L), eq("tester"));
        assertEquals("P2", request.getValue().severity(), "P2 及以下统一记 P2");
        assertTrue(request.getValue().problemSummary().contains("被阻塞"));
        assertTrue(request.getValue().evidenceSummary().contains("测试环境的短信通道没开"));
        assertTrue(request.getValue().evidenceSummary().contains("截图证据 1 张"));
        assertNull(request.getValue().systemName());
    }

    @Test
    void onlyFailedOrBlockedCasesWithoutATicketInAnOpenRoundCanReport() {
        openRound();
        when(roundCases.findById(77L)).thenReturn(row(77L, 11L, TestRoundCaseEntity.PASS));
        IllegalArgumentException passed = assertThrows(IllegalArgumentException.class, () -> service.report(5L, 77L, "tester"));
        assertTrue(passed.getMessage().contains("只有失败或阻塞"));

        TestRoundCaseEntity reported = row(77L, 11L, TestRoundCaseEntity.FAIL);
        reported.setTicketId(900L);
        when(roundCases.findById(77L)).thenReturn(reported);
        IllegalArgumentException twice = assertThrows(IllegalArgumentException.class, () -> service.report(5L, 77L, "tester"));
        assertTrue(twice.getMessage().contains("已经提过"));

        when(roundCases.findById(79L)).thenReturn(null);
        assertThrows(IllegalArgumentException.class, () -> service.report(5L, 79L, "tester"));

        when(rounds.findById(6L)).thenReturn(round(TestRoundEntity.CLOSED));
        IllegalArgumentException closed = assertThrows(IllegalArgumentException.class, () -> service.report(6L, 77L, "tester"));
        assertTrue(closed.getMessage().contains("已关闭"));

        verifyNoInteractions(tickets);
    }

    @Test
    void aTicketThatLostTheLinkRaceIsRejectedSoTheTransactionRollsItBack() {
        openRound();
        when(roundCases.findById(77L)).thenReturn(row(77L, 11L, TestRoundCaseEntity.FAIL));
        when(cases.findById(11L)).thenReturn(aCase(11L, "TC2026120011", "登录失败", "P1", "saps"));
        when(intakes.findById(303L)).thenReturn(intake());
        when(attachments.listTestRoundEvidence(77L)).thenReturn(List.of());
        IterationTicketResponse first = ticket(900L, "TK-20261225-001");
        when(tickets.createTestDefect(any(), eq(303L), eq(5L), eq(77L), eq("tester"))).thenReturn(first);
        when(roundCases.setTicket(77L, 900L)).thenReturn(0);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> service.report(5L, 77L, "tester"));

        assertTrue(ex.getMessage().contains("已经提过缺陷"));
    }

    @Test
    void severityFollowsTheCasePriorityExceptP3WhichBecomesP2() {
        assertEquals("P0", TestDefectService.severityOf("P0"));
        assertEquals("P1", TestDefectService.severityOf("P1"));
        assertEquals("P2", TestDefectService.severityOf("P2"));
        assertEquals("P2", TestDefectService.severityOf("P3"));
        assertEquals("P2", TestDefectService.severityOf(null));
    }

    private void openRound() {
        when(rounds.findById(5L)).thenReturn(round(TestRoundEntity.OPEN));
    }

    private static TestRoundEntity round(String status) {
        TestRoundEntity round = new TestRoundEntity();
        round.setId(5L);
        round.setRoundNo("TR2026120001");
        round.setIntakeId(303L);
        round.setTitle("冒烟");
        round.setRoundType(TestRoundEntity.SMOKE);
        round.setEnvironmentCode("TEST");
        round.setStatus(status);
        return round;
    }

    private static TestRoundCaseEntity row(Long id, Long caseId, String result) {
        TestRoundCaseEntity row = new TestRoundCaseEntity();
        row.setId(id);
        row.setRoundId(5L);
        row.setCaseId(caseId);
        row.setIntakeId(303L);
        row.setResult(result);
        return row;
    }

    private static TestCaseEntity aCase(Long id, String caseNo, String title, String priority, String systemName) {
        TestCaseEntity entity = new TestCaseEntity();
        entity.setId(id);
        entity.setCaseNo(caseNo);
        entity.setTitle(title);
        entity.setPriority(priority);
        entity.setSystemName(systemName);
        return entity;
    }

    private static IntakeRecordEntity intake() {
        IntakeRecordEntity intake = new IntakeRecordEntity();
        intake.setId(303L);
        intake.setBusinessLineCode("BL000001");
        intake.setRequirementName("保费分期登录改造");
        intake.setDevelopmentOwnerUserName("dev1");
        return intake;
    }

    private static IterationTicketResponse ticket(Long id, String ticketNo) {
        IterationTicketResponse ticket = mock(IterationTicketResponse.class);
        when(ticket.id()).thenReturn(id);
        when(ticket.ticketNo()).thenReturn(ticketNo);
        return ticket;
    }
}
