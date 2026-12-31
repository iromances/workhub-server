package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.IntakeHistoryMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.intake.IntakeWorkItemRelationMapper;
import cn.aslight.workhub.model.intake.DevelopmentAnalysisEntity;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.model.intake.IntakeStageActionRequest;
import cn.aslight.workhub.service.attachment.AttachmentService;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.UUID;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class IntakeAnalysisFlowTest {
    private final IntakeMapper mapper = mock(IntakeMapper.class);
    private final IntakeHistoryMapper histories = mock(IntakeHistoryMapper.class);
    private final IntakeClarificationAnalysisService analysis = mock(IntakeClarificationAnalysisService.class);
    private final IntakeService service = new IntakeService(mapper, histories, mock(IntakeWorkItemRelationMapper.class),
            mock(AttachmentService.class), new IntakeStructuredDataExtractor(), mock(IntakeEnrichmentService.class),
            null, analysis, new ObjectMapper());
    private final IntakeRecordEntity row = new IntakeRecordEntity();
    private final Runnable clarify = mock(Runnable.class);
    private final Runnable develop = mock(Runnable.class);
    private TransactionTemplate transaction;

    @BeforeEach
    void setup() {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID());
        transaction = new TransactionTemplate(new DataSourceTransactionManager(ds));
        row.setId(1L);
        row.setDemandStatus("已收录");
        row.setStructuredDataJson("""
                {"requirementType":"研发需求","requirementName":"合成测试","fields":[],"attachmentSummaries":[]}
                """);
        when(mapper.findById(1L)).thenReturn(row);
        when(mapper.updateDevelopmentAnalysisChoice(eq(1L), anyBoolean())).thenAnswer(call -> {
            row.setAiDevelopmentAnalysisEnabled(call.getArgument(1));
            return 1;
        });
        when(mapper.updateManagementFields(eq(1L), any(), any(), any())).thenAnswer(call -> {
            row.setStructuredDataJson(call.getArgument(1));
            row.setDemandStatus(call.getArgument(3));
            return 1;
        });
        when(analysis.prepareAfterStage(1L, "owner")).thenAnswer(call -> {
            assertEquals("待澄清", row.getDemandStatus());
            row.setAnalysisPhase("CLARIFICATION");
            return clarify;
        });
        when(analysis.prepareDevelopmentAfterStage(1L, "reviewer")).thenAnswer(call -> {
            assertEquals("待评估", row.getDemandStatus());
            row.setAnalysisPhase("DEVELOPMENT");
            return develop;
        });
    }

    private IntakeStageActionRequest start(Boolean first, Boolean second) {
        var request = new IntakeStageActionRequest();
        request.setAction("START_CLARIFICATION");
        request.setAiClarificationEnabled(first);
        request.setAiDevelopmentAnalysisEnabled(second);
        return request;
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false", ","})
    void switchesAreIndependentAndPersistAcrossUsers(Boolean first, Boolean second) {
        row.setAiDevelopmentAnalysisEnabled(true);
        transaction.executeWithoutResult(tx -> {
            var result = service.advanceStage(1L, start(first, second), "owner");
            assertEquals("待澄清", result.demandStatus());
            assertEquals(Boolean.TRUE.equals(second), result.aiDevelopmentAnalysisEnabled());
            assertEquals(Boolean.TRUE.equals(first) ? "CLARIFICATION" : null, result.analysisPhase());
            verifyNoInteractions(clarify, develop);
        });
        verify(mapper).updateDevelopmentAnalysisChoice(1L, Boolean.TRUE.equals(second));
        verify(clarify, times(Boolean.TRUE.equals(first) ? 1 : 0)).run();
        verifyNoInteractions(develop);

        row.setAnalysisPhase(null);
        var confirm = new IntakeStageActionRequest();
        confirm.setAction("CONFIRM_CLARIFICATION");
        confirm.setAiDevelopmentAnalysisEnabled(!Boolean.TRUE.equals(second));
        transaction.executeWithoutResult(tx -> {
            var result = service.advanceStage(1L, confirm, "reviewer");
            assertEquals("待评估", result.demandStatus());
            assertEquals(Boolean.TRUE.equals(second) ? "DEVELOPMENT" : null, result.analysisPhase());
            verifyNoInteractions(develop);
        });
        verify(develop, times(Boolean.TRUE.equals(second) ? 1 : 0)).run();
    }

    @Test
    void lateResultsCannotReviveAnExpiredOrReplacedRunOrOverwriteAHumanDraft() {
        var run = new DevelopmentAnalysisEntity();
        run.setId(11L);
        run.setAnalysisStatus("RUNNING");
        run.setUpdatedAt(LocalDateTime.now().minusMinutes(31));
        when(mapper.lockProcessInfo(1L)).thenReturn(1L);
        Runnable publish = mock(Runnable.class);
        BooleanSupplier write = () -> IntakeAnalysisGuard.transition(
                transaction, mapper, 1L, 11L, "RUNNING", () -> run, ignored -> publish.run());

        assertFalse(write.getAsBoolean());
        run.setUpdatedAt(LocalDateTime.now());
        run.setId(12L);
        assertFalse(write.getAsBoolean());
        run.setId(11L);
        run.setAnalysisStatus("DRAFT");
        assertFalse(write.getAsBoolean());
        verifyNoInteractions(publish);

        run.setAnalysisStatus("RUNNING");
        assertTrue(write.getAsBoolean());
        when(mapper.lockProcessInfo(1L)).thenReturn(null);
        assertFalse(write.getAsBoolean());
        verify(publish, times(1)).run();
    }

    @Test
    void rollbackNeverDispatchesReservedRun() {
        transaction.executeWithoutResult(tx -> {
            service.advanceStage(1L, start(true, true), "owner");
            verify(analysis).prepareAfterStage(1L, "owner");
            tx.setRollbackOnly();
        });
        verifyNoInteractions(clarify, develop);
    }

    @ParameterizedTest
    @ValueSource(strings = {"CLARIFICATION", "DEVELOPMENT"})
    void busyBlocksDirectWritesEvenForAnOperatorAndAllowsReads(String phase) {
        row.setAnalysisPhase(phase);
        assertEquals(phase, service.detail(1L).analysisPhase());
        assertThrows(IllegalArgumentException.class, () -> service.advanceStage(1L, start(true, true), "owner"));
        assertThrows(IllegalArgumentException.class, () -> service.delete(1L, "owner"));
        assertThrows(IllegalArgumentException.class, () -> service.pauseDemand(1L, null, "owner"));
        assertThrows(IllegalArgumentException.class, () -> service.rollbackStage(1L, null, "owner"));
        assertThrows(IllegalArgumentException.class, () -> service.updatePriority(1L, null, "owner"));
        assertThrows(IllegalArgumentException.class, () -> service.deleteAttachment(1L, 5L, "owner"));
        verifyNoInteractions(analysis);
        verify(mapper, never()).markDeleted(any(), any(), any());
        verify(mapper, never()).updateManagementFields(any(), any(), any(), any());
    }
}
