package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.intake.*;
import cn.aslight.workhub.dao.project.*;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.intake.*;
import cn.aslight.workhub.service.workitem.WorkItemService;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.*;
import tools.jackson.databind.ObjectMapper;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class IntakeAnalysisTransactionTest {
    @ParameterizedTest @ValueSource(booleans = {false, true})
    void afterCommitCreatesVisibleRecordBeforeDispatch(boolean development) throws Exception { verify(development, false, false, false); }

    @ParameterizedTest @ValueSource(booleans = {false, true})
    void rejectedQueuePersistsFailureInNewTransaction(boolean development) throws Exception { verify(development, true, false, false); }

    @ParameterizedTest
    @CsvSource({"false,false,false", "false,false,true", "false,true,false",
                "true,false,false", "true,false,true", "true,true,false"})
    void stageTransitionAndReservationShareOneCommit(boolean development, boolean rejected, boolean rollback) throws Exception {
        verify(development, rejected, true, rollback);
    }

    @ParameterizedTest
    @ValueSource(strings = {"UNCHANGED", "BUSY", "NEXT_ROUND", "MANUAL_EDIT"})
    void externalSyncCannotOverwriteNewerAnalysisOrEdits(String state) {
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID());
        var intakes = mock(IntakeMapper.class);
        var analyses = mock(DevelopmentAnalysisMapper.class);
        var zentao = mock(ZentaoClient.class);
        var intake = new IntakeRecordEntity();
        intake.setId(1L);
        intake.setStructuredDataJson("{\"requirementName\":\"合成样本\",\"requirementType\":\"研发需求\"}");
        when(intakes.findById(1L)).thenReturn(intake);
        when(intakes.lockProcessInfo(1L)).thenReturn(1L);
        when(intakes.findAnalysisPhase(1L)).thenReturn("BUSY".equals(state) ? "CLARIFICATION" : null);
        var before = new DevelopmentAnalysisEntity();
        before.setId(12L);
        before.setAnalysisStatus("DRAFT");
        before.setDraftJson("""
                {"workItems":[{"title":"支持查看附件","estimatedEffort":"1h","zentaoTaskId":"123"}]}
                """);
        var current = new DevelopmentAnalysisEntity();
        current.setId("NEXT_ROUND".equals(state) ? 13L : 12L);
        current.setAnalysisStatus("DRAFT");
        current.setDraftJson("MANUAL_EDIT".equals(state) ? "{}" : before.getDraftJson());
        when(analyses.findLatestByIntakeId(1L)).thenReturn(before, current);
        when(zentao.resolveTaskMapping(any(), any())).thenAnswer(call -> {
            assertFalse(TransactionSynchronizationManager.isActualTransactionActive());
            return new ZentaoClient.ZentaoMapping(1L, 2L, 3L);
        });
        var service = new DevelopmentAnalysisService(intakes, mock(IntakeHistoryMapper.class), analyses, null, null,
                null, null, null, null, null, null, null, Runnable::run, new ObjectMapper(), zentao,
                new DataSourceTransactionManager(ds));
        var result = service.syncZentaoTasks(1L, "tester");
        assertEquals("UPDATED", result.items().getFirst().action(), result.summary());
        org.mockito.Mockito.verify(zentao).updateDevTask(eq(123L), anyString(), anyString(), isNull(), eq(1.0), eq(3));
        boolean unchanged = "UNCHANGED".equals(state);
        assertEquals(unchanged ? "SYNCED" : "PARTIAL", result.syncStatus());
        org.mockito.Mockito.verify(analyses, times(unchanged ? 1 : 0)).update(any());
    }

    private void verify(boolean development, boolean rejected, boolean stage, boolean rollback) throws Exception {
        var ds = new JdbcDataSource(); ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        var jdbc = new JdbcTemplate(ds); jdbc.execute("CREATE TABLE analysis(id BIGINT PRIMARY KEY,status VARCHAR(20))");
        var manager = new DataSourceTransactionManager(ds);
        var intake = new IntakeRecordEntity(); intake.setId(1L); intake.setDemandStatus(development ? "待评估" : "待澄清");
        intake.setStructuredDataJson("{\"requirementType\":\"研发需求\",\"fields\":[],\"attachmentSummaries\":[]}");
        var intakes = mock(IntakeMapper.class); when(intakes.findById(1L)).thenReturn(intake);
        var dispatchCount = new AtomicInteger();
        Executor executor = task -> {
            dispatchCount.incrementAndGet();
            try (var connection = ds.getConnection(); var statement = connection.createStatement(); var rows = statement.executeQuery("SELECT status FROM analysis WHERE id=1")) {
                assertTrue(rows.next(), "调度前记录必须已对其他连接可见"); assertEquals("PENDING", rows.getString(1));
            } catch (java.sql.SQLException ex) { throw new AssertionError(ex); }
            if (rejected) throw new RejectedExecutionException("fixture");
        };
        Runnable analyze;
        Supplier<Runnable> reserve;
        if (development) {
            var mapper = mock(DevelopmentAnalysisMapper.class); var saved = new AtomicReference<DevelopmentAnalysisEntity>();
            when(mapper.insert(any())).thenAnswer(call -> {
                DevelopmentAnalysisEntity entity = call.getArgument(0); entity.setId(1L); entity.setUpdatedAt(java.time.LocalDateTime.now()); saved.set(entity);
                return jdbc.update("INSERT INTO analysis VALUES(1,'PENDING')");
            });
            when(mapper.findLatestByIntakeId(1L)).thenAnswer(call -> saved.get());
            when(mapper.findById(1L)).thenAnswer(call -> saved.get());
            when(mapper.updateExecutionState(any())).thenAnswer(call -> jdbc.update("UPDATE analysis SET status=?", ((DevelopmentAnalysisEntity)call.getArgument(0)).getAnalysisStatus()));
            var service = new DevelopmentAnalysisService(intakes, mock(IntakeHistoryMapper.class), mapper, mock(ProjectMapper.class),
                    mock(ProjectInvolvedSystemMapper.class), mock(UserMapper.class), mock(GitlabRepositoryService.class), mock(ProjectKnowledgeBaseService.class),
                    mock(CodexCliDevelopmentAnalysisGenerator.class), mock(WorkItemService.class), executor, new ObjectMapper(), manager);
            analyze = () -> service.analyze(1L, "admin");
            reserve = () -> service.prepareAfterStage(1L, "admin");
        } else {
            var mapper = mock(IntakeClarificationAnalysisMapper.class); var saved = new AtomicReference<IntakeClarificationAnalysisEntity>();
            when(mapper.insert(any())).thenAnswer(call -> {
                IntakeClarificationAnalysisEntity entity = call.getArgument(0); entity.setId(1L); entity.setUpdatedAt(java.time.LocalDateTime.now()); saved.set(entity);
                return jdbc.update("INSERT INTO analysis VALUES(1,'PENDING')");
            });
            when(mapper.findLatestByIntakeId(1L)).thenAnswer(call -> saved.get());
            when(mapper.findById(1L)).thenAnswer(call -> saved.get());
            when(mapper.updateExecutionState(any())).thenAnswer(call -> jdbc.update("UPDATE analysis SET status=?", ((IntakeClarificationAnalysisEntity)call.getArgument(0)).getAnalysisStatus()));
            var service = new IntakeClarificationAnalysisService(intakes, mock(IntakeHistoryMapper.class), mapper, mock(ProjectMapper.class),
                    mock(GitlabRepositoryService.class), mock(ProjectKnowledgeBaseService.class), mock(CodexCliClarificationAnalysisGenerator.class),
                    mock(DevelopmentAnalysisService.class), executor, new ObjectMapper(), manager);
            analyze = () -> service.analyze(1L, "admin");
            reserve = () -> service.prepareAfterStage(1L, "admin");
        }
        new TransactionTemplate(manager).executeWithoutResult(tx -> {
            Runnable dispatch = stage ? reserve.get() : analyze;
            if (stage) {
                assertEquals("PENDING", jdbc.queryForObject("SELECT status FROM analysis WHERE id=1", String.class));
                assertEquals(0, dispatchCount.get());
            }
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() {
                    if (rejected) assertThrows(IllegalStateException.class, dispatch::run); else dispatch.run();
                }
            });
            if (rollback) tx.setRollbackOnly();
        });
        assertEquals(rollback ? 0 : 1, dispatchCount.get());
        if (rollback) {
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM analysis", Integer.class));
        } else {
            assertEquals(rejected ? "FAILED" : "PENDING", jdbc.queryForObject("SELECT status FROM analysis WHERE id=1", String.class));
        }
        jdbc.execute("SHUTDOWN");
    }
}
