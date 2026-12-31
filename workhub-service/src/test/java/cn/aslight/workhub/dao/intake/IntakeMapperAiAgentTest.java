package cn.aslight.workhub.dao.intake;

import cn.aslight.workhub.model.intake.IntakeListQuery;
import cn.aslight.workhub.model.intake.IntakeRecordEntity;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 真实 SQL 级验证：findById 必须把 ai_agent_id（及 development_standard）映射进实体，
 * updateAiAgent 可往返更新。防再次出现"列清单漏列导致字段永远为 null"的回归。
 */
class IntakeMapperAiAgentTest {

    private static final String URL = "jdbc:h2:mem:intake_ai_agent_test;MODE=MySQL;VARIABLE_BINARY=TRUE;DB_CLOSE_DELAY=-1";
    private static SqlSessionFactory sqlSessionFactory;

    @BeforeAll
    static void setUp() throws Exception {
        try (Connection connection = DriverManager.getConnection(URL); Statement statement = connection.createStatement()) {
            statement.execute("CREATE ALIAS IF NOT EXISTS JSON_EXTRACT FOR 'cn.aslight.workhub.dao.intake.H2MySqlJsonSupport.jsonExtract'");
            statement.execute("CREATE ALIAS IF NOT EXISTS JSON_UNQUOTE FOR 'cn.aslight.workhub.dao.intake.H2MySqlJsonSupport.jsonUnquote'");
            statement.execute("CREATE TABLE pm_intake_todo (intake_id BIGINT, todo_status VARCHAR(32))");
            statement.execute("CREATE ALIAS IF NOT EXISTS JSON_VALID FOR 'cn.aslight.workhub.dao.intake.H2MySqlJsonSupport.jsonValid'");
            statement.execute("CREATE ALIAS IF NOT EXISTS JSON_REMOVE FOR 'cn.aslight.workhub.dao.intake.H2MySqlJsonSupport.jsonRemove'");
            statement.execute("CREATE ALIAS IF NOT EXISTS JSON_SET FOR 'cn.aslight.workhub.dao.intake.H2MySqlJsonSupport.jsonSet'");
            statement.execute("""
                    CREATE TABLE pm_intake_record (
                        id BIGINT AUTO_INCREMENT PRIMARY KEY, source_type VARCHAR(64), source_channel VARCHAR(64),
                        external_message_id VARCHAR(128), sender_name VARCHAR(128), received_at TIMESTAMP,
                        raw_content CLOB, wecom_attachment_notices_json CLOB,
                        development_owner_user_name VARCHAR(64), applicant_user_name VARCHAR(64),
                        test_owner_user_name VARCHAR(64), development_standard VARCHAR(32),
                        ai_agent_id VARCHAR(64), structured_data_json CLOB, ai_draft_json CLOB,
                        intake_status VARCHAR(32), demand_status VARCHAR(32), pause_previous_demand_status VARCHAR(32),
                        pause_reason VARCHAR(500), pause_date DATE, enrichment_status VARCHAR(32),
                        enrichment_error_summary VARCHAR(1000), enrichment_updated_at TIMESTAMP,
                        converted_work_item_id BIGINT, approval_code VARCHAR(64), approval_title VARCHAR(255),
                        approval_status VARCHAR(32), proposer_name VARCHAR(128), submitted_at DATETIME,
                        requirement_type VARCHAR(32), requirement_name VARCHAR(500), requirement_summary CLOB,
                        requirement_digest VARCHAR(500), department VARCHAR(128), business_line_code VARCHAR(32),
                        project_hint VARCHAR(255), development_branch_name VARCHAR(255), zentao_url VARCHAR(500),
                        remark CLOB, planned_due_date DATE, planned_development_start_date DATE,
                        planned_testing_start_date DATE, planned_release_date DATE, development_started_date DATE,
                        testing_started_date DATE, actual_completed_date DATE, scheduled_acceptance_date DATE,
                        actual_testing_completed_date DATE, acceptance_date DATETIME, released_date DATE,
                        closed_date DATETIME, close_reason VARCHAR(1000), estimated_effort VARCHAR(32),
                        process_estimated_effort VARCHAR(32), actual_effort VARCHAR(32), actual_testing_effort VARCHAR(32),
                        priority VARCHAR(16), urgency VARCHAR(16), deleted INT DEFAULT 0,
                        deleted_at DATETIME, deleted_by VARCHAR(64), created_at DATETIME, updated_at DATETIME
                    )
                    """);
            org.springframework.jdbc.datasource.init.ScriptUtils.executeSqlScript(connection,
                    new org.springframework.core.io.FileSystemResource("../workhub-bootstrap/src/main/resources/db/schema/mysql/"
                            + "V20261230_090000__intake_development_analysis_opt_in.sql"));
            statement.execute("CREATE TABLE pm_intake_development_analysis (id BIGINT PRIMARY KEY, intake_id BIGINT, business_line_code VARCHAR(32), draft_json CLOB, analysis_status VARCHAR(32), updated_at TIMESTAMP)");
            statement.execute("CREATE TABLE pm_intake_clarification_analysis (id BIGINT PRIMARY KEY, intake_id BIGINT, analysis_status VARCHAR(32), updated_at TIMESTAMP)");
            statement.execute("CREATE TABLE pm_business_line (business_line_code VARCHAR(32), business_line_name VARCHAR(128))");
            statement.execute("""
                    INSERT INTO pm_intake_record (id, source_type, source_channel, sender_name, raw_content,
                        development_owner_user_name, development_standard, ai_agent_id, intake_status, demand_status, deleted)
                    VALUES (277, '需求截图附件录入', '需求录入', 'admin', '需求内容',
                        'shihao', 'SDD', 'agent-dev-1', '待整理', '开发中', 0)
                    """);
        }
        Configuration configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(IntakeMapper.class);
        Environment environment = new Environment("test", new JdbcTransactionFactory(),
                new UnpooledDataSource("org.h2.Driver", URL, "", ""));
        configuration.setEnvironment(environment);
        sqlSessionFactory = new SqlSessionFactoryBuilder().build(configuration);
    }

