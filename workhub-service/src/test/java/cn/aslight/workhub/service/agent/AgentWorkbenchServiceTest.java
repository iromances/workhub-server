package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.agent.AgentMonitorRunMapper;
import cn.aslight.workhub.dao.agent.AgentReportMapper;
import cn.aslight.workhub.dao.ai.AiProviderConfigMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.dao.system.DictMapper;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.ai.AiProviderConfigService;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.system.DictService;
import org.apache.ibatis.session.Configuration;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.sql.Connection;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 用真实迁移、生产 Mapper 和 Spring 事务验证员工配置、员工定时、轮次入队与领取/失联恢复的一致性（REQ-c051a911）；
 * 定时派发见 {@link AgentScheduleDispatcherTest}，结束钩子见 {@link AgentTurnHooksTest}；不连接业务数据库或调用 AI。
 */
class AgentWorkbenchServiceTest {
    private static final List<String> OWNER_GRANTS = List.of("agent:view", "agent:manage", "agent:task:view", "agent:task:operate");
    private final ObjectMapper json = new ObjectMapper();
    private final MutableClock clock = new MutableClock(Instant.parse("2026-11-03T18:00:00Z"));
    private final AgentScope testScope = new AgentScope("BL000012", "TEST");
    private Connection keepAlive;
    private JdbcTemplate jdbc;
    private TransactionTemplate transaction;
    private AgentMapper mapper;
    private AgentMonitorRunMapper monitorRuns;
    /** 真实的字典服务（H2 里的 dict 表），岗位校验的用例按需装到工作台服务上。 */
    private DictService dicts;
    private AgentWorkbenchService service;
    private AgentReportService reports;
    private AgentConversationService conversations;
    private final Map<Long, List<String>> grants = new ConcurrentHashMap<>();
    private AgentRunStore store;
    /** store 的事务代理所包的目标对象：代理上的字段赋值到不了目标，改并发上限这类字段要用它。 */
    private AgentRunStore storeTarget;
    private AgentCliProcessProbe processes;
    private AiProviderConfigService providers;

