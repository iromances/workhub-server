package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentReportMapper;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.service.ops.grading.PatrolReportIntake;
import org.apache.ibatis.session.Configuration;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.mybatis.spring.*;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.IllegalTransactionStateException;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import java.sql.Connection;
import java.time.LocalDateTime;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 正式报告存档（REQ-c051a911）：对话内 submit_report 提交后的落库、幂等、回滚与随会话/员工级联删除。 */
class AgentReportServiceTest {
    private Connection connection;
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;
    private AgentReportService service;
    private AgentReportMapper mapper;
    private final PatrolReportIntake grading = mock(PatrolReportIntake.class);
    @BeforeEach void setup() throws Exception {
        var ds=new JdbcDataSource(); ds.setURL("jdbc:h2:mem:"+UUID.randomUUID()+";MODE=MySQL");
        connection=ds.getConnection(); jdbc=new JdbcTemplate(ds);
        ScriptUtils.executeSqlScript(connection,new FileSystemResource("../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261122_150000__agent_structured_reports.sql"));
        // 对话化收口迁移去掉了报告的任务键；这里只建了报告表，直接改到迁移后的形态
        jdbc.execute("DROP INDEX IF EXISTS idx_report_task");
        jdbc.execute("ALTER TABLE pm_agent_report DROP COLUMN task_id");
        // 巡检自动建单迁移（V20261214_110000）给问题行加的「问题引入人」列
        jdbc.execute("ALTER TABLE pm_agent_report_finding ADD COLUMN introducer_json LONGTEXT NULL");
        jdbc.execute("ALTER TABLE pm_agent_report_finding ADD COLUMN risk_json LONGTEXT NULL");
        jdbc.execute("CREATE TABLE pm_agent_run(id VARCHAR(64) PRIMARY KEY,agent_id VARCHAR(64),conversation_id VARCHAR(64))");
        var config=new Configuration(); config.setMapUnderscoreToCamelCase(true); config.addMapper(AgentReportMapper.class);
        var factory=new SqlSessionFactoryBean(); factory.setDataSource(ds);factory.setConfiguration(config);
        mapper=new SqlSessionTemplate(factory.getObject()).getMapper(AgentReportMapper.class);
        var manager=new DataSourceTransactionManager(ds);tx=new TransactionTemplate(manager);
        var advice=new TransactionInterceptor();advice.setTransactionManager(manager);advice.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var target = new AgentReportService(mapper, new ObjectMapper());
        org.springframework.test.util.ReflectionTestUtils.setField(target, "grading", grading);
        var proxy = new ProxyFactory(target);
        proxy.addAdvice(advice);
        service = (AgentReportService) proxy.getProxy();
    }
    @AfterEach void close() throws Exception { connection.close(); }
    private AgentRunEntity run(String id) {
        var now=LocalDateTime.now();
        return new AgentRunEntity(id,"agent","chat:"+id,"user","{}","{}","{}","RUNNING",1,1,false,"owner",now.plusMinutes(1),null,null,null,0,now,now,"conversation","message",null);
    }
    @Test void roundTripFiveTablesAndIdempotentSave() throws Exception {
        var result=AgentReportContractTest.fixture();
        assertEquals(true,tx.execute(s -> service.save(run("r"),result,"raw")));
        assertEquals(false,tx.execute(s -> service.save(run("r"),result,"raw")));
        assertEquals(result.path("report").path("conclusion"),service.read("r").path("conclusion"));
        assertEquals(1,service.count("r"));
        assertEquals(0,service.count("missing"));
        // 预警与工单摄取读取的报告头：含发现与检查项
        var findings=service.findings("r");
        assertEquals(result.path("report").path("findings").size(),findings.path("findings").size());
        assertEquals(result.path("report").path("checks").size(),findings.path("checks").size());
        for(String suffix:new String[]{"","_check","_finding","_evidence","_action"}) assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_report"+suffix,Integer.class));
        var restored=new ObjectMapper().createObjectNode().put("schemaVersion",2).put("type","RESULT");restored.set("report",service.read("r"));
        AgentReportContract.validate(restored);
        assertNull(service.read("missing"));
    }
    @Test void impactReadKeepsOnlyTheSourceFindingAndItsOwnProof() throws Exception {
        var source = AgentReportContractTest.fixture();
        var primary = (ObjectNode) source.at("/report/findings/0");
        primary.put("impact", "截至巡检时，未找到 12 月 20 日账期的对账单。");
        var other = primary.deepCopy().put("key", "findings-2").put("signature", "fixture:two").put("impact", "其他问题");
        ((ArrayNode) source.at("/report/findings")).add(other);
        var proof = (ObjectNode) source.at("/report/evidence/0");
        ((ArrayNode) source.at("/report/evidence")).add(proof.deepCopy().put("key", "evidence-2").put("targetKey", "findings-2"));
        tx.executeWithoutResult(s -> service.save(run("impact"), source, "raw"));
        String reportId = mapper.find("impact").id();

        var context = service.findingsForImpact("impact", reportId, "fixture:one");
        assertFalse(context.has("checks"));
        assertFalse(context.has("conclusion"));
        assertEquals(1, context.path("findings").size());
        assertEquals(1, context.path("evidence").size());
        assertEquals(primary.path("impact"), context.at("/findings/0/impact"));
        assertEquals("findings-1", context.at("/evidence/0/targetKey").asText());
        assertEquals(FindingDecision.Outcome.OPEN, FindingDecision.classify(context, context.at("/findings/0"),
                new AgentScope("BL000005", "TEST"), "fixture:one", null, LocalDateTime.now()).outcome());
        assertNull(service.findingsForImpact("wrong", reportId, "fixture:one"));
        assertNull(service.findingsForImpact("impact", "wrong", "fixture:one"));
        assertNull(service.findingsForImpact("impact", reportId, "missing"));
    }

