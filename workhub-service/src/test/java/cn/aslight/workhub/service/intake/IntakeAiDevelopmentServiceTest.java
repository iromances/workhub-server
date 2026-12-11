package cn.aslight.workhub.service.intake;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.intake.DevelopmentAnalysisMapper;
import cn.aslight.workhub.dao.intake.IntakeAiDevelopmentMapper;
import cn.aslight.workhub.dao.intake.IntakeHistoryMapper;
import cn.aslight.workhub.dao.intake.IntakeMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.intake.DevelopmentAnalysisEntity;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import cn.aslight.workhub.service.agent.AgentConversationService;
import cn.aslight.workhub.service.agent.AgentDeliveryVerificationService;
import cn.aslight.workhub.service.agent.AgentWorkbenchService;
import cn.aslight.workhub.service.system.SysConfigService;
import org.apache.ibatis.session.Configuration;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.time.LocalDateTime;
import java.util.ArrayDeque;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 需求 AI 开发（REQ-c051a911）：启动 = 建 INTAKE_DEV 会话并写入首条消息；回写依据会话最新轮次与交付核验结果。 */
class IntakeAiDevelopmentServiceTest {
    private final Queue<Runnable> queued = new ArrayDeque<>();
    private final IntakeRecordEntity intake = new IntakeRecordEntity();
    private Connection keepAlive;
    private JdbcTemplate jdbc;
    private TransactionTemplate stageTransaction;
    private IntakeAiDevelopmentService service;
    private AgentWorkbenchService agents;
    private AgentConversationService conversations;
    private AgentDeliveryVerificationService deliveries;
    private AgentMapper agentMapper;
    private IntakeMapper intakes;
    private IntakeHistoryMapper history;
    private final ObjectMapper json = new ObjectMapper();

    @Test void designPreflightRejectsMissingAgentBeforeCreatingAnyExecution() {
        intake.setAiAgentId(null);
        assertTrue(assertThrows(IllegalArgumentException.class, () -> service.validateBeforeDesignConfirmed(277L, "admin")).getMessage().contains("请先选择数字员工"));
        assertTrue(queued.isEmpty());
        verifyNoInteractions(agents, conversations);
    }

    @Test void designPreflightChecksSelectedAgentsScopeWithoutStartingConversation() {
        service.validateBeforeDesignConfirmed(277L, "admin");
        verify(agents).requireAssignable(eq("agent"), any(), eq("admin"));
        verify(conversations, never()).startSystemTurn(any(), any(), any(), any(), any(), any());
        assertTrue(queued.isEmpty());
    }