    @BeforeEach
    void setUp() throws Exception {
        var dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=5000");
        keepAlive = dataSource.getConnection();
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE sys_permission(permission_code VARCHAR(100) PRIMARY KEY,permission_name VARCHAR(100),permission_type VARCHAR(30),parent_code VARCHAR(100),route_path VARCHAR(200),sort_order INT,enabled INT,remark VARCHAR(500))");
        jdbc.execute("CREATE TABLE sys_role(id BIGINT PRIMARY KEY,role_code VARCHAR(100))");
        jdbc.execute("CREATE TABLE sys_role_permission(role_id BIGINT,permission_code VARCHAR(100),UNIQUE(role_id,permission_code))");
        jdbc.update("INSERT INTO sys_role VALUES (1,'SUPER_ADMIN')");
        jdbc.execute("CREATE TABLE dict(id BIGINT AUTO_INCREMENT PRIMARY KEY, dict_type VARCHAR(64), dict_desc VARCHAR(128), enum_code VARCHAR(128), enum_desc VARCHAR(256), parent_code VARCHAR(128), root_code VARCHAR(128), sort_order INT DEFAULT 0, create_time DATETIME DEFAULT CURRENT_TIMESTAMP, create_by VARCHAR(64), modify_time DATETIME, delete_time DATETIME, delete_by VARCHAR(64), is_delete TINYINT DEFAULT 0, version INT DEFAULT 0, remark VARCHAR(512))");
        Path migrations = Path.of("../workhub-bootstrap/src/main/resources/db/schema/mysql");
        ScriptUtils.executeSqlScript(keepAlive, new FileSystemResource(migrations.resolve("V20261104_014200__add_agent_workbench.sql")));
        ScriptUtils.executeSqlScript(keepAlive, new FileSystemResource(migrations.resolve("V20261114_200000__add_agent_issue.sql")));
        ScriptUtils.executeSqlScript(keepAlive, new FileSystemResource(migrations.resolve("V20261122_150000__agent_structured_reports.sql")));
        AgentConversationSchema.apply(keepAlive);
        AgentChatOnlySchema.upgradeToChatOnly(keepAlive, jdbc);
        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(AgentMapper.class);
        configuration.addMapper(AgentReportMapper.class);
        configuration.addMapper(AgentMonitorRunMapper.class);
        configuration.addMapper(DictMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        var sessions = new SqlSessionTemplate(factory.getObject());
        mapper = sessions.getMapper(AgentMapper.class);
        monitorRuns = sessions.getMapper(AgentMonitorRunMapper.class);
        dicts = new DictService(sessions.getMapper(DictMapper.class));

        var permissions = mock(PermissionContextService.class);
        when(permissions.requireActiveUser(anyString())).thenAnswer(invocation -> {
            String name = invocation.getArgument(0);
            var user = new SysUserEntity();
            // owner=管理员；other=普通用户（人人可创建口径，无 manage）；viewer=只读
            user.setId(switch (name) { case "owner" -> 1L; case "viewer" -> 3L; default -> 2L; });
            user.setUserName(name);
            return user;
        });
        grants.put(1L, OWNER_GRANTS);
        grants.put(2L, List.of("agent:view", "agent:task:view", "agent:task:operate"));
        grants.put(3L, List.of("agent:view", "agent:task:view"));
        when(permissions.permissionCodes(anyLong())).thenAnswer(invocation -> grants.get(invocation.getArgument(0)));
        var lines = mock(BusinessLineMapper.class);
        var line = new BusinessLineEntity();
        line.setBusinessLineCode("BL000012");
        line.setEnabled(true);
        line.setSupportedEnvironments("TEST,PROD");
        when(lines.findByCode("BL000012")).thenReturn(line);
        var access = new AgentAccessService(permissions, lines, mapper, json);
        providers = mock(AiProviderConfigService.class);
        var provider = new AiProviderConfigEntity();
        provider.setId(1L);
        provider.setEnabled(true);
        provider.setChannelType("API");
        provider.setDefaultModel("configured-model");
        when(providers.requireExisting(1L)).thenReturn(provider);
        when(providers.getEnabledById(1L)).thenReturn(provider);
        var manager = new DataSourceTransactionManager(dataSource);
        transaction = new TransactionTemplate(manager);
        var interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(manager);
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var workbenchProxy = new ProxyFactory(new AgentWorkbenchService(mapper, access, providers, json, clock));
        workbenchProxy.addAdvice(interceptor);
        service = (AgentWorkbenchService) workbenchProxy.getProxy();
        var reportProxy = new ProxyFactory(new AgentReportService(sessions.getMapper(AgentReportMapper.class), json));
        reportProxy.addAdvice(interceptor);
        reports = (AgentReportService) reportProxy.getProxy();
        service.setReports(reports);
        service.setMonitorRuns(monitorRuns);
        var conversationProxy = new ProxyFactory(new AgentConversationService(mapper, access, service, reports, monitorRuns, json, clock));
        conversationProxy.addAdvice(interceptor);
        conversations = (AgentConversationService) conversationProxy.getProxy();
        processes = mock(AgentCliProcessProbe.class);
        when(processes.observe(any(), any(), any())).thenReturn("REMOTE_HOST");
        storeTarget = new AgentRunStore(mapper, json, access, new AgentToolData(json), providers, processes, clock);
        var storeProxy = new ProxyFactory(storeTarget);
        storeProxy.addAdvice(interceptor);
        store = (AgentRunStore) storeProxy.getProxy();
    }

    @AfterEach
    void close() throws Exception {
        keepAlive.close();
    }

    // ---- 员工配置 ----

    @Test
    void staleConfigUpdateCannotOverwriteNewerVersion() {
        var agent = enabledAgent();
        service.update(agent.id(), new AgentSaveRequest(agent.version(), config("已更新", "second-model")), "owner");
        assertThrows(IllegalStateException.class, () -> service.update(agent.id(), new AgentSaveRequest(agent.version(), config("旧页面", "first-model")), "owner"));
        assertEquals("已更新", service.detail(agent.id(), "owner").configuration().name());
    }

    @Test
    void descriptionRoundTripsWithoutLegacyInstructionKeys() {
        // REQ-e9ff9caf：职责改为描述，不再含 instructions；REQ-33693caf：岗位可选，未设置时 position 读回为 null
        var created = service.create(new AgentSaveRequest(null,
                new AgentConfiguration("描述员工", "叉车业务线的运维数字员工，负责巡检并输出报告", 1L, "model", List.of(), null)), "owner");
        assertEquals("叉车业务线的运维数字员工，负责巡检并输出报告", created.configuration().description());
        assertNull(created.configuration().position());
        String stored = jdbc.queryForObject("SELECT configuration_json FROM pm_agent_definition WHERE id = ?", String.class, created.id());
        assertTrue(stored.contains("\"description\""), stored);
        assertFalse(stored.contains("\"instructions\""), stored);
    }

    /** REQ-33693caf：岗位可选；填了则原样保存并在修改其他字段后保留，空白归一化为未设置。 */
    @Test
    void positionIsOptionalAndRoundTrips() {
        service.setDicts(dicts);
        jdbc.update("INSERT INTO dict(dict_type, dict_desc, enum_code, enum_desc, sort_order) VALUES ('agentPosition', '数字员工岗位', 'OPS', '运维', 60)");
        var created = service.create(new AgentSaveRequest(null,
                new AgentConfiguration("运维员工", "负责巡检", 1L, "model", List.of(), " OPS ")), "owner");
        assertEquals("OPS", created.configuration().position());
        String stored = jdbc.queryForObject("SELECT configuration_json FROM pm_agent_definition WHERE id = ?", String.class, created.id());
        assertTrue(stored.contains("\"position\":\"OPS\""), stored);

        var current = service.detail(created.id(), "owner");
        service.update(created.id(), new AgentSaveRequest(current.version(),
                new AgentConfiguration("运维员工", "负责巡检与升级", 1L, "model", List.of(), "OPS")), "owner");
        assertEquals("OPS", service.detail(created.id(), "owner").configuration().position());

        var blank = service.create(new AgentSaveRequest(null,
                new AgentConfiguration("无岗位员工", "负责巡检", 1L, "model", List.of(), "  ")), "owner");
        assertNull(blank.configuration().position());
        // 旧页面不带岗位键的请求照常保存
        var legacy = service.create(new AgentSaveRequest(null,
                new AgentConfiguration("旧页面员工", "负责巡检", 1L, "model", List.of(), null)), "owner");
        assertNull(legacy.configuration().position());
    }

    /** REQ-33693caf：填了字典里没有（或已删除）的岗位编码时拒绝保存，未填岗位不查字典。 */
    @Test
    void unknownPositionIsRejectedAndBlankPositionSkipsTheDictionary() {
        service.setDicts(dicts);
        jdbc.update("INSERT INTO dict(dict_type, dict_desc, enum_code, enum_desc, sort_order, is_delete) VALUES ('agentPosition', '数字员工岗位', 'OPS', '运维', 60, 1)");
        var rejected = assertThrows(IllegalArgumentException.class, () -> service.create(new AgentSaveRequest(null,
                new AgentConfiguration("岗位不存在", "负责巡检", 1L, "model", List.of(), "OPS")), "owner"));
        assertEquals("岗位不存在或已停用，请重新选择", rejected.getMessage());
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_definition WHERE name = '岗位不存在'", Integer.class));

        // 未装配字典（裁剪组装）时，不带岗位的配置照常保存；带了岗位则明确报错而不是跳过校验
        service.setDicts(null);
        var noPosition = service.create(new AgentSaveRequest(null,
                new AgentConfiguration("无岗位员工", "负责巡检", 1L, "model", List.of(), null)), "owner");
        assertNull(noPosition.configuration().position());
        assertThrows(IllegalStateException.class, () -> service.create(new AgentSaveRequest(null,
                new AgentConfiguration("带岗位", "负责巡检", 1L, "model", List.of(), "OPS")), "owner"));
    }

    /**
     * REQ-09dc7a9d、REQ-33693caf：行动上限、预警配置与并行轮次已从数字员工的配置里删除；
     * 存量 JSON 与旧页面请求里的旧键被忽略，未指定推理强度时保留继承语义。
     */
    @Test
    void configurationCarryingTheRemovedKeysStillLoadsAndSaves() {
        String legacy = """
                {"expectedVersion":null,"alertWebhook":"https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=old","configuration":{"name":"老员工","description":"按职责回答",
                 "providerConfigId":1,"model":"first-model","scopes":[],
                 "maxSteps":40,"maxRunSeconds":900,"maxConcurrentRuns":1,"alertLevel":"P1","alertChannels":["INBOX","WECOM"]}}
                """;
        var request = json.readValue(legacy, AgentSaveRequest.class);
        assertEquals("老员工", request.configuration().name());
        assertEquals(List.of(), request.configuration().scopes());
        var saved = service.create(request, "owner");
        assertEquals("老员工", saved.configuration().name());
        // 落库与回读的配置都不再带这些键
        String stored = jdbc.queryForObject("SELECT configuration_json FROM pm_agent_definition WHERE id = ?", String.class, saved.id());
        for (String key : List.of("maxSteps", "maxRunSeconds", "maxConcurrentRuns", "alertLevel", "alertChannels", "alertWebhook")) {
            assertFalse(stored.contains("\"" + key + "\""), stored);
        }
        assertEquals(List.of("name", "description", "providerConfigId", "model", "scopes", "position", "reasoningLevel"), keysOf(stored));
        assertNull(saved.configuration().reasoningLevel());
        // 迁移执行前入队的轮次快照仍带旧键：新代码照常读取
        var snapshot = json.readValue("""
                {"name":"老员工","description":"按职责回答","providerConfigId":1,"model":"first-model","scopes":[],
                 "maxSteps":7,"maxRunSeconds":60,"maxConcurrentRuns":1,"alertLevel":"P1","alertChannels":["WECOM"]}
                """, AgentConfiguration.class);
        assertEquals("老员工", snapshot.name());
        assertEquals("first-model", snapshot.model());
        assertNull(snapshot.reasoningLevel());
        assertNull(snapshot.position());
        assertTrue(snapshot.allowsScope(testScope), "空业务线表示不限");
    }

    /** REQ-33693caf：数字员工没有预警机器人地址；旧页面多带的 alertWebhook 被忽略，保存审计的 UPDATE 条目记员工名称。 */
    @Test
    void alertWebhookIsNoLongerPartOfTheEmployee() {
        String legacy = """
                {"expectedVersion":null,"alertWebhook":"https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=agent-token",
                 "configuration":{"name":"巡检","description":"按职责回答","providerConfigId":1,"model":"first-model","scopes":[]}}
                """;
        var created = service.create(json.readValue(legacy, AgentSaveRequest.class), "owner");
        assertEquals("巡检", created.configuration().name());
        assertNull(created.configuration().position());
        var updated = service.update(created.id(), new AgentSaveRequest(created.version(), config("巡检", "second-model")), "owner");
        assertEquals("second-model", updated.configuration().model());
        assertEquals(List.of("name"), keysOf(jdbc.queryForObject(
                "SELECT payload_json FROM pm_agent_audit WHERE object_type='AGENT' AND object_id=? AND action='UPDATE'", String.class, created.id())));
    }

    private List<String> keysOf(String payload) {
        return json.readTree(payload).properties().stream().map(Map.Entry::getKey).toList();
    }

    /** REQ-09dc7a9d：步数与耗时只是执行记录，超过原上限（200 步、14400 秒）后照常发起调用与使用工具。 */
    @Test
    void stepsAndElapsedTimeAreRecordsNotLimits() {
        var agent = enabledAgent();
        var run = send(agent, "巡检", "长任务", "k1").run();
        var claim = store.claim();
        store.heartbeat(claim.id(), claim.ownerToken(), 86_400_000L);
        jdbc.update("UPDATE pm_agent_run SET step_count = 200 WHERE id = ?", run.id());
        assertDoesNotThrow(() -> store.requireActive(claim.id(), claim.ownerToken()));
        assertDoesNotThrow(() -> store.toolContext(run.id()));
        assertDoesNotThrow(() -> store.lockActiveContext(run.id(), claim.ownerToken()));
        store.beginModel(claim.id(), claim.ownerToken(), Map.of("providerConfigId", 1));
        assertEquals("step:201", json.readTree(store.get(run.id()).externalHandle()).path("key").asText());
        store.endModel(claim.id(), claim.ownerToken(), 201, Map.of("succeeded", true));
        store.beginNative(claim.id(), claim.ownerToken(), "cli:1", "HOST");
        assertEquals("cli:1", json.readTree(store.get(run.id()).externalHandle()).path("key").asText());
        assertEquals(202, store.get(run.id()).stepCount());
        assertEquals(86_400_000L, store.get(run.id()).elapsedMillis());
    }

    @Test
    void disableCancelsQueuedTurnButKeepsInFlightOwnershipUntilExecutorStops() {
        var agent = enabledAgent();
        var queued = send(agent, "排队", "排队中的问题", "q").run();
        var running = send(agent, "执行", "执行中的问题", "r").run();
        jdbc.update("UPDATE pm_agent_run SET status='RUNNING',owner_token='worker-1',tool_token='tool-1',external_handle=? WHERE id=?",
                json.writeValueAsString(Map.of("kind", "CLI", "key", "cli:1", "host", "HOST")), running.id());
        var disabled = service.setEnabled(agent.id(), agent.version(), false, "owner");
        assertFalse(disabled.enabled());
        var cancelled = mapper.findRun(queued.id());
        assertEquals("CANCELLED", cancelled.status());
        assertTrue(cancelled.cancelRequested());
        var inFlight = mapper.findRun(running.id());
        assertEquals("CANCELLING", inFlight.status());
        assertEquals("worker-1", inFlight.ownerToken());
        assertEquals("tool-1", inFlight.toolToken());
        assertNotNull(inFlight.externalHandle());
        assertThrows(IllegalArgumentException.class, () -> send(agent, "新的", "停用后发送", "x"));
    }

    @Test
    void agentDeletionRequiresDisabledAgentPausedSchedulesAndFinishedTurns() {
        var agent = enabledAgent();
        service.updateSchedule(agent.id(), new AgentScheduleRequest(0L, "CRON", "0 */5 * * * *", "Asia/Shanghai", "RUN_ONCE", true), "巡检", "owner", "owner");
        var run = send(agent, "巡检", "执行中的问题", "r").run();
        jdbc.update("UPDATE pm_agent_run SET status='RUNNING',owner_token='worker-1' WHERE id=?", run.id());
        var enabledBlock = assertThrows(IllegalArgumentException.class, () -> service.deleteAgent(agent.id(), agent.version(), "owner"));
        assertTrue(enabledBlock.getMessage().contains("停用"));
        var disabled = service.setEnabled(agent.id(), agent.version(), false, "owner");
        var scheduleBlock = assertThrows(IllegalArgumentException.class, () -> service.deleteAgent(agent.id(), disabled.version(), "owner"));
        assertTrue(scheduleBlock.getMessage().contains("暂停"));
        long scheduleVersion = service.schedule(agent.id(), "owner").version();
        service.setScheduleEnabled(agent.id(), new AgentScheduleUpdateRequest(scheduleVersion, false), "owner");
        var unfinished = assertThrows(IllegalArgumentException.class, () -> service.deleteAgent(agent.id(), disabled.version(), "owner"));
        assertTrue(unfinished.getMessage().contains("未结束"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_definition", Integer.class));
        jdbc.update("UPDATE pm_agent_run SET status='CANCELLED',owner_token=NULL WHERE id=?", run.id());
        service.deleteAgent(agent.id(), disabled.version(), "owner");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_definition", Integer.class));
    }

    @Test
    void agentDeletionCascadesConversationsTurnsReportsIssuesAndMonitorLinksWithAudit() throws Exception {
        var agent = enabledAgent();
        var run = send(agent, "巡检", "出一份巡检报告", "k1").run();
        var claim = store.claim();
        var result = AgentReportContractTest.fixture();
        transaction.executeWithoutResult(status -> reports.save(store.get(run.id()), result, "raw"));
        store.finishChat(claim.id(), claim.ownerToken(), "报告已提交", null, null, null);
        monitorRuns.insert(run.id(), 7L, 99L);
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_report", Integer.class));
        var disabled = service.setEnabled(agent.id(), agent.version(), false, "owner");
        service.deleteAgent(agent.id(), disabled.version(), "owner");
        assertNull(mapper.findAgent(agent.id()));
        for (String table : List.of("pm_agent_conversation", "pm_agent_message", "pm_agent_run", "pm_agent_event", "pm_agent_report",
                "pm_agent_report_check", "pm_agent_report_finding", "pm_agent_report_evidence", "pm_agent_report_action",
                "pm_agent_monitor_run", "pm_agent_deliverable"))
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class), table);
        String payload = jdbc.queryForObject("SELECT payload_json FROM pm_agent_audit WHERE object_type='AGENT' AND action='DELETE' AND object_id=?",
                String.class, agent.id());
        var audit = json.readTree(payload);
        assertEquals(1, audit.path("deletedConversations").asInt());
        assertEquals(2, audit.path("deletedMessages").asInt());
        assertEquals(1, audit.path("deletedRuns").asInt());
        assertEquals(0, service.list("owner", 1, 20).total());
    }

    @Test
    void agentDeletionRequiresOwnershipAndCurrentVersion() {
        var agent = enabledAgent();
        var disabled = service.setEnabled(agent.id(), agent.version(), false, "owner");
        service.update(agent.id(), new AgentSaveRequest(disabled.version(), config("已改名", "second-model")), "owner");
        assertThrows(IllegalStateException.class, () -> service.deleteAgent(agent.id(), disabled.version(), "owner"));
        assertThrows(AccessDeniedException.class, () -> service.deleteAgent(agent.id(), service.detail(agent.id(), "owner").version(), "other"));
        assertEquals(1, service.list("owner", 1, 20).total());
    }

    @Test
    void intakePreflightChecksAssignmentAccessScopeAndAvailabilityWithoutCreatingTurns() {
        var agent = enabledAgent();
        var scopes = List.of(new AgentScope("BL000012", "TEST"));
        assertDoesNotThrow(() -> service.requireAssignable(agent.id(), scopes, "owner"));
        // 非归属人且无 agent:manage、只读用户、没有对话权限都不能选用
        assertThrows(AccessDeniedException.class, () -> service.requireAssignable(agent.id(), scopes, "other"));
        assertThrows(AccessDeniedException.class, () -> service.requireAssignable(agent.id(), scopes, "viewer"));
        assertThrows(IllegalArgumentException.class, () -> service.requireAssignable(agent.id(), List.of(new AgentScope("BL000012", "PROD")), "owner"));
        grants.put(1L, List.of("agent:view", "agent:manage"));
        assertThrows(AccessDeniedException.class, () -> service.requireAssignable(agent.id(), scopes, "owner"));
        grants.put(1L, OWNER_GRANTS);
        service.setEnabled(agent.id(), agent.version(), false, "owner");
        assertThrows(IllegalArgumentException.class, () -> service.requireAssignable(agent.id(), scopes, "owner"));
        assertEquals(0, mapper.countRunsByAgent(agent.id()));
    }

    // ---- 员工定时 ----

    @Test
    void schedulePauseAndResumeUseTheirOwnVersionAndNeedACycle() {
        var agent = enabledAgent();
        // 没有周期时不能启用：定时在对话里由数字员工设置
        assertThrows(IllegalArgumentException.class, () -> service.setScheduleEnabled(agent.id(), new AgentScheduleUpdateRequest(0L, true), "owner"));
        var view = service.updateSchedule(agent.id(), new AgentScheduleRequest(0L, "CRON", "0 30 6 * * *", "Asia/Shanghai", "SKIP", true),
                "  汇总前一日异常  ", "owner", "owner");
        assertEquals("0 30 6 * * *", view.cronExpression());
        assertEquals("Asia/Shanghai", view.zoneId());
        assertEquals("SKIP", view.misfirePolicy());
        assertTrue(view.enabled());
        assertEquals("汇总前一日异常", view.instruction());
        // 下次执行时间按北京时间 06:30 换算为 UTC 存库
        assertEquals(LocalDateTime.parse("2026-11-03T22:30:00"), view.nextRunAt());
        assertEquals(1, view.version());
        assertNull(view.lastScheduledAt());
        var paused = service.setScheduleEnabled(agent.id(), new AgentScheduleUpdateRequest(view.version(), false), "owner");
        assertFalse(paused.enabled());
        assertNull(paused.nextRunAt());
        assertEquals("汇总前一日异常", paused.instruction());
        assertEquals("0 30 6 * * *", paused.cronExpression());
        // 定时单独计版本，不影响员工配置版本；页面拿旧版本操作会被拒
        assertEquals(agent.version(), service.detail(agent.id(), "owner").version());
        assertThrows(IllegalStateException.class, () -> service.setScheduleEnabled(agent.id(), new AgentScheduleUpdateRequest(view.version(), true), "owner"));
        assertThrows(AccessDeniedException.class, () -> service.setScheduleEnabled(agent.id(), new AgentScheduleUpdateRequest(paused.version(), true), "viewer"));
        var resumed = service.setScheduleEnabled(agent.id(), new AgentScheduleUpdateRequest(paused.version(), true), "owner");
        assertTrue(resumed.enabled());
        assertEquals(LocalDateTime.parse("2026-11-03T22:30:00"), resumed.nextRunAt());
        assertEquals(paused.version() + 1, resumed.version());
        assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_audit WHERE object_type='AGENT' AND action='SCHEDULE'", Integer.class));
    }

    @Test
    void scheduleWritesRequireTheOperatePermissionAndValidInput() {
        var agent = enabledAgent();
        var daily = new AgentScheduleRequest(0L, "CRON", "0 0 9 * * *", "UTC", "RUN_ONCE", true);
        // 操作人须是员工归属人或 agent:manage，且持 agent:task:operate
        assertThrows(AccessDeniedException.class, () -> service.updateSchedule(agent.id(), daily, "巡检", "other", "other"));
        assertThrows(AccessDeniedException.class, () -> service.updateSchedule(agent.id(), daily, "巡检", "owner", "viewer"));
        assertThrows(IllegalArgumentException.class, () -> service.updateSchedule(agent.id(),
                new AgentScheduleRequest(0L, "CRON", "every day", "UTC", "RUN_ONCE", true), "巡检", "owner", "owner"));
        assertThrows(IllegalArgumentException.class, () -> service.updateSchedule(agent.id(),
                new AgentScheduleRequest(0L, "CRON", "0 0 9 * * *", "UTC", "SOMETIMES", true), "巡检", "owner", "owner"));
        assertThrows(IllegalArgumentException.class, () -> service.updateSchedule(agent.id(), daily, "x".repeat(12001), "owner", "owner"));
        assertThrows(IllegalStateException.class, () -> service.updateSchedule(agent.id(),
                new AgentScheduleRequest(9L, "CRON", "0 0 9 * * *", "UTC", "RUN_ONCE", true), "巡检", "owner", "owner"));
        assertEquals("MANUAL", mapper.findAgent(agent.id()).scheduleMode());
        // 定时轮次以员工归属人为发起人：归属人没有对话权限时不能启用，但可以暂停
        var plain = enabledAgent("other");
        grants.put(2L, List.of("agent:view", "agent:task:view"));
        assertThrows(AccessDeniedException.class, () -> service.updateSchedule(plain.id(),
                new AgentScheduleRequest(0L, "CRON", "0 0 9 * * *", "UTC", "RUN_ONCE", true), "巡检", "owner", "owner"));
        grants.put(2L, List.of("agent:view", "agent:task:view", "agent:task:operate"));
        var enabled = service.updateSchedule(plain.id(), new AgentScheduleRequest(0L, "CRON", "0 0 9 * * *", "UTC", "RUN_ONCE", true), "巡检", "owner", "owner");
        grants.put(2L, List.of("agent:view", "agent:task:view"));
        assertFalse(service.setScheduleEnabled(plain.id(), new AgentScheduleUpdateRequest(enabled.version(), false), "owner").enabled());
    }

    // ---- 轮次入队 ----

    @Test
    void selectingModelAndLevelPersistsTheResolvedBindingAndAppliesToApiRuns() {
        var provider = providers.requireExisting(1L);
        provider.setDefaultReasoningLevel("high");
        var catalog = mock(AiProviderConfigMapper.class);
        when(catalog.findAll()).thenReturn(List.of(provider));
        service.setConfigurationModels(new AgentConfigurationModelService(
                mock(AgentAccessService.class), mapper, catalog, mock(AgentOptionsService.class), json));
        var request = json.readValue("""
                {"configuration":{"name":"小吴","description":"整理汇总","providerConfigId":null,
                 "model":"configured-model","reasoningLevel":"high","scopes":[]}}
                """, AgentSaveRequest.class);
        var created = service.create(request, "owner");
        assertEquals(1L, created.configuration().providerConfigId());
        assertEquals("configured-model", created.configuration().model());
        assertEquals("high", created.configuration().reasoningLevel());
        var invalid = request.configuration().withModel(null, "configured-model", "max");
        assertThrows(IllegalArgumentException.class, () -> service.update(created.id(),
                new AgentSaveRequest(created.version(), invalid), "owner"));
        // 旧客户端只修改描述时，未回传的新字段仍须保留。接入默认值后来发生变化也不能改变员工选择。
        provider.setDefaultReasoningLevel("low");
        var changed = service.update(created.id(), new AgentSaveRequest(created.version(),
                new AgentConfiguration("小吴", "更新描述", 1L, "configured-model", List.of(), null)), "owner");
        assertEquals("high", changed.configuration().reasoningLevel());
        verify(catalog, times(2)).findAll();
        var enabled = service.setEnabled(created.id(), changed.version(), true, "owner");
        var turn = send(enabled, "模型验证", "汇总", "api-default");
        var detail = service.runDetail(enabled.id(), turn.run().id(), "owner");
        assertEquals("high", detail.spec().reasoningLevel());
        assertEquals("high", detail.configuration().reasoningLevel());
    }

    @Test
    void changedSelectionRequiresAccessAndCurrentVersionAndConversationStillOverridesIt() {
        var employee = enabledAgent();
        var provider = providers.requireExisting(1L);
        provider.setChannelType("CLI");
        provider.setCliType("ZCODE");
        provider.setDefaultReasoningLevel("low");
        var models = mock(AgentConfigurationModelService.class);
        service.setConfigurationModels(models);
        when(models.resolve("glm-5.4", "max", employee.configuration()))
                .thenReturn(new AgentConfigurationModelService.Selection(1L, "vendor/glm-5.4", "max"));
        var selection = employee.configuration().withModel(null, "glm-5.4", "max");
        var request = new AgentSaveRequest(employee.version(), selection);
        assertThrows(AccessDeniedException.class, () -> service.update(employee.id(), request, "other"));
        assertThrows(IllegalStateException.class, () -> service.update(employee.id(),
                new AgentSaveRequest(employee.version() - 1, selection), "owner"));
        verifyNoInteractions(models);
        var saved = service.update(employee.id(), request, "owner");
        assertEquals("vendor/glm-5.4", saved.configuration().model());
        assertEquals("max", saved.configuration().reasoningLevel());
        var first = send(saved, "普通会话", "整理", "one");
        var conversation = conversations.create(saved.id(), new AgentConversationCreateRequest("临时设置", null, "high"), "owner");
        var second = conversations.send(saved.id(), conversation.id(), new AgentMessageSendRequest("整理", "two"), "owner");
        assertEquals("max", service.runDetail(saved.id(), first.run().id(), "owner").spec().reasoningLevel());
        assertEquals("high", service.runDetail(saved.id(), second.run().id(), "owner").spec().reasoningLevel());
        assertEquals("max", service.detail(saved.id(), "owner").configuration().reasoningLevel());
    }

    @Test
    void enqueuedTurnKeepsConfigurationProviderAndScopeSnapshotWhenAgentChanges() {
        var agent = enabledAgent();
        var conversation = conversations.create(agent.id(), new AgentConversationCreateRequest("今日巡检"), "owner");
        var turn = conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest("整理我提供的资料", "k1"), "owner");
        var run = mapper.findRun(turn.run().id());
        assertEquals("QUEUED", run.status());
        assertEquals(conversation.id(), run.conversationId());
        assertEquals("chat:" + turn.userMessage().id(), run.triggerKey());
        assertNull(run.toolToken(), "工具令牌在领取时才签发");
        service.update(agent.id(), new AgentSaveRequest(agent.version(), config("新的职责", "second-model")), "owner");
        var stored = service.runDetail(agent.id(), run.id(), "owner");
        assertEquals("first-model", stored.configuration().model());
        assertEquals("整理我提供的资料", stored.spec().objective());
        assertEquals(List.of(testScope), stored.spec().scopes());
        assertEquals(1, stored.events().size());
        assertEquals("QUEUED", service.runDetail(agent.id(), run.id(), "owner").run().status());
        assertThrows(IllegalArgumentException.class, () -> service.runDetail("another-agent", run.id(), "owner"));
        assertThrows(AccessDeniedException.class, () -> service.runDetail(agent.id(), run.id(), "other"));
    }

