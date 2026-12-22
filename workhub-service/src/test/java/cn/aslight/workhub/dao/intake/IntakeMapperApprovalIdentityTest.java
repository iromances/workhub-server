package cn.aslight.workhub.dao.intake;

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
import tools.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * REQ-c90e9b73：审批单同步回填已收录需求用到的四条 SQL，在 H2（MySQL 模式）上跑生产 Mapper 原文。
 * 只建用到的表和列；JSON 函数用测试里的等价实现。
 */
class IntakeMapperApprovalIdentityTest {

    private static final String URL =
            "jdbc:h2:mem:intake_approval_identity_test;MODE=MySQL;VARIABLE_BINARY=TRUE;DB_CLOSE_DELAY=-1";
    private static final String UNRESOLVED = "待核实";
    private static SqlSessionFactory sqlSessionFactory;

    @BeforeAll
    static void setUp() throws Exception {
        try (Connection connection = DriverManager.getConnection(URL); Statement statement = connection.createStatement()) {
            statement.execute("CREATE ALIAS IF NOT EXISTS JSON_VALID FOR 'cn.aslight.workhub.dao.intake.H2MySqlJsonSupport.jsonValid'");
            statement.execute("CREATE ALIAS IF NOT EXISTS JSON_REMOVE FOR 'cn.aslight.workhub.dao.intake.H2MySqlJsonSupport.jsonRemove'");
            statement.execute("CREATE ALIAS IF NOT EXISTS JSON_SET FOR 'cn.aslight.workhub.dao.intake.H2MySqlJsonSupport.jsonSet'");
            statement.execute("""
                    CREATE TABLE pm_intake_record (
                        id BIGINT PRIMARY KEY, source_type VARCHAR(32) NOT NULL, external_message_id VARCHAR(128),
                        raw_content CLOB NOT NULL, structured_data_json CLOB,
                        proposer_name VARCHAR(128), department VARCHAR(128),
                        requirement_name VARCHAR(500), deleted TINYINT DEFAULT 0,
                        created_at DATETIME, updated_at DATETIME)
                    """);
            statement.execute("""
                    CREATE TABLE pm_intake_structured_field (
                      id BIGINT AUTO_INCREMENT PRIMARY KEY,
                      intake_id BIGINT NOT NULL,
                      field_label VARCHAR(128) NOT NULL,
                      field_value TEXT,
                      normalized_key VARCHAR(64),
                      source_type VARCHAR(32) NOT NULL DEFAULT 'STRUCTURED_FIELD',
                      sort_order INT NOT NULL DEFAULT 0,
                      created_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      updated_at DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP,
                      UNIQUE (intake_id, sort_order))
                    """);
            String json = """
                    {"approvalCode":"202612170001","proposerName":"待核实","department":"待核实",
                     "requirementName":"中恒项目融资租赁合同编号修正","businessLine":"旧值",
                     "fields":[{"label":"审批编号","value":"202612170001"},
                               {"label":"提出人","value":"待核实"},
                               {"label":"所在部门","value":"待核实"}]}""";
            // 1 两格都待核实；2 只有部门；3 都解析了；4 已删除；5 别的来源；6 两格都是空值。
            // 企微审批收录的需求这两格不会是空值（最差是待核实），空值不算待核实。
            statement.execute("INSERT INTO pm_intake_record (id, source_type, external_message_id, raw_content, structured_data_json, "
                    + "proposer_name, department, requirement_name, deleted) VALUES "
                    + "(1, '企微审批导入', 'WECOM:demo:1', '原文', '" + json + "', '待核实', '待核实', '需求一', 0), "
                    + "(2, '企微审批导入', 'WECOM:demo:2', 'x', NULL, '张三', '待核实', '需求二', 0), "
                    + "(3, '企微审批导入', 'WECOM:demo:3', 'x', NULL, '张三', '研发部', '需求三', 0), "
                    + "(4, '企微审批导入', 'WECOM:demo:4', 'x', NULL, '待核实', '待核实', '需求四', 1), "
                    + "(5, '需求截图附件录入', NULL, 'x', NULL, '待核实', '待核实', '需求五', 0), "
                    + "(6, '企微审批导入', 'WECOM:demo:6', 'x', NULL, NULL, NULL, '需求六', 0)");
            statement.execute("INSERT INTO pm_intake_structured_field (intake_id, field_label, field_value, sort_order) VALUES "
                    + "(1, '审批编号', '202612170001', 0), (1, '提出人', '待核实', 4), (1, '所在部门', '待核实', 5), "
                    + "(1, '需求描述', '改编号', 6)");
        }
        Configuration configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(IntakeMapper.class);
        configuration.setEnvironment(new Environment("test", new JdbcTransactionFactory(),
                new UnpooledDataSource("org.h2.Driver", URL, "", "")));
        sqlSessionFactory = new SqlSessionFactoryBuilder().build(configuration);
    }