    @AfterAll
    static void tearDown() throws Exception {
        try (Connection connection = DriverManager.getConnection(URL); Statement statement = connection.createStatement()) {
            statement.execute("SHUTDOWN");
        }
    }

    @Test
    void optInPersistsAndOnlyTheLatestLiveRunBlocksEdits() throws Exception {
        try (SqlSession session = sqlSessionFactory.openSession();
             Statement sql = session.getConnection().createStatement()) {
            IntakeMapper mapper = session.getMapper(IntakeMapper.class);
            assertEquals(false, mapper.findById(277L).getAiDevelopmentAnalysisEnabled());
            assertEquals(1, mapper.updateDevelopmentAnalysisChoice(277L, true));
            assertEquals(true, mapper.findById(277L).getAiDevelopmentAnalysisEnabled());
            assertNull(mapper.findAnalysisPhase(277L));
            sql.execute("INSERT INTO pm_intake_clarification_analysis VALUES (1,277,'PENDING',CURRENT_TIMESTAMP)");
            session.clearCache();
            assertEquals("CLARIFICATION", mapper.findById(277L).getAnalysisPhase());
            assertEquals("CLARIFICATION", mapper.findAnalysisPhase(277L));
            var query = new IntakeListQuery(null, null, null, null, null, null, null, null, null, 0, 10);
            var pending = mapper.findPage(query).getFirst();
            assertEquals("CLARIFICATION", pending.getAnalysisPhase());
            assertEquals(true, pending.getAiDevelopmentAnalysisEnabled());
            sql.execute("INSERT INTO pm_intake_clarification_analysis VALUES (2,277,'DRAFT',CURRENT_TIMESTAMP)");
            sql.execute("INSERT INTO pm_intake_development_analysis (id,intake_id,analysis_status,updated_at) "
                    + "VALUES (3,277,'RUNNING',CURRENT_TIMESTAMP)");
            session.clearCache();
            assertEquals("DEVELOPMENT", mapper.findById(277L).getAnalysisPhase());
            assertEquals("DEVELOPMENT", mapper.findAnalysisPhase(277L));
            assertEquals("DEVELOPMENT", mapper.findPage(query).getFirst().getAnalysisPhase());
            sql.execute("UPDATE pm_intake_development_analysis SET updated_at = TIMESTAMPADD(MINUTE,-31,CURRENT_TIMESTAMP)");
            session.clearCache();
            assertNull(mapper.findAnalysisPhase(277L));
            assertNull(mapper.findById(277L).getAnalysisPhase());
            assertNull(mapper.findPage(query).getFirst().getAnalysisPhase());
            sql.execute("UPDATE pm_intake_development_analysis SET analysis_status='FAILED',updated_at=CURRENT_TIMESTAMP");
            session.clearCache();
            assertNull(mapper.findAnalysisPhase(277L));
            session.rollback(true);
        }
    }