    @Test
    void duplicateConcurrentSendsWithTheSameRequestKeyCreateOneTurn() throws Exception {
        var agent = enabledAgent();
        var conversation = conversations.create(agent.id(), new AgentConversationCreateRequest("并发重发"), "owner");
        try (var pool = Executors.newFixedThreadPool(6)) {
            List<Future<AgentConversationTurnResponse>> futures = new ArrayList<>();
            for (int i = 0; i < 12; i++)
                futures.add(pool.submit(() -> conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest("同一消息", "same"), "owner")));
            Set<String> ids = new HashSet<>();
            for (var future : futures) ids.add(future.get(10, TimeUnit.SECONDS).run().id());
            assertEquals(1, ids.size());
        }
        assertEquals(1, mapper.countRunsByAgent(agent.id()));
        assertEquals(2, mapper.countMessages(conversation.id()));
        assertThrows(IllegalArgumentException.class, () -> conversations.send(agent.id(), conversation.id(),
                new AgentMessageSendRequest("另一条消息", "same"), "owner"));
    }

    @Test
    void cancelIsIdempotentForFinishedTurnsAndProtectsVersionAndOwnership() {
        var agent = enabledAgent();
        var run = send(agent, "巡检", "停止我", "k1").run();
        assertThrows(AccessDeniedException.class, () -> service.cancel(agent.id(), run.id(), run.version(), "viewer"));
        assertThrows(AccessDeniedException.class, () -> service.cancel(agent.id(), run.id(), run.version(), "other"));
        assertThrows(IllegalStateException.class, () -> service.cancel(agent.id(), run.id(), run.version() + 1, "owner"));
        var cancelled = service.cancel(agent.id(), run.id(), run.version(), "owner");
        assertEquals("CANCELLED", cancelled.status());
        assertTrue(cancelled.cancelRequested());
        assertEquals("CANCELLED", service.cancel(agent.id(), run.id(), run.version(), "owner").status());
        assertThrows(IllegalArgumentException.class, () -> service.cancel("another-agent", run.id(), run.version(), "owner"));
    }

    // ---- 领取、令牌与失联恢复 ----

    @Test
    void concurrentWorkersClaimEveryTurnExactlyOnceAndMemoryTurnsOfOneEmployeeStaySerial() throws Exception {
        var agent = enabledAgent();
        for (int i = 0; i < 40; i++) {
            var another = enabledAgent();
            send(another, "并发领取", "问题 " + i, "k" + i);
        }
        try (var pool = Executors.newFixedThreadPool(6)) {
            List<Future<AgentRunEntity>> claims = new ArrayList<>();
            for (int i = 0; i < 48; i++) claims.add(pool.submit(() -> store.claim()));
            Set<String> ids = new HashSet<>();
            for (var future : claims) {
                var claim = future.get(10, TimeUnit.SECONDS);
                if (claim != null) assertTrue(ids.add(claim.id()), "同一个轮次不能被重复领取");
            }
            assertEquals(40, ids.size());
        }
        assertNull(store.claim());
        // 归属人自己的两个会话都带记忆：带记忆的轮次之间串行，且先入队先执行
        var first = send(agent, "会话一", "第一个问题", "a1").run();
        clock.advance(1);
        var second = send(agent, "会话二", "第二个问题", "b1").run();
        var claim = store.claim();
        assertEquals(first.id(), claim.id());
        assertNull(store.claim());
        store.finishChat(claim.id(), claim.ownerToken(), "第一个问题已答复", null, null, null);
        var next = store.claim();
        assertEquals(second.id(), next.id());
        assertNotEquals(claim.ownerToken(), next.ownerToken());
        store.finishChat(next.id(), next.ownerToken(), "第二个问题已答复", null, null, null);
        assertNull(store.claim());
    }

    /**
     * REQ-d3447596：同一员工最多同时执行 5 个轮次。其他使用者在平台数字员工上的会话不带记忆，可以并行；
     * 第 6 个排队，空出位置后按入队顺序补上。
     */
    @Test
    void upToFiveTurnsOfOneEmployeeRunTogetherAndTheRestQueue() {
        var platform = enabledPlatformEmployee();
        var queued = new ArrayList<String>();
        for (int i = 0; i < 6; i++) {
            var conversation = conversations.create(platform.id(), new AgentConversationCreateRequest("会话" + i), "other");
            clock.advance(1);
            queued.add(conversations.send(platform.id(), conversation.id(), new AgentMessageSendRequest("问题" + i, "parallel" + i), "other").run().id());
        }
        var claimed = new ArrayList<AgentRunEntity>();
        for (int i = 0; i < 5; i++) claimed.add(store.claim());
        assertEquals(queued.subList(0, 5), claimed.stream().map(AgentRunEntity::id).toList(), "先入队的 5 个并行执行");
        assertNull(store.claim(), "第 6 个排队");
        store.finishChat(claimed.get(2).id(), claimed.get(2).ownerToken(), "答复", null, null, null);
        assertEquals(queued.get(5), store.claim().id(), "空出位置后补上");
        assertNull(store.claim());
    }

    /** 并发上限可配置：设为 1 时回到同一员工串行。 */
    @Test
    void theConcurrencyLimitIsConfigurable() {
        storeTarget.concurrentRunsPerEmployee = 1;
        var platform = enabledPlatformEmployee();
        var first = sendAsOther(platform, "会话一", "limit-1");
        clock.advance(1);
        var second = sendAsOther(platform, "会话二", "limit-2");
        assertEquals(first.run().id(), store.claim().id());
        assertNull(store.claim(), "上限为 1 时第二个轮次排队");
        assertEquals("QUEUED", jdbc.queryForObject("SELECT status FROM pm_agent_run WHERE id=?", String.class, second.run().id()));
    }

    /** 同一会话里的消息按顺序执行：上一条还没结束时，下一条不会被并行领取。 */
    @Test
    void turnsOfTheSameConversationStillRunOneAfterAnother() {
        var platform = enabledPlatformEmployee();
        var conversation = conversations.create(platform.id(), new AgentConversationCreateRequest("同一会话"), "other");
        var first = conversations.send(platform.id(), conversation.id(), new AgentMessageSendRequest("第一条", "order-1"), "other").run();
        clock.advance(1);
        var second = conversations.send(platform.id(), conversation.id(), new AgentMessageSendRequest("第二条", "order-2"), "other").run();
        var claim = store.claim();
        assertEquals(first.id(), claim.id());
        assertNull(store.claim(), "同一会话的第二条等第一条结束");
        store.finishChat(claim.id(), claim.ownerToken(), "答复", null, null, null);
        assertEquals(second.id(), store.claim().id());
    }

    /** 定时任务不重叠：上一个定时轮次还在执行时，下一个定时轮次等待，即使不在同一个会话里。 */
    @Test
    void scheduledTurnsOfOneEmployeeDoNotOverlap() {
        var platform = enabledPlatformEmployee();
        var first = sendAsOther(platform, "定时会话一", "schedule-1");
        clock.advance(1);
        var second = sendAsOther(platform, "定时会话二", "schedule-2");
        assertEquals("NONE", jdbc.queryForObject("SELECT memory_mode FROM pm_agent_memory_context WHERE run_id=?", String.class, first.run().id()));
        jdbc.update("UPDATE pm_agent_conversation SET source='SCHEDULE' WHERE agent_id=?", platform.id());
        var claim = store.claim();
        assertEquals(first.run().id(), claim.id());
        assertNull(store.claim(), "上一个定时轮次还在执行，下一个不并行");
        store.finishChat(claim.id(), claim.ownerToken(), "答复", null, null, null);
        assertEquals(second.run().id(), store.claim().id());
    }

    /** 归属人自己带记忆的轮次与其他使用者的轮次可以并行；带记忆的轮次之间才互斥。 */
    @Test
    void memoryTurnsRunWithOtherUsersTurnsButNotWithEachOther() {
        var platform = enabledPlatformEmployee();
        var ownerTurn = send(platform, "归属人的会话", "问题", "memory-1").run();
        assertEquals("PRIVATE", jdbc.queryForObject("SELECT memory_mode FROM pm_agent_memory_context WHERE run_id=?", String.class, ownerTurn.id()));
        clock.advance(1);
        var otherTurn = sendAsOther(platform, "他人的会话", "memory-2").run();
        var ownerClaim = store.claim();
        assertEquals(ownerTurn.id(), ownerClaim.id());
        assertEquals(otherTurn.id(), store.claim().id(), "其他使用者的轮次不带记忆，可以与归属人的轮次并行");
        clock.advance(1);
        var anotherOwnerTurn = send(platform, "归属人的另一个会话", "问题", "memory-3").run();
        assertNull(store.claim(), "归属人的两个会话都带记忆，不能并行：" + anotherOwnerTurn.id());
    }

    private AgentDefinitionResponse enabledPlatformEmployee() {
        var created = service.create(new AgentSaveRequest(null, config("平台员工", "first-model"), "PLATFORM"), "owner");
        return service.setEnabled(created.id(), created.version(), true, "owner");
    }

    /** 其他使用者在平台数字员工上新开一个会话并发一条消息：不带记忆。 */
    private AgentConversationTurnResponse sendAsOther(AgentDefinitionResponse agent, String title, String requestKey) {
        var conversation = conversations.create(agent.id(), new AgentConversationCreateRequest(title), "other");
        return conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest("问题 " + requestKey, requestKey), "other");
    }

    @Test
    void claimIssuesOwnerAndToolTokensThatExpireWhenTheTurnEnds() {
        var agent = enabledAgent();
        var run = send(agent, "巡检", "看下今早的账务差异", "k1").run();
        // 排队中的轮次还不能使用对话内工具
        assertThrows(IllegalArgumentException.class, () -> store.toolContext(run.id()));
        var claim = store.claim();
        assertNotNull(claim.ownerToken());
        assertNotNull(claim.toolToken());
        assertNotEquals(claim.ownerToken(), claim.toolToken(), "工具令牌与执行器租约是两个凭据");
        var context = store.toolContext(claim.id());
        assertEquals(agent.id(), context.agentId());
        assertEquals("owner", context.requestedBy());
        assertEquals("看下今早的账务差异", context.spec().objective());
        // 工具事件按键幂等
        var first = transaction.execute(status -> store.recordToolEvent(claim.id(), "report:submitted", "REPORT_SUBMITTED", Map.of("path", "report.json")));
        var again = transaction.execute(status -> store.recordToolEvent(claim.id(), "report:submitted", "REPORT_SUBMITTED", Map.of("path", "report.json")));
        assertEquals(first.id(), again.id());
        assertEquals(1, store.events(claim.id()).stream().filter(event -> "REPORT_SUBMITTED".equals(event.kind())).count());
        // 工具令牌不能当租约用
        assertThrows(AgentRunStore.LeaseLost.class, () -> store.finish(claim.id(), claim.toolToken(), "FAILED", null, null));
        assertThrows(IllegalArgumentException.class, () -> store.finishChat(claim.id(), claim.ownerToken(), "  ", null, null, null));
        assertThrows(IllegalArgumentException.class, () -> store.finish(claim.id(), claim.ownerToken(), "COMPLETED", "回复", null));
        store.finishChat(claim.id(), claim.ownerToken(), "已核对 12 条规则", null, null, null);
        var done = store.get(claim.id());
        assertEquals("COMPLETED", done.status());
        assertNull(done.ownerToken());
        assertNull(done.toolToken(), "轮次结束后工具令牌失效");
        assertThrows(IllegalArgumentException.class, () -> store.toolContext(claim.id()));
        assertThrows(AgentRunStore.LeaseLost.class, () -> store.finish(claim.id(), claim.ownerToken(), "FAILED", null, null));
        assertEquals("已核对 12 条规则", mapper.findMessage(run.conversationId(), mapper.findRun(run.id()).messageId()).content());
    }

    @Test
    void toolCallsRecheckAuthorizationOnEveryUse() {
        var agent = enabledAgent();
        var run = send(agent, "巡检", "看下今早的账务差异", "k1").run();
        var claim = store.claim();
        assertEquals(agent.id(), store.toolContext(claim.id()).agentId());
        // 归属人被收回对话权限
        grants.put(1L, List.of("agent:view", "agent:manage"));
        assertThrows(AccessDeniedException.class, () -> store.toolContext(claim.id()));
        grants.put(1L, OWNER_GRANTS);
        assertEquals(agent.id(), store.toolContext(claim.id()).agentId());
        // 员工停用后本轮不能再使用工具（停用同时请求取消）
        var current = service.detail(agent.id(), "owner");
        service.setEnabled(agent.id(), current.version(), false, "owner");
        assertEquals("CANCELLING", mapper.findRun(run.id()).status());
        assertThrows(AccessDeniedException.class, () -> store.toolContext(claim.id()));
    }

    @Test
    void expiredLeaseWithoutUnresolvedCallPutsTheTurnBackInQueue() {
        var agent = enabledAgent();
        var run = send(agent, "巡检", "重启前刚领取", "k1").run();
        var lost = store.claim();
        clock.advance(AgentRunStore.LEASE_SECONDS + 1);
        store.recoverExpired(run.id());
        var requeued = store.get(run.id());
        assertEquals("QUEUED", requeued.status());
        assertNull(requeued.ownerToken());
        assertNull(requeued.toolToken(), "重新领取时换发新令牌，旧令牌作废");
        assertTrue(store.events(run.id()).stream().anyMatch(event -> "RECOVERY".equals(event.kind())));
        assertThrows(AgentRunStore.LeaseLost.class, () -> store.requireActive(run.id(), lost.ownerToken()));
        // 租约未过期的轮次不受恢复影响
        var again = store.claim();
        assertEquals(run.id(), again.id());
        assertNotEquals(lost.ownerToken(), again.ownerToken());
        assertNotEquals(lost.toolToken(), again.toolToken());
        store.recoverExpired(run.id());
        assertEquals("RUNNING", store.get(run.id()).status());
    }

    @Test
    void lostExecutorWhoseCliProcessIsGoneEndsAsFailedAndInvalidatesTheToolToken() {
        var agent = enabledAgent();
        var run = send(agent, "巡检", "执行中宕机", "k1").run();
        var claim = store.claim();
        store.beginNative(claim.id(), claim.ownerToken(), "cli:1", "HOST");
        store.nativeStarted(claim.id(), claim.ownerToken(), "cli:1", 4242L, "2026-11-03T18:00:00Z");
        when(processes.observe("HOST", 4242L, "2026-11-03T18:00:00Z")).thenReturn("PARENT_NOT_FOUND");
        clock.advance(AgentRunStore.LEASE_SECONDS + 1);
        store.recoverExpired(run.id());
        var settled = store.get(run.id());
        assertEquals("FAILED", settled.status());
        assertTrue(settled.errorMessage().contains("执行器失联"), settled.errorMessage());
        assertNull(settled.ownerToken());
        assertNull(settled.leaseUntil());
        assertNull(settled.toolToken());
        assertNull(settled.externalHandle());
        var result = store.event(run.id(), "cli:1:result");
        assertEquals("CLI_RESULT", result.kind());
        assertTrue(json.readTree(result.payloadJson()).path("processTreeStopped").asBoolean());
        assertThrows(IllegalArgumentException.class, () -> store.toolContext(claim.id()));
        // 失联收尾的轮次可以重发
        var message = conversations.detail(agent.id(), run.conversationId(), null, 20, "owner").messages().items().getFirst();
        assertEquals("FAILED", message.status());
        assertTrue(message.retryAllowed());
    }

    @Test
    void cancelRequestedWhileExecutorWasLostEndsAsCancelled() {
        var agent = enabledAgent();
        var run = send(agent, "巡检", "执行中停止", "k1").run();
        var claim = store.claim();
        store.beginNative(claim.id(), claim.ownerToken(), "cli:1", "HOST");
        store.nativeStarted(claim.id(), claim.ownerToken(), "cli:1", 4242L, "2026-11-03T18:00:00Z");
        assertEquals("CANCELLING", service.cancel(agent.id(), run.id(), mapper.findRun(run.id()).version(), "owner").status());
        when(processes.observe("HOST", 4242L, "2026-11-03T18:00:00Z")).thenReturn("PID_REUSED");
        clock.advance(AgentRunStore.LEASE_SECONDS + 1);
        store.recoverExpired(run.id());
        assertEquals("CANCELLED", store.get(run.id()).status());
        assertNull(store.get(run.id()).toolToken());
    }

    /** REQ-09dc7a9d：不再按时间收尾。进程还在或探测不到结论时，无论过多久都保持待确认；探测到进程已结束才收尾。 */
    @Test
    void lostExecutorWithLiveProcessKeepsWaitingUntilTheProcessIsConfirmedGone() {
        var agent = enabledAgent();
        var run = send(agent, "巡检", "进程还在但执行器失联", "k1").run();
        var claim = store.claim();
        store.beginNative(claim.id(), claim.ownerToken(), "cli:1", "HOST");
        store.nativeStarted(claim.id(), claim.ownerToken(), "cli:1", 4242L, "2026-11-03T18:00:00Z");
        when(processes.observe("HOST", 4242L, "2026-11-03T18:00:00Z")).thenReturn("RUNNING", "LIVE_IDENTITY_UNAVAILABLE", "REMOTE_HOST");
        clock.advance(AgentRunStore.LEASE_SECONDS + 1);
        store.recoverExpired(run.id());
        // 进程仍在运行：保留持有者、租约、令牌与句柄，等下一轮再探测；期间工具调用被拒绝
        var waiting = store.get(run.id());
        assertEquals("WAITING_RESOURCE", waiting.status());
        assertNotNull(waiting.ownerToken());
        assertNotNull(waiting.toolToken());
        assertNotNull(waiting.externalHandle());
        assertTrue(waiting.errorMessage().contains("待核实"), waiting.errorMessage());
        assertThrows(IllegalArgumentException.class, () -> store.toolContext(waiting.id()));
        // 旧实现在“运行时长 + 600 秒”后按无结果收尾；现在过了两天、后两次探测都拿不到结论，仍然待确认
        clock.advance(86_400);
        store.recoverExpired(run.id());
        assertEquals("WAITING_RESOURCE", store.get(run.id()).status());
        clock.advance(86_400);
        store.recoverExpired(run.id());
        var stillWaiting = store.get(run.id());
        assertEquals("WAITING_RESOURCE", stillWaiting.status());
        assertNotNull(stillWaiting.externalHandle());
        assertNull(store.event(run.id(), "cli:1:result"), "没有取得进程结束的确认，不能写回执");
        // 探测到本机进程已不存在：按无结果收尾，并如实记录探测结果
        when(processes.observe("HOST", 4242L, "2026-11-03T18:00:00Z")).thenReturn("PARENT_NOT_FOUND");
        store.recoverExpired(run.id());
        var settled = store.get(run.id());
        assertEquals("FAILED", settled.status());
        assertTrue(settled.errorMessage().contains("进程已结束但没有取得回复"), settled.errorMessage());
        assertNull(settled.toolToken());
        assertNull(settled.externalHandle());
        var result = json.readTree(store.event(run.id(), "cli:1:result").payloadJson());
        assertTrue(result.path("processTreeStopped").asBoolean());
        assertEquals("PARENT_NOT_FOUND", result.path("processObservation").asText());
    }

    @Test
    void lostExecutorWithoutRegisteredProcessNeverSettlesByTime() {
        // 未登记进程号（启动与登记之间失联）：没有任何可探测的依据，只能保持待确认
        var agent = enabledAgent();
        var run = send(agent, "巡检", "启动后立刻失联", "k1").run();
        var claim = store.claim();
        store.beginNative(claim.id(), claim.ownerToken(), "cli:1", "HOST");
        clock.advance(AgentRunStore.LEASE_SECONDS + 1 + 86_400);
        store.recoverExpired(run.id());
        assertEquals("WAITING_RESOURCE", store.get(run.id()).status());
        verify(processes, never()).observe(any(), any(), any());
        assertNull(store.event(run.id(), "cli:1:result"));
    }

    @Test
    void lateApiReceiptIsKeptAndTheTurnIsRecoveredWithoutBeingDeclaredLost() {
        var agent = enabledAgent();
        var run = send(agent, "巡检", "回执迟到", "k1").run();
        var claim = store.claim();
        store.beginModel(claim.id(), claim.ownerToken(), Map.of("providerConfigId", 1, "timeoutSeconds", 30));
        clock.advance(AgentRunStore.LEASE_SECONDS + 1);
        store.recoverExpired(run.id());
        var waiting = store.get(run.id());
        assertEquals("WAITING_RESOURCE", waiting.status());
        assertNotNull(waiting.externalHandle(), "调用结果未确认前不能重发");
        // 原执行者在租约失效后交回回执：回执留痕，但不能再据此收尾
        store.endModel(claim.id(), claim.ownerToken(), 1, Map.of("text", "迟到的回复"));
        assertEquals("MODEL_RESPONSE", store.event(run.id(), "step:1:response").kind());
        assertThrows(AgentRunStore.LeaseLost.class, () -> store.finishChat(claim.id(), claim.ownerToken(), "迟到的回复", null, null, null));
        clock.advance(AgentRunStore.LEASE_SECONDS + 90);
        store.recoverExpired(run.id());
        // 调用已有回执：不算“没有取得回复”，回到排队重新执行
        var recovered = store.get(run.id());
        assertEquals("QUEUED", recovered.status());
        assertNull(recovered.ownerToken());
        assertNull(recovered.externalHandle());
        assertThrows(AgentRunStore.LeaseLost.class, () -> store.requireActive(run.id(), claim.ownerToken()));
    }

    @Test
    void lostApiExecutorEndsAsFailedAfterTimeoutPlusGrace() {
        var agent = enabledAgent();
        var run = send(agent, "巡检", "调用超时无回执", "k1").run();
        var claim = store.claim();
        store.beginModel(claim.id(), claim.ownerToken(), Map.of("providerConfigId", 1, "timeoutSeconds", 30));
        clock.advance(AgentRunStore.LEASE_SECONDS + 1);
        store.recoverExpired(run.id());
        assertEquals("WAITING_RESOURCE", store.get(run.id()).status());
        clock.advance(89);
        store.recoverExpired(run.id());
        assertEquals("WAITING_RESOURCE", store.get(run.id()).status());
        clock.advance(1);
        store.recoverExpired(run.id());
        var settled = store.get(run.id());
        assertEquals("FAILED", settled.status());
        assertTrue(settled.errorMessage().contains("AI 调用已超时"), settled.errorMessage());
        assertNull(settled.toolToken());
    }

    // ---- REQ-d3447596：数字员工类型与平台数字员工开放使用 ----

    /** 不传类型即私有员工；平台数字员工仅管理员能创建或改出，改回私有员工归归属人与管理员；取值不对保存被拒绝。 */
    @Test
    void employeeTypeDefaultsToPrivateAndOnlyManagersCanSetPlatform() {
        var created = service.create(new AgentSaveRequest(null, config("私有员工", "first-model")), "other");
        assertEquals("PRIVATE", created.employeeType());
        assertEquals("PRIVATE", service.detail(created.id(), "other").employeeType());
        assertEquals("PRIVATE", jdbc.queryForObject("SELECT agent_type FROM pm_agent_definition WHERE id = ?", String.class, created.id()));
        // 旧页面不带类型键的请求照常可读
        assertNull(json.readValue("""
                {"expectedVersion":null,"configuration":{"name":"老页面员工","description":"按职责回答","providerConfigId":1,"model":"first-model","scopes":[]}}
                """, AgentSaveRequest.class).employeeType());

        var configuration = config("平台员工", "first-model");
        assertThrows(AccessDeniedException.class, () -> service.create(new AgentSaveRequest(null, configuration, "PLATFORM"), "other"));
        // 身份在创建时决定：私有员工即使由管理员保存也不能改成平台数字员工
        var toPlatform = assertThrows(IllegalArgumentException.class, () -> service.update(created.id(),
                new AgentSaveRequest(created.version(), configuration, "PLATFORM"), "owner"));
        assertEquals("数字员工的类型在创建后不能修改", toPlatform.getMessage());
        assertEquals("PRIVATE", service.detail(created.id(), "other").employeeType(), "被拒绝的修改不落库");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_definition WHERE agent_type = 'PLATFORM'", Integer.class));

        var platform = service.create(new AgentSaveRequest(null, configuration, "PLATFORM"), "owner");
        assertEquals("PLATFORM", platform.employeeType());
        assertEquals("PLATFORM", service.detail(platform.id(), "other").employeeType());

        // 平台数字员工不能改回私有员工：归属人与管理员都一样；保存时不传类型、或原样回传现有类型，都保持不变
        jdbc.update("UPDATE pm_agent_definition SET owner_name = 'other' WHERE id = ?", platform.id());
        for (String operator : List.of("other", "owner")) {
            var immutable = assertThrows(IllegalArgumentException.class, () -> service.update(platform.id(),
                    new AgentSaveRequest(platform.version(), configuration, "PRIVATE"), operator));
            assertEquals("数字员工的类型在创建后不能修改", immutable.getMessage());
        }
        assertEquals("PLATFORM", service.detail(platform.id(), "other").employeeType(), "被拒绝的修改不落库");
        var unchanged = service.update(platform.id(), new AgentSaveRequest(platform.version(), configuration), "other");
        assertEquals("PLATFORM", unchanged.employeeType());
        assertEquals("PLATFORM", service.update(platform.id(),
                new AgentSaveRequest(unchanged.version(), configuration, "PLATFORM"), "other").employeeType());

        var rejected = assertThrows(IllegalArgumentException.class,
                () -> service.create(new AgentSaveRequest(null, configuration, "TEAM"), "owner"));
        assertEquals("员工类型只能是私有员工或平台数字员工", rejected.getMessage());
    }

    /**
     * 平台数字员工对全员开放使用：其他用户看得到启用的平台数字员工，能进入、新建会话、发消息、看自己的会话与轮次；
     * 创建人对自己员工的全部设置不变，其他用户做这些设置均被拒绝。这是两级访问的边界。
     */
    @Test
    void platformEmployeeIsOpenForUseWhileManagementStaysWithOwnerAndManagers() {
        var createdPlatform = service.create(new AgentSaveRequest(null, config("平台员工", "first-model"), "PLATFORM"), "owner");
        var platform = service.setEnabled(createdPlatform.id(), createdPlatform.version(), true, "owner");
        // 停用的平台数字员工只对归属人与管理员可见；另一个普通用户的私有员工不在 other 的清单里
        service.create(new AgentSaveRequest(null, config("停用的平台员工", "first-model"), "PLATFORM"), "owner");
        enabledAgent("other");
        var strangerPrivate = service.create(new AgentSaveRequest(null, config("第三人的私有员工", "first-model")), "stranger");
        service.setEnabled(strangerPrivate.id(), strangerPrivate.version(), true, "stranger");

        var visible = service.list("other", 1, 50);
        assertEquals(2, visible.total());
        assertEquals(Set.of("平台员工", "巡检"), new HashSet<>(visible.items().stream().map(item -> item.configuration().name()).toList()));
        assertEquals(1, visible.items().stream().filter(item -> "PLATFORM".equals(item.employeeType())).count());
        assertEquals(4, service.list("owner", 1, 50).total(), "管理员照旧看到全部员工");

        // 使用级：详情、会话、发消息、轮次详情
        assertEquals("PLATFORM", service.detail(platform.id(), "other").employeeType());
        var conversation = conversations.create(platform.id(), new AgentConversationCreateRequest("向平台员工提问"), "other");
        var turn = conversations.send(platform.id(), conversation.id(),
                new AgentMessageSendRequest("整理今天的巡检结论", "platform-one"), "other");
        assertEquals("QUEUED", service.runDetail(platform.id(), turn.run().id(), "other").run().status());
        conversations.create(platform.id(), new AgentConversationCreateRequest("归属人的会话"), "owner");
        assertEquals(1, conversations.list(platform.id(), null, 1, 50, "other").total(), "只看得到自己的会话");
        assertEquals(2, conversations.list(platform.id(), null, 1, 50, "owner").total(), "归属人看得到该员工的全部会话");

        // 管理级：配置、启停、删除、定时仍只归归属人与管理员
        assertThrows(AccessDeniedException.class, () -> service.update(platform.id(),
                new AgentSaveRequest(platform.version(), config("改名", "first-model")), "other"));
        assertThrows(AccessDeniedException.class, () -> service.setEnabled(platform.id(), platform.version(), false, "other"));
        assertThrows(AccessDeniedException.class, () -> service.deleteAgent(platform.id(), platform.version(), "other"));
        assertThrows(AccessDeniedException.class, () -> service.schedule(platform.id(), "other"));
        assertThrows(AccessDeniedException.class, () -> service.setScheduleEnabled(platform.id(),
                new AgentScheduleUpdateRequest(0L, true), "other"));
        var denied = assertThrows(AccessDeniedException.class, () -> service.updateSchedule(platform.id(),
                new AgentScheduleRequest(0L, "CRON", "0 0 9 * * *", "Asia/Shanghai", "RUN_ONCE", true), "每天九点巡检", "other", "other"));
        assertEquals("无权调整该数字员工的定时", denied.getMessage());
        assertEquals("MANUAL", service.schedule(platform.id(), "owner").mode(), "被拒绝的调整不落库");
        assertTrue(service.detail(platform.id(), "owner").enabled());

        // 私有员工的其他用户：使用级入口同样被拒绝
        assertEquals("PRIVATE", strangerPrivate.employeeType());
        assertEquals(2, service.list("stranger", 1, 50).total(), "第三人的清单是自己名下的员工加启用的平台数字员工");
        assertThrows(AccessDeniedException.class, () -> service.detail(strangerPrivate.id(), "other"));
        assertThrows(AccessDeniedException.class, () -> conversations.create(strangerPrivate.id(),
                new AgentConversationCreateRequest("闯入"), "other"));
    }

    /** 模型可以切换：平台数字员工上任何使用者都能在自己的会话里指定模型与推理强度（REQ-d3447596，用户 2026-12-26 确认）。 */
    @Test
    void everyoneCanSwitchModelOnPlatformEmployees() {
        var provider = providers.requireExisting(1L);
        provider.setChannelType("CLI");
        provider.setCliType("ZCODE");
        provider.setDefaultReasoningLevel("low");
        var createdPlatform = service.create(new AgentSaveRequest(null, config("平台员工", "first-model"), "PLATFORM"), "owner");
        var platform = service.setEnabled(createdPlatform.id(), createdPlatform.version(), true, "owner");

        assertEquals("high", conversations.create(platform.id(),
                new AgentConversationCreateRequest("指定模型", "glm-5.4", "high"), "other").reasoningLevel());
        var conversation = conversations.create(platform.id(), new AgentConversationCreateRequest("默认模型"), "other");
        assertNull(conversation.model());
        conversations.updateModel(platform.id(), conversation.id(), new AgentConversationModelRequest(null, "high"), "other");
        assertEquals("high", conversations.detail(platform.id(), conversation.id(), null, 20, "other").reasoningLevel());
        // 归属人与管理员自己的会话照旧可以指定
        assertEquals("high", conversations.create(platform.id(),
                new AgentConversationCreateRequest("归属人指定档位", null, "high"), "owner").reasoningLevel());
    }

    /**
     * REQ-d3447596：执行开始时解析一次本轮的密钥，把来源与版本快照写入轮次并记事件；这一轮内复用同一把，
     * 快照、事件与轮次详情里都只有来源与掩码，没有密钥；还没解析的轮次与未装配解析器时都不产生这一项。
     */
    @Test
    void turnResolvesItsKeyOnceAndRecordsOnlyTheSource() {
        var employee = enabledAgent("other");
        var turn = send(employee, "私有员工的会话", "整理", "key-one");
        var resolver = mock(cn.aslight.workhub.service.ai.AiKeyResolver.class);
        var ownerKey = new cn.aslight.workhub.service.ai.ResolvedAiKey(cn.aslight.workhub.service.ai.ResolvedAiKey.OWNER,
                "owner-key-synthetic-7Qb9", "**********7Qb9", 2);
        when(resolver.resolve(any(AgentDefinitionEntity.class), org.mockito.ArgumentMatchers.anyString())).thenReturn(ownerKey);
        store.setAiKeyResolver(resolver);

        assertSame(ownerKey, store.aiCredential(turn.run().id()));
        assertSame(ownerKey, store.aiCredential(turn.run().id()), "同一轮复用同一把");
        verify(resolver, times(1)).resolve(any(AgentDefinitionEntity.class), org.mockito.ArgumentMatchers.eq("API"));

        String snapshot = jdbc.queryForObject("SELECT ai_credential_json FROM pm_agent_run WHERE id = ?", String.class, turn.run().id());
        assertTrue(snapshot.contains("\"source\":\"OWNER\"") && snapshot.contains("\"version\":2"), snapshot);
        assertFalse(snapshot.contains("owner-key-synthetic"), "快照里没有密钥");
        var aiKey = service.runDetail(employee.id(), turn.run().id(), "other").aiKey();
        assertEquals("OWNER", aiKey.source());
        assertEquals("个人 AI 密钥 **********7Qb9", aiKey.label());
        assertEquals("owner-key-synthetic-7Qb9", store.cliApiKey(turn.run().id()), "通道默认密钥被本轮解析出的密钥替换");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_event WHERE run_id = ? AND kind = 'AI_KEY_RESOLVED'",
                Integer.class, turn.run().id()));
        String event = jdbc.queryForObject("SELECT payload_json FROM pm_agent_event WHERE run_id = ? AND kind = 'AI_KEY_RESOLVED'",
                String.class, turn.run().id());
        assertTrue(event.contains("\"label\":\"个人 AI 密钥 **********7Qb9\"") && !event.contains("owner-key-synthetic"), event);

        var queued = send(employee, "另一轮", "整理", "key-two");
        assertNull(service.runDetail(employee.id(), queued.run().id(), "other").aiKey(), "排队中的轮次还没解析");
        store.setAiKeyResolver(null);
        assertNull(store.aiCredential(queued.run().id()), "未装配解析器时三处注入都不生效");
    }

    private AgentDefinitionResponse enabledAgent() { return enabledAgent("owner"); }

    private AgentDefinitionResponse enabledAgent(String user) {
        var agent = service.create(new AgentSaveRequest(null, config("巡检", "first-model")), user);
        return service.setEnabled(agent.id(), agent.version(), true, user);
    }

    private AgentConversationTurnResponse send(AgentDefinitionResponse agent, String title, String content, String requestKey) {
        var conversation = conversations.create(agent.id(), new AgentConversationCreateRequest(title), "owner");
        return conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest(content, requestKey), "owner");
    }

    private AgentConfiguration config(String name, String model) {
        return new AgentConfiguration(name, "叉车业务线的运维数字员工，负责巡检并输出报告", 1L, model, List.of(testScope), null);
    }

    /** 可拨动的时钟：验证“超时 + 宽限”这类按时间收尾的分支，以及待确认状态不随时间改变。 */
    private static final class MutableClock extends Clock {
        private Instant at;
        MutableClock(Instant at) { this.at = at; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return at; }
        void advance(long seconds) { at = at.plusSeconds(seconds); }
    }
}