    @Test void malformedImpactSourceDoesNotMarkTheTicketEditForRollback() throws Exception {
        var source = AgentReportContractTest.fixture();
        tx.executeWithoutResult(s -> service.save(run("bad"), source, "raw"));
        String reportId = mapper.find("bad").id();
        jdbc.update("UPDATE pm_agent_report SET scope_json=? WHERE id=?", "{", reportId);
        tx.executeWithoutResult(status -> {
            assertNull(service.findingsForImpact("bad", reportId, "fixture:one"));
            assertFalse(status.isRollbackOnly());
        });
    }

    @Test void introducerRoundTripsAndStaysAbsentWhenNotGiven() throws Exception {
        // REQ-2c66af44 v2.2：问题项的「问题引入人」结构原样存为 JSON 文本，读出时还原；显式 null 与不填都不带该字段
        var result=AgentReportContractTest.fixture();
        var clue=new ObjectMapper().readTree("""
                {"repository":"scf-order","file":"src/OrderLimit.java","line":88,"commit":"89abcdef0123456789abcdef0123456789abcdef",
                 "committedAt":"2026-11-28T17:42:10+08:00","authorName":"CaiRui","basis":"repository_blame 第 88 行"}
                """);
        ((ObjectNode)result.path("report").path("findings").get(0)).set("introducer",clue);
        tx.executeWithoutResult(s -> service.save(run("r"),result,"raw"));
        assertEquals(clue,service.findings("r").path("findings").get(0).path("introducer"));
        assertEquals(clue,service.read("r").path("findings").get(0).path("introducer"));
        assertFalse(service.read("r").path("findings").get(0).has("introducerJson"));
        var restored=new ObjectMapper().createObjectNode().put("schemaVersion",2).put("type","RESULT");restored.set("report",service.read("r"));
        AgentReportContract.validate(restored);
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_report_finding WHERE introducer_json IS NOT NULL",Integer.class));

        var explicitNull=AgentReportContractTest.fixture();
        ((ObjectNode)explicitNull.path("report").path("findings").get(0)).putNull("introducer");
        tx.executeWithoutResult(s -> service.save(run("null"),explicitNull,"raw"));
        var plain=AgentReportContractTest.fixture();
        tx.executeWithoutResult(s -> service.save(run("none"),plain,"raw"));
        assertFalse(service.findings("null").path("findings").get(0).has("introducer"));
        assertFalse(service.findings("none").path("findings").get(0).has("introducer"));
        assertEquals(1,jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_report_finding WHERE introducer_json IS NOT NULL",Integer.class));
    }
    @Test void v3KeepsRiskAndV2RetainsItsHash() throws Exception {
        var v2 = AgentReportContractTest.fixture();
        var v3 = AgentReportContractTest.v3();
        assertThrows(IllegalArgumentException.class, () -> tx.executeWithoutResult(s -> service.save(run("off"), v3, "raw")));
        assertNull(mapper.find("off"));
        when(grading.usesV3(any())).thenReturn(true);
        tx.executeWithoutResult(s -> service.save(run("v2"), v2, "raw"));
        String original = mapper.find("v2").payloadHash();
        assertEquals(true, tx.execute(s -> service.save(run("v3"), v3, "raw")));
        when(grading.usesV3(any())).thenReturn(false);
        // 暂停后仍可确认已成功的相同请求，不能新写 v3。
        assertEquals(false, tx.execute(s -> service.save(run("v3"), v3, "raw")));
        assertThrows(IllegalArgumentException.class, () -> tx.executeWithoutResult(s -> service.save(run("paused"), v3, "raw")));
        assertEquals(3, mapper.find("v3").schemaVersion());
        assertEquals(3, service.findings("v3").path("schemaVersion").asInt());
        assertEquals(v3.at("/report/findings/0/risk"), service.read("v3").at("/findings/0/risk"));
        assertEquals(v3.at("/report/findings/0/risk"),
                service.findingsForImpact("v3", mapper.find("v3").id(), "fixture:one").at("/findings/0/risk"));
        assertEquals("P3", service.read("v3").at("/actions/0/priority").asText());
        assertEquals(false, tx.execute(s -> service.save(run("v2"), v2, "raw")));
        assertEquals(original, mapper.find("v2").payloadHash());
        assertNull(mapper.listFinding(mapper.find("v2").id()).getFirst().riskJson());
        assertFalse(service.read("v2").at("/findings/0").has("risk"));
    }
    @Test void conflictingPayloadAndMissingTransactionAreRejected() throws Exception {
        var result=AgentReportContractTest.fixture();
        assertThrows(IllegalTransactionStateException.class,()->service.save(run("r"),result,"raw"));
        tx.executeWithoutResult(s -> service.save(run("r"),result,"raw"));
        ((ObjectNode)result.path("report")).put("conclusion","different");
        assertThrows(IllegalStateException.class,()->tx.executeWithoutResult(s -> service.save(run("r"),result,"raw")));
        assertNotEquals("different",service.read("r").path("conclusion").asText());
        // 拒绝非结构化报告
        assertThrows(IllegalArgumentException.class,()->tx.executeWithoutResult(s -> service.save(run("legacy"),new ObjectMapper().createObjectNode().put("type","RESULT").put("summary","旧版"),"raw")));
    }
    @Test void databaseFailureRollsBackAllFiveTables() throws Exception {
        var result=AgentReportContractTest.fixture();
        jdbc.execute("ALTER TABLE pm_agent_report_action ADD CONSTRAINT force_failure CHECK (ordinal < 0)");
        assertThrows(RuntimeException.class,()->tx.executeWithoutResult(s -> service.save(run("r"),result,"raw")));
        for(String suffix:new String[]{"","_check","_finding","_evidence","_action"}) assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_report"+suffix,Integer.class));
    }
    @Test void deletionCleansChildrenForConversationAndAgent() throws Exception {
        var result=AgentReportContractTest.fixture();
        jdbc.update("INSERT INTO pm_agent_run VALUES ('r','agent','conversation')");
        tx.executeWithoutResult(s -> service.save(run("r"),result,"raw"));
        assertEquals(5,(int) tx.execute(s -> service.deleteConversation("conversation")));
        assertNull(service.read("r"));
        for(String suffix:new String[]{"_check","_finding","_evidence","_action"}) assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_report"+suffix,Integer.class));
        tx.executeWithoutResult(s -> service.save(run("r"),result,"raw"));
        assertEquals(5,(int) tx.execute(s -> service.deleteAgent("agent")));
        assertNull(service.read("r"));
        assertEquals(0,jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_report",Integer.class));
    }
}