    @AfterAll
    static void tearDown() throws Exception {
        try (Connection connection = DriverManager.getConnection(URL); Statement statement = connection.createStatement()) {
            statement.execute("SHUTDOWN");
        }
    }

    @Test
    void findsImportedIntakesWhoseProposerOrDepartmentIsStillUnresolved() {
        try (SqlSession session = sqlSessionFactory.openSession()) {
            var mapper = session.getMapper(IntakeMapper.class);

            List<Long> ids = new ArrayList<>();
            List<String> externalIds = new ArrayList<>();
            for (IntakeRecordEntity row : mapper.findImportedAwaitingIdentity("企微审批导入", UNRESOLVED, 500)) {
                ids.add(row.getId());
                externalIds.add(row.getExternalMessageId());
            }
            assertEquals(List.of(1L, 2L), ids,
                    "提出人或部门有一个还是待核实就算；已删除的、别的来源的、都解析了的、空值的不算；按 id 升序");
            assertEquals("WECOM:demo:1", externalIds.get(0), "带来源键，对账用它找审批单");
            assertEquals(List.of(1L), idsOf(mapper.findImportedAwaitingIdentity("企微审批导入", UNRESOLVED, 1)), "受数量上限约束");
        }
    }

    @Test
    void backfillStatementsOnlyTouchTheirOwnColumnsAndRows() throws Exception {
        try (SqlSession session = sqlSessionFactory.openSession(true)) {
            var mapper = session.getMapper(IntakeMapper.class);
            assertEquals(1, mapper.updateApprovalIdentity(1L, "张三", "研发部"));
            assertEquals(0, mapper.updateApprovalIdentity(4L, "张三", "研发部"), "已删除的不改");
            assertEquals(1, mapper.updateRawContent(1L, "审批编号：202612170001\n提出人：张三\n所在部门：研发部\n需求描述：改编号\n"));
            assertEquals(1, mapper.updateFieldValueByLabel(1L, "提出人", "张三"));
            assertEquals(1, mapper.updateFieldValueByLabel(1L, "所在部门", "研发部"));
            assertEquals(0, mapper.updateFieldValueByLabel(1L, "没有这个标签", "x"));
            assertEquals(1, mapper.updateStructuredData(1L, """
                    {"approvalCode":"202612170001","proposerName":"张三","department":"研发部",
                     "requirementName":"中恒项目融资租赁合同编号修正","businessLine":"旧值",
                     "fields":[{"label":"审批编号","value":"202612170001"},
                               {"label":"提出人","value":"张三"},
                               {"label":"所在部门","value":"研发部"}]}"""));
        }

        try (Connection connection = DriverManager.getConnection(URL); Statement statement = connection.createStatement()) {
            try (ResultSet rows = statement.executeQuery(
                    "SELECT proposer_name, department, raw_content, requirement_name, structured_data_json FROM pm_intake_record "
                            + "WHERE id = 1")) {
                assertTrue(rows.next());
                assertEquals("张三", rows.getString("proposer_name"));
                assertEquals("研发部", rows.getString("department"));
                assertEquals("审批编号：202612170001\n提出人：张三\n所在部门：研发部\n需求描述：改编号\n", rows.getString("raw_content"));
                assertEquals("需求一", rows.getString("requirement_name"), "别的列不动");
                String json = rows.getString("structured_data_json");
                var payload = new ObjectMapper().readTree(json);
                assertEquals("张三", payload.path("proposerName").asString(), json);
                assertEquals("研发部", payload.path("department").asString(), json);
                assertEquals("张三", payload.path("fields").get(1).path("value").asString(), json);
                assertEquals("中恒项目融资租赁合同编号修正", payload.path("requirementName").asString(), "别的字段不动：" + json);
                // updateStructuredData 存库时会去掉 businessLine；H2 下的 JSON_REMOVE 是空实现，这一点在 MySQL 上才成立，这里不断言。
                assertFalse(rows.next());
            }
            try (ResultSet rows = statement.executeQuery(
                    "SELECT field_label, field_value, sort_order FROM pm_intake_structured_field WHERE intake_id = 1 ORDER BY sort_order")) {
                List<String> actual = new ArrayList<>();
                while (rows.next()) {
                    actual.add(rows.getString("field_label") + "=" + rows.getString("field_value"));
                }
                assertEquals(List.of("审批编号=202612170001", "提出人=张三", "所在部门=研发部", "需求描述=改编号"), actual,
                        "只改这两行的值，行数和顺序不变");
            }
            try (ResultSet rows = statement.executeQuery(
                    "SELECT proposer_name, department FROM pm_intake_record WHERE id = 4")) {
                assertTrue(rows.next());
                assertEquals("待核实", rows.getString("proposer_name"));
            }
        }
    }

    private static List<Long> idsOf(List<IntakeRecordEntity> rows) {
        return rows.stream().map(IntakeRecordEntity::getId).toList();
    }
}