    @Test
    void competingWritesObserveTheCommittedReservation() throws Exception {
        try (SqlSession first = sqlSessionFactory.openSession();
             Statement sql = first.getConnection().createStatement();
             var pool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var mapper = first.getMapper(IntakeMapper.class);
            assertEquals(277L, mapper.lockProcessInfo(277L));
            sql.execute("INSERT INTO pm_intake_clarification_analysis VALUES (4,277,'RUNNING',CURRENT_TIMESTAMP)");
            var waiting = new java.util.concurrent.CountDownLatch(1);
            var contender = pool.submit(() -> {
                try (SqlSession next = sqlSessionFactory.openSession()) {
                    var other = next.getMapper(IntakeMapper.class);
                    waiting.countDown();
                    other.lockProcessInfo(277L);
                    return other.findById(277L).getAnalysisPhase();
                }
            });
            org.junit.jupiter.api.Assertions.assertTrue(waiting.await(3, java.util.concurrent.TimeUnit.SECONDS));
            first.commit(true);
            assertEquals("CLARIFICATION", contender.get(3, java.util.concurrent.TimeUnit.SECONDS));
            sql.execute("DELETE FROM pm_intake_clarification_analysis WHERE id=4");
            first.commit(true);
        }
    }

    @Test
    void findByIdMapsAiAgentIdAndDevelopmentStandard() {
        try (SqlSession session = sqlSessionFactory.openSession()) {
            var entity = session.getMapper(IntakeMapper.class).findById(277L);
            assertEquals("agent-dev-1", entity.getAiAgentId(), "findById 列清单必须包含 ai_agent_id 并映射到实体");
            assertEquals("SDD", entity.getDevelopmentStandard(), "findById 列清单必须包含 development_standard");
        }
    }

    @Test
    void approvalNoticesSurviveInsertAndEnrichmentWithoutChangingExistingRows() {
        try (SqlSession session = sqlSessionFactory.openSession()) {
            IntakeMapper mapper = session.getMapper(IntakeMapper.class);
            assertNull(mapper.findById(277L).getWecomAttachmentNoticesJson());
            String notices = """
                    [{"position":2,"fileName":"数据.zip","note":"企微限制，文件过大"}]
                    """;
            var row = new IntakeRecordEntity();
            row.setSourceType("企微审批导入");
            row.setExternalMessageId("WECOM:demo:202612170001");
            row.setRawContent("需求正文");
            row.setDeleted(false);
            row.setWecomAttachmentNoticesJson(notices);
            assertEquals(1, mapper.insert(row));
            assertEquals(notices, mapper.findById(row.getId()).getWecomAttachmentNoticesJson());
            assertEquals(1, mapper.updateStructuredDataAndEnrichment(row.getId(), "{}", "已收录", "SUCCEEDED",
                    null, LocalDateTime.now()));
            assertEquals(notices, mapper.findById(row.getId()).getWecomAttachmentNoticesJson());
            assertEquals(notices, mapper.findByExternalMessageId(row.getExternalMessageId()).getWecomAttachmentNoticesJson());
        }
    }

    @Test
    void updateAiAgentRoundTrips() {
        try (SqlSession session = sqlSessionFactory.openSession()) {
            IntakeMapper mapper = session.getMapper(IntakeMapper.class);
            assertEquals(1, mapper.updateAiAgent(277L, "agent-dev-2"));
            assertEquals("agent-dev-2", mapper.findById(277L).getAiAgentId());
            assertEquals(1, mapper.updateAiAgent(277L, null));
            assertNull(mapper.findById(277L).getAiAgentId());
            assertEquals(1, mapper.updateAiAgent(277L, "agent-dev-1"));
            session.commit();
        }
    }
}
