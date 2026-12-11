package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentIssueMapper;
import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.agent.AgentReportMapper;
import org.apache.ibatis.session.Configuration;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 工单域（REQ-4d361388 / REQ-c051a911）：轮次结束后从本轮提交的正式报告读取巡检类已核实的发现，按员工与签名聚合；
 * 同一员工内签名唯一，FIXED 后复现自动重开；另覆盖对话内 create_issue 手动建单。用真实迁移与生产 Mapper 验证。
 */
class AgentIssueServiceTest {
    private static final String SCOPE = "{\"objective\":\"巡检\",\"scopes\":[{\"businessLineCode\":\"BL000012\",\"environmentCode\":\"TEST\"}]}";
    private final ObjectMapper json = new ObjectMapper();
    private Connection keepAlive;
    private JdbcTemplate jdbc;
    private TransactionTemplate transaction;
    private AgentMapper mapper;
    private AgentReportService reports;
    private AgentIssueService service;

    @BeforeEach
    void setUp() throws Exception {
        var dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=5000");
        keepAlive = dataSource.getConnection();
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE sys_permission(permission_code VARCHAR(100) PRIMARY KEY,permission_name VARCHAR(100),permission_type VARCHAR(30),parent_code VARCHAR(100),route_path VARCHAR(200),sort_order INT,enabled INT,remark VARCHAR(500))");
        jdbc.execute("CREATE TABLE sys_role(id BIGINT PRIMARY KEY,role_code VARCHAR(100))");
        jdbc.execute("CREATE TABLE sys_role_permission(role_id BIGINT,permission_code VARCHAR(100),UNIQUE(role_id, permission_code))");
        jdbc.update("INSERT INTO sys_role VALUES (1,'SUPER_ADMIN')");
        jdbc.execute("CREATE TABLE dict(id BIGINT AUTO_INCREMENT PRIMARY KEY, dict_type VARCHAR(64), dict_desc VARCHAR(128), enum_code VARCHAR(128), enum_desc VARCHAR(256), parent_code VARCHAR(128), root_code VARCHAR(128), sort_order INT DEFAULT 0, create_time DATETIME DEFAULT CURRENT_TIMESTAMP, create_by VARCHAR(64), modify_time DATETIME, delete_time DATETIME, delete_by VARCHAR(64), is_delete TINYINT DEFAULT 0, version INT DEFAULT 0, remark VARCHAR(512))");
        Path migrations = Path.of("../workhub-bootstrap/src/main/resources/db/schema/mysql");
        for (String script : List.of("V20261104_014200__add_agent_workbench.sql", "V20261114_200000__add_agent_issue.sql",
                "V20261122_150000__agent_structured_reports.sql")) {
            ScriptUtils.executeSqlScript(keepAlive, new FileSystemResource(migrations.resolve(script)));
        }
        AgentConversationSchema.apply(keepAlive);
        AgentChatOnlySchema.upgradeToChatOnly(keepAlive, jdbc);
        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(AgentMapper.class);
        configuration.addMapper(AgentReportMapper.class);
        configuration.addMapper(AgentIssueMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        var sessions = new SqlSessionTemplate(factory.getObject());
        mapper = sessions.getMapper(AgentMapper.class);
        var manager = new DataSourceTransactionManager(dataSource);
        transaction = new TransactionTemplate(manager);
        var interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(manager);
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var reportProxy = new ProxyFactory(new AgentReportService(sessions.getMapper(AgentReportMapper.class), json));
        reportProxy.addAdvice(interceptor);
        reports = (AgentReportService) reportProxy.getProxy();
        var proxy = new ProxyFactory(new AgentIssueService(sessions.getMapper(AgentIssueMapper.class), mapper, json));
        proxy.addAdvice(interceptor);
        service = (AgentIssueService) proxy.getProxy();
        service.setReportMapper(sessions.getMapper(AgentReportMapper.class));
        service.setReports(reports);
    }

    @AfterEach
    void close() throws Exception { keepAlive.close(); }

    @Test
    void ingestReadsVerifiedInspectionFindingsFromTheSubmittedReport() throws Exception {
        String agent = agent();
        var report = report(finding("findings-1", "BUSINESS_MONITOR", "ol-test-monitor-miss", "无监测配置", "P2", "VERIFIED", "OPEN"),
                finding("findings-2", "SYSTEM_ALERT", "scf-prod-xxl-fail", "XXL 任务连续失败", "P0", "VERIFIED", "OPEN"));
        evidenceOf(report, "findings-2", "XXL 调度日志", "5 次失败");
        String run = completedRun(agent, "first", report);

        service.ingest(run);
        service.ingest(run); // 同一轮次重放不得累计两次观测

        var all = service.list(null, null, null, null, agent, null, 50);
        assertEquals(2, all.size());
        var analyzed = all.stream().filter(issue -> "scf-prod-xxl-fail".equals(issue.signature())).findFirst().orElseThrow();
        assertEquals("SYSTEM_ALERT", analyzed.domain());
        assertEquals("P0", analyzed.severity());
        assertEquals("ANALYZED", analyzed.status());
        assertEquals("BL000012", analyzed.businessLineCode());
        assertEquals("TEST", analyzed.environmentCode());
        assertEquals("调度触发即失败", analyzed.analysis().repro());
        assertEquals("数据源配置缺失", analyzed.analysis().rootCause());
        assertEquals("账单未生成", analyzed.analysis().impactVerification());
        assertEquals("补配置并重跑", analyzed.analysis().fixDirection());
        assertEquals(List.of(run), analyzed.evidence().references());
        assertTrue(analyzed.evidence().summary().contains("XXL 调度日志：5 次失败"), analyzed.evidence().summary());
        assertEquals(1, analyzed.occurrenceCount());
        assertEquals(run, analyzed.firstRunId());
        // 报告明细回链工单；同轮次只摄取一次
        assertEquals(2, linkedFindings(run));
        var marker = mapper.findEventByKey(run, "report:issues-ingested");
        assertNotNull(marker);
        assertEquals("REPORT_ISSUES_INGESTED", marker.kind());
        assertEquals(2, json.readTree(marker.payloadJson()).path("ingested").asInt());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_audit WHERE object_type='ISSUE' AND action='CREATE'", Integer.class));
    }

    @Test
    void unverifiedResolvedOrNonMonitoringFindingsAreSkipped() throws Exception {
        String agent = agent();
        var report = report(finding("findings-1", "SYSTEM_ALERT", "unverified", "未核实", "P0", "UNVERIFIED", "OPEN"),
                finding("findings-2", "ACCOUNTING", "resolved", "已解决", "P1", "VERIFIED", "RESOLVED"),
                finding("findings-3", null, "no-domain", "没有巡检域", "P1", "VERIFIED", "OPEN"),
                finding("findings-4", "ACCOUNTING", "", "没有签名", "P1", "VERIFIED", "OPEN"));
        String run = completedRun(agent, "skip", report);
        service.ingest(run);
        assertTrue(service.list(null, null, null, null, agent, null, 50).isEmpty());
        assertEquals(0, linkedFindings(run));
        // 没有可摄取的发现也登记标记：本轮不会再被处理
        assertNotNull(mapper.findEventByKey(run, "report:issues-ingested"));
        // 未完成或不存在的轮次是空操作
        String unfinished = completedRun(agent, "unfinished", report);
        jdbc.update("UPDATE pm_agent_run SET status='FAILED' WHERE id=?", unfinished);
        service.ingest(unfinished);
        service.ingest(UUID.randomUUID().toString());
        assertNull(mapper.findEventByKey(unfinished, "report:issues-ingested"));
    }

    @Test
    void recurringFindingUpdatesObservationAndReopensAfterFixed() throws Exception {
        String agent = agent();
        var finding = finding("findings-1", "SYSTEM_ALERT", "scf-prod-xxl-fail", "XXL 任务连续失败", "P1", "VERIFIED", "OPEN");
        String first = completedRun(agent, "round-1", report(finding));
        service.ingest(first);
        var changed = (ObjectNode) finding.deepCopy();
        changed.put("analysis", "数据源配置被覆盖");
        String second = completedRun(agent, "round-2", report(changed));
        service.ingest(second);
        // 同签名聚合：复发只更新观测并清零未复现轮数，不新建工单
        var recurring = service.list(null, null, null, null, agent, null, 50);
        assertEquals(1, recurring.size());
        assertEquals(2, recurring.getFirst().occurrenceCount());
        assertEquals(0, recurring.getFirst().unseenRounds());
        assertEquals(first, recurring.getFirst().firstRunId());
        assertEquals(second, recurring.getFirst().lastRunId());
        assertEquals("数据源配置被覆盖", recurring.getFirst().analysis().rootCause());
        // 人工确认修复后再次出现：自动重开并计一次重开
        jdbc.update("UPDATE pm_agent_issue SET status='FIXED' WHERE signature='scf-prod-xxl-fail'");
        String third = completedRun(agent, "round-3", report(finding));
        service.ingest(third);
        var reopened = service.list(null, null, null, null, agent, null, 50).getFirst();
        assertEquals("OPEN", reopened.status());
        assertEquals(1, reopened.reopenCount());
        assertEquals(3, reopened.occurrenceCount());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_audit WHERE object_type='ISSUE' AND action='REOPEN'", Integer.class));
        // 另一个员工的同名签名是另一张工单
        String another = agent();
        service.ingest(completedRun(another, "foreign", report(finding)));
        assertEquals(2, service.list(null, null, null, null, null, null, 50).size());
        assertEquals(1, service.list(null, null, null, null, another, null, 50).size());
    }

    @Test
    void completeRoundWithoutTheFindingCountsUnseenRoundsButDoesNotCloseIssues() throws Exception {
        String agent = agent();
        String first = completedRun(agent, "seen", report(finding("findings-1", "ACCOUNTING", "reconcile-miss", "对账缺运行", "P2", "VERIFIED", "OPEN")));
        service.ingest(first);
        // 本轮没有再出现、检查项都有结论且没有未验证事项：未复现轮数 +1，工单仍开放
        service.ingest(completedRun(agent, "clean", report()));
        var issue = service.list(null, null, null, null, agent, null, 50).getFirst();
        assertEquals(1, issue.unseenRounds());
        assertEquals("ANALYZED", issue.status());
        assertEquals(first, issue.lastRunId());
        // 结论不可信的一轮覆盖不完整，不计未复现
        var inconclusive = report();
        inconclusive.put("assessment", "INCONCLUSIVE");
        service.ingest(completedRun(agent, "inconclusive", inconclusive));
        assertEquals(1, service.list(null, null, null, null, agent, null, 50).getFirst().unseenRounds());
    }

    @Test
    void chatIssueIsCreatedOncePerEmployeeAndSignature() throws Exception {
        String agent = agent();
        String run = completedRun(agent, "chat", null);
        var entity = mapper.findRun(run);
        var created = service.createForChatRun(entity, " 登录接口 500 ", "P1", "近 10 分钟出现 12 次 500", null);
        assertTrue(created.created());
        assertEquals("CHAT", created.issue().domain());
        assertEquals("ANALYZED", created.issue().status());
        assertEquals("chat:" + sha256("登录接口 500"), created.issue().signature(), "签名缺省按标题派生，同名工单自然去重");
        assertEquals("BL000012", created.issue().businessLineCode());
        // 同签名再次建单返回既有工单
        var duplicate = service.createForChatRun(entity, "换个标题也一样", "P0", null, created.issue().signature());
        assertFalse(duplicate.created());
        assertEquals(created.issue().id(), duplicate.issue().id());
        assertEquals(1, service.list(null, null, null, null, agent, null, 50).size());
        // 另一个员工的同名工单独立存在
        String another = agent();
        String foreign = completedRun(another, "foreign", null);
        assertTrue(service.createForChatRun(mapper.findRun(foreign), "登录接口 500", "P1", null, null).created());
        assertThrows(IllegalArgumentException.class, () -> service.createForChatRun(entity, "  ", "P1", null, null));
        assertThrows(IllegalArgumentException.class, () -> service.createForChatRun(entity, "标题", "P3", null, null));
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_audit WHERE object_type='ISSUE' AND action='CREATE' AND payload_json LIKE '%\"source\":\"chat\"%'",
                Integer.class));
    }

    private String agent() {
        String agent = UUID.randomUUID().toString();
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        jdbc.update("INSERT INTO pm_agent_definition(id,name,configuration_json,enabled,owner_name,version,created_at,updated_at) VALUES(?,?,?,1,'owner',0,?,?)",
                agent, "巡检助手", "{}", now, now);
        return agent;
    }

    /** 员工的一个会话与一条已完成轮次；report 不为空时作为本轮提交的正式报告存档。 */
    private String completedRun(String agent, String key, ObjectNode report) throws Exception {
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC);
        String conversation = "conv-" + key, user = "u-" + key, assistant = "a-" + key, run = "run-" + key;
        jdbc.update("INSERT INTO pm_agent_conversation(id,agent_id,title,context_version,created_by,version,created_at,updated_at) VALUES (?,?,?,0,'admin',0,?,?)",
                conversation, agent, "巡检 " + key, now, now);
        jdbc.update("INSERT INTO pm_agent_message(id,conversation_id,agent_id,ordinal,role,content,created_by,created_at) VALUES (?,?,?,0,'USER','巡检','admin',?),(?,?,?,1,'ASSISTANT','报告已提交','admin',?)",
                user, conversation, agent, now, assistant, conversation, agent, now);
        jdbc.update("INSERT INTO pm_agent_run(id,agent_id,trigger_key,requested_by,configuration_json,specification_json,provider_binding_json,"
                        + "status,step_count,elapsed_millis,cancel_requested,version,created_at,updated_at,result_text,conversation_id,message_id) "
                        + "VALUES (?,?,?,'admin','{}',?,?,'COMPLETED',2,120,0,0,?,?,'报告已提交',?,?)",
                run, agent, "chat:" + user, SCOPE, "{}", now, now, conversation, assistant);
        if (report != null) {
            var result = AgentReportContractTest.fixture();
            result.set("report", report);
            AgentReportContract.validate(result);
            var entity = mapper.findRun(run);
            Boolean saved = transaction.execute(status -> reports.save(entity, result, "raw"));
            assertTrue(saved);
        }
        return run;
    }

    /** 以契约为蓝本的巡检报告：结论“发现问题”、没有未验证事项、一项通过的检查；每条发现配一条证据，findings 可为空。 */
    private ObjectNode report(ObjectNode... findings) throws Exception {
        var report = (ObjectNode) AgentReportContractTest.fixture().path("report").deepCopy();
        ArrayNode findingArray = json.createArrayNode(), evidenceArray = json.createArrayNode();
        for (var finding : findings) {
            findingArray.add(finding);
            evidenceArray.add(evidence("evidence-" + finding.path("key").asText(), finding.path("key").asText(), "隔离测试", "隔离测试"));
        }
        report.set("findings", findingArray);
        report.set("evidence", evidenceArray);
        report.putArray("actions");
        return report;
    }

    private ObjectNode finding(String key, String domain, String signature, String title, String severity,
                               String verification, String disposition) throws Exception {
        var node = (ObjectNode) AgentReportContractTest.fixture().path("report").path("findings").get(0).deepCopy();
        return node.put("key", key).put("title", title).put("severity", severity).put("verificationStatus", verification)
                .put("disposition", disposition).put("domain", domain).put("signature", signature)
                .put("trigger", "调度触发即失败").put("analysis", "数据源配置缺失").put("impact", "账单未生成").put("recommendation", "补配置并重跑");
    }

    private ObjectNode evidence(String key, String targetKey, String source, String result) throws Exception {
        var node = (ObjectNode) AgentReportContractTest.fixture().path("report").path("evidence").get(0).deepCopy();
        return node.put("key", key).put("targetKey", targetKey).put("source", source).put("result", result);
    }

    /** 把某条发现的证据换成指定的来源与结果。 */
    private void evidenceOf(ObjectNode report, String targetKey, String source, String result) throws Exception {
        for (var item : report.path("evidence")) {
            var node = (ObjectNode) item;
            if (targetKey.equals(node.path("targetKey").asText())) node.put("source", source).put("result", result);
        }
    }

    private int linkedFindings(String run) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_report_finding WHERE issue_id IS NOT NULL AND report_id IN (SELECT id FROM pm_agent_report WHERE run_id=?)",
                Integer.class, run);
    }

    private static String sha256(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }
}
