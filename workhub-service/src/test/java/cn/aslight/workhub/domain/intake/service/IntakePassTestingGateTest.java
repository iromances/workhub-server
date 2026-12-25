package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.IntakeHistoryMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.intake.IntakeStageActionRequest;
import cn.aslight.workhub.service.attachment.AttachmentService;
import cn.aslight.workhub.service.test.TestRoundGateService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * REQ-e28a2785 T-17：需求推进里的「测试通过」要过测试门禁——必填项先校验，然后才问门禁，被拦时不写任何东西；
 * 放行理由从请求带到门禁；没有装配门禁的旧组装和别的阶段动作不受影响。
 */
class IntakePassTestingGateTest {

    @Test
    void aBlockedGateStopsTheStageBeforeAnythingIsWritten() {
        Fixture fixture = gated("测试中");
        doThrow(new IllegalArgumentException("最近一轮 TR2026120001「冒烟」还没结束，先到轮次页关闭它"))
                .when(fixture.gate()).requirePassable(eq(190L), isNull(), eq("tester"));

        IllegalArgumentException blocked = assertThrows(IllegalArgumentException.class,
                () -> fixture.service().advanceStage(190L, passTesting(null), "tester"));

        assertTrue(blocked.getMessage().contains("还没结束"));
        verify(fixture.mapper(), never()).updateFormalFields(any());
        verify(fixture.mapper(), never()).updateManagementFields(any(), any(), any(), any());
        verify(fixture.history(), never()).insert(any());
    }

    @Test
    void theWaiverReasonTravelsFromTheRequestToTheGateAndTheStageMovesOn() {
        Fixture fixture = gated("测试中");

        fixture.service().advanceStage(190L, passTesting(" 这两个是老问题，另行跟进 "), "tester");

        verify(fixture.gate()).requirePassable(190L, " 这两个是老问题，另行跟进 ", "tester");
        verify(fixture.mapper()).updateManagementFields(eq(190L), any(), any(), eq("待验收"));
    }

    @Test
    void missingRequiredFieldsAreReportedBeforeTheGateIsAsked() {
        Fixture fixture = gated("测试中");
        IntakeStageActionRequest incomplete = passTesting("理由");
        incomplete.setScheduledAcceptanceDate("");

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> fixture.service().advanceStage(190L, incomplete, "tester"));

        assertTrue(ex.getMessage().contains("预约验收日期"));
        verifyNoInteractions(fixture.gate());
    }

    @Test
    void otherActionsAndServicesWithoutTheGateAreUnaffected() {
        // 没有装配门禁的旧组装：和放开前一致
        Fixture plain = fixture("测试中");
        plain.service().advanceStage(190L, passTesting("理由"), "tester");
        verify(plain.mapper()).updateManagementFields(eq(190L), any(), any(), eq("待验收"));

        // 别的阶段动作不问门禁
        Fixture acceptance = gated("待验收");
        IntakeStageActionRequest confirm = new IntakeStageActionRequest();
        confirm.setAction("CONFIRM_ACCEPTANCE");
        confirm.setAcceptanceTime("2026/12/26");
        acceptance.service().advanceStage(190L, confirm, "tester");
        verifyNoInteractions(acceptance.gate());
        verify(acceptance.mapper()).updateManagementFields(eq(190L), any(), any(), eq("待上线"));

        // 状态不对的动作在到门禁之前就被拒了
        Fixture wrongState = gated("待验收");
        assertThrows(IllegalArgumentException.class,
                () -> wrongState.service().advanceStage(190L, passTesting("理由"), "tester"));
        verifyNoInteractions(wrongState.gate());
    }

    /** 「测试通过」的必填项都给上：实际测试工时、实际测试完成日期、预约验收日期。 */
    private static IntakeStageActionRequest passTesting(String waiverReason) {
        IntakeStageActionRequest request = new IntakeStageActionRequest();
        request.setAction("PASS_TESTING");
        request.setActualTestingEffort("2h");
        request.setActualTestingCompletedDate("2026/12/25");
        request.setScheduledAcceptanceDate("2026/12/26");
        request.setTestWaiverReason(waiverReason);
        return request;
    }

    private static Fixture gated(String status) {
        Fixture fixture = fixture(status);
        TestRoundGateService gate = mock(TestRoundGateService.class);
        ReflectionTestUtils.setField(fixture.service(), "testRoundGateService", gate);
        return new Fixture(fixture.service(), fixture.mapper(), fixture.history(), gate);
    }

    private static Fixture fixture(String status) {
        IntakeMapper mapper = mock(IntakeMapper.class);
        IntakeHistoryMapper history = mock(IntakeHistoryMapper.class);
        ObjectMapper json = new ObjectMapper();
        IntakeRecordEntity row = new IntakeRecordEntity();
        row.setId(190L);
        row.setDemandStatus(status);
        row.setStructuredDataJson("""
                {"requirementType":"研发需求","fields":[],"attachmentSummaries":[]}
                """);
        when(mapper.findById(190L)).thenReturn(row);
        IntakeService service = new IntakeService(mapper, history, mock(AttachmentService.class),
                new IntakeStructuredDataExtractor(), mock(IntakeEnrichmentService.class),
                mock(CodexCliSqlDraftGenerator.class), json);
        return new Fixture(service, mapper, history, null);
    }

    private record Fixture(IntakeService service, IntakeMapper mapper, IntakeHistoryMapper history, TestRoundGateService gate) { }
}