    @BeforeEach
    void setUp() throws Exception {
        var dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_UPPER=FALSE");
        keepAlive = dataSource.getConnection();
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                CREATE TABLE pm_intake_ai_development (
                    id BIGINT AUTO_INCREMENT PRIMARY KEY, intake_id BIGINT UNIQUE NOT NULL,
                    development_branch VARCHAR(128), agent_id VARCHAR(64), agent_conversation_id VARCHAR(64),
                    request_key VARCHAR(64) NOT NULL, execution_status VARCHAR(32) NOT NULL,
                    execution_message VARCHAR(512), created_by VARCHAR(64), updated_by VARCHAR(64),
                    created_at DATETIME DEFAULT CURRENT_TIMESTAMP, updated_at DATETIME DEFAULT CURRENT_TIMESTAMP
                )
                """);
        jdbc.execute("CREATE TABLE pm_agent_run (id VARCHAR(64) PRIMARY KEY, agent_id VARCHAR(64), conversation_id VARCHAR(64), status VARCHAR(32), created_at DATETIME)");

        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(IntakeAiDevelopmentMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setConfiguration(configuration);
        factory.setDataSource(dataSource);
        var mapper = new SqlSessionTemplate(factory.getObject()).getMapper(IntakeAiDevelopmentMapper.class);
        var manager = new DataSourceTransactionManager(dataSource);
        stageTransaction = new TransactionTemplate(manager);

        intake.setId(277L);
        intake.setDemandStatus(IntakeDemandStatusRules.IN_DEVELOPMENT);
        intake.setRequirementName("还款计划查询");
        intake.setDevelopmentBranchName("feature/repay-plan");
        intake.setAiAgentId("agent");
        intake.setBusinessLineCode("BL000011");
        intakes = mock(IntakeMapper.class);
        history = mock(IntakeHistoryMapper.class);
        when(intakes.findById(277L)).thenReturn(intake);
        var draft = new DevelopmentAnalysisEntity();
        draft.setDraftJson("""
                {"workItems":[{"title":"实现接口","systemTags":["scf-api"]}]}
                """);
        var drafts = mock(DevelopmentAnalysisMapper.class);
        when(drafts.findLatestByIntakeId(277L)).thenReturn(draft);
        agents = mock(AgentWorkbenchService.class);
        conversations = mock(AgentConversationService.class);
        deliveries = mock(AgentDeliveryVerificationService.class);
        agentMapper = mock(AgentMapper.class);
        when(conversations.startSystemTurn(eq("agent"), eq(AgentConversationEntity.INTAKE_DEV), eq("277"), anyString(), anyString(), eq("admin")))
                .thenReturn(new AgentConversationService.SystemTurn("conversation", "user-message", run("conversation", "run", "QUEUED")));
        var businessLines = mock(BusinessLineMapper.class);

        service = new IntakeAiDevelopmentService(intakes, mapper, drafts, history,
                agents, conversations, deliveries, agentMapper, businessLines, mock(SysConfigService.class), json, command -> {
                    try (var connection = dataSource.getConnection();
                         var statement = connection.createStatement();
                         var rows = statement.executeQuery("SELECT execution_status FROM pm_intake_ai_development WHERE intake_id=277")) {
                        assertTrue(rows.next());
                        assertEquals("PENDING", rows.getString(1));
                    } catch (java.sql.SQLException ex) {
                        throw new AssertionError(ex);
                    }
                    queued.add(command);
                }, manager);
    }

    @AfterEach
    void tearDown() throws Exception {
        keepAlive.close();
    }

    @Test
    void designAfterCommitPersistsPendingBeforeSubmitting() {
        insertRecord("FAILED");
        stageTransaction.executeWithoutResult(status -> TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        service.triggerAfterDesignConfirmed(277L, "admin");
                    }
                }));
        queued.remove().run();
        var result = service.detail(277L);
        assertEquals("SUCCEEDED", result.executionStatus());
        assertEquals("conversation", result.agentConversationId());
    }

    @Test
    void existingPendingCanBeRetriedAndDuplicateSubmissionsStartOneTurn() {
        insertRecord("PENDING");
        service.retry(277L, "admin");
        service.retry(277L, "admin");
        queued.remove().run();
        queued.remove().run();

        assertEquals("SUCCEEDED", service.detail(277L).executionStatus());
        verify(conversations, times(1)).startSystemTurn(eq("agent"), eq(AgentConversationEntity.INTAKE_DEV), eq("277"), anyString(), anyString(), eq("admin"));
    }

    @Test
    void startMessageCarriesBranchTasksRepositoriesAndDeliveryInstructions() {
        service.retry(277L, "admin");
        queued.remove().run();

        verify(conversations).startSystemTurn(eq("agent"), eq(AgentConversationEntity.INTAKE_DEV), eq("277"), contains("还款计划查询"),
                argThat(message -> message.contains("feature/repay-plan") && message.contains("实现接口")
                        && message.contains("submit_delivery") && message.contains("scf-api")), eq("admin"));
        verify(agents).requireAssignable(eq("agent"), argThat(scopes -> scopes.size() == 1 && "BL000011".equals(scopes.getFirst().businessLineCode())), eq("admin"));
    }

    @Test
    void turnStartFailureIsReportedAndCanBeRetried() {
        insertRecord("PENDING");
        doThrow(new IllegalArgumentException("数字员工不可用"))
                .when(conversations).startSystemTurn(eq("agent"), anyString(), anyString(), anyString(), anyString(), eq("admin"));

        service.retry(277L, "admin");
        queued.remove().run();

        var result = service.detail(277L);
        assertEquals("FAILED", result.executionStatus());
        assertEquals("数字员工不可用", result.executionMessage());
        assertNull(result.agentConversationId());
        assertEquals("PENDING", service.retry(277L, "admin").executionStatus());
    }

    @Test
    void retryWithoutRecordStartsFirstAiDevelopment() {
        // 设计完成时选择人工开发：无执行记录，开发中手动补发首次 AI 开发
        service.retry(277L, "admin");
        queued.remove().run();

        var result = service.detail(277L);
        assertEquals("SUCCEEDED", result.executionStatus());
        assertEquals("conversation", result.agentConversationId());
        assertEquals("feature/repay-plan", result.developmentBranch());
        verify(conversations, times(1)).startSystemTurn(eq("agent"), anyString(), eq("277"), anyString(), anyString(), eq("admin"));
    }

    @Test
    void retryWithoutRecordRejectsNonDevelopmentIntake() {
        intake.setDemandStatus(IntakeDemandStatusRules.TESTING);
        var error = assertThrows(IllegalArgumentException.class, () -> service.retry(277L, "admin"));
        assertTrue(error.getMessage().contains("仅开发中的需求可以启动 AI 开发"));
        assertEquals(0, jdbc.queryForObject(
                "SELECT COUNT(*) FROM pm_intake_ai_development WHERE intake_id=277", Integer.class));
        verifyNoInteractions(agents, conversations);
    }

    @Test
    void failedRecordIsRetriedInTheSameConversation() {
        insertRecord("FAILED");
        jdbc.update("UPDATE pm_intake_ai_development SET agent_conversation_id='conversation', development_branch='feature/repay-plan' WHERE intake_id=277");
        service.retry(277L, "admin");
        queued.remove().run();

        assertEquals("SUCCEEDED", service.detail(277L).executionStatus());
        verify(conversations).startSystemTurn(eq("agent"), eq(AgentConversationEntity.INTAKE_DEV), eq("277"), anyString(), anyString(), eq("admin"));
    }

    private void insertRecord(String status) {
        jdbc.update("""
                INSERT INTO pm_intake_ai_development (intake_id, request_key, execution_status, created_by)
                VALUES (277, 'intake-dev-277', ?, 'admin')
                """, status);
    }

    @Test
    void completedReplyWithoutDeliveryDeclarationFailsTheIntakeOnce() {
        insertInProgress();
        when(agentMapper.latestRunOfConversation("conversation")).thenReturn(run("conversation", "run", "COMPLETED"));
        when(deliveries.finalDeclarations("run")).thenReturn(Map.of());

        service.watchProgress();
        service.watchProgress();

        var result = service.detail(277L);
        assertEquals("FAILED", result.executionStatus());
        assertTrue(result.executionMessage().contains("没有声明代码交付"));
        verify(history, times(1)).insert(any());
        verify(intakes, never()).updateManagementFields(anyLong(), any(), any(), any());
    }

    @Test
    void completedReplyWithUnverifiedDeliveryFailsTheIntake() {
        insertInProgress();
        when(agentMapper.latestRunOfConversation("conversation")).thenReturn(run("conversation", "run", "COMPLETED"));
        when(deliveries.finalDeclarations("run")).thenReturn(Map.of("group/scf-api", json.readTree("{\"status\":\"MISMATCH\"}")));

        service.watchProgress();

        assertEquals("FAILED", service.detail(277L).executionStatus());
        assertTrue(service.detail(277L).executionMessage().contains("未通过平台核验"));
        verify(intakes, never()).updateManagementFields(anyLong(), any(), any(), any());
    }

    @Test
    void completedReplyWithVerifiedDeliveriesCompletesIntakeAndAdvancesStageOnce() {
        insertInProgress();
        when(agentMapper.latestRunOfConversation("conversation")).thenReturn(run("conversation", "run", "COMPLETED"));
        when(deliveries.finalDeclarations("run")).thenReturn(Map.of("group/scf-api", json.readTree("{\"status\":\"VERIFIED\"}")));

        service.watchProgress();
        service.watchProgress();

        var result = service.detail(277L);
        assertEquals("COMPLETED", result.executionStatus());
        assertTrue(result.executionMessage().contains("1 个仓库经平台核验"));
        verify(intakes, times(1)).updateManagementFields(eq(277L), isNull(), isNull(), eq(IntakeDemandStatusRules.DEVELOPMENT_COMPLETED));
        verifyNoInteractions(agents, conversations);
    }

    @Test
    void cancelledTurnFailsTheIntakeWithoutRewritingOnLaterPolls() {
        insertInProgress();
        when(agentMapper.latestRunOfConversation("conversation")).thenReturn(run("conversation", "run", "CANCELLED"));

        service.watchProgress();
        service.watchProgress();

        assertEquals("FAILED", service.detail(277L).executionStatus());
        assertTrue(service.detail(277L).executionMessage().contains("已停止"));
        verify(history, times(1)).insert(any());
    }

    @Test
    void runningTurnDoesNotChangeTheRecord() {
        insertInProgress();
        when(agentMapper.latestRunOfConversation("conversation")).thenReturn(run("conversation", "run", "RUNNING"));

        service.watchProgress();

        assertEquals("SUCCEEDED", service.detail(277L).executionStatus());
        verifyNoInteractions(history);
    }

    private void insertInProgress() {
        insertRecord("SUCCEEDED");
        jdbc.update("UPDATE pm_intake_ai_development SET agent_conversation_id='conversation', development_branch='feature/repay-plan' WHERE intake_id=277");
        jdbc.update("INSERT INTO pm_agent_run VALUES ('run', 'agent', 'conversation', 'RUNNING', '2026-12-11 01:00:00')");
    }

    private static AgentRunEntity run(String conversationId, String id, String status) {
        var at = LocalDateTime.of(2026, 12, 11, 1, 0);
        return new AgentRunEntity(id, "agent", "system:" + id, "admin", null, null, null, status, 0, 0, false,
                null, null, null, null, null, 0, at, at, conversationId, "message", null);
    }
}
