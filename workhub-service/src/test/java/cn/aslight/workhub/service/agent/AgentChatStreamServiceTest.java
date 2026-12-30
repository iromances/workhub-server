package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.mcp.db.AgentQueryException;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.ai.AiProviderConfigService;
import cn.aslight.workhub.service.auth.PermissionContextService;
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
import org.springframework.security.access.AccessDeniedException;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import tools.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** REQ-5e0a9e11 T-05：SSE 事件顺序（snapshot→delta→activity→done）、终态自动收尾（含跨实例兜底）与无权限 403。 */
class AgentChatStreamServiceTest {
    private final ObjectMapper json = new ObjectMapper();
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-28T09:30:00Z"), ZoneOffset.UTC);
    private Connection keepAlive;
    private JdbcTemplate jdbc;
    private AgentMapper mapper;
    private AgentWorkbenchService workbench;
    private AgentConversationService conversations;
    private AgentRunEventBroadcaster broadcaster;
    private AgentChatStreamService service;
    private AgentProcessStream process;
    private AgentRunStore store;
    private AgentChatProgress progress;
    private final Map<Long, List<String>> grants = new ConcurrentHashMap<>();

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
        ScriptUtils.executeSqlScript(keepAlive, new FileSystemResource("../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261104_014200__add_agent_workbench.sql"));
        AgentConversationSchema.apply(keepAlive);
        AgentChatOnlySchema.upgradeToChatOnly(keepAlive, jdbc);
        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(AgentMapper.class);
        configuration.addMapper(cn.aslight.workhub.dao.agent.AgentReportMapper.class);
        configuration.addMapper(cn.aslight.workhub.dao.agent.AgentMonitorRunMapper.class);
        configuration.addMapper(cn.aslight.workhub.dao.system.DictMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        var sessions = new SqlSessionTemplate(factory.getObject());
        mapper = sessions.getMapper(AgentMapper.class);
        var permissions = mock(PermissionContextService.class);
        when(permissions.requireActiveUser(anyString())).thenAnswer(invocation -> {
            String name = invocation.getArgument(0);
            var user = new SysUserEntity();
            user.setId(switch (name) { case "owner" -> 1L; case "other" -> 2L; default -> 3L; });
            user.setUserName(name);
            return user;
        });
        grants.put(1L, List.of("agent:view", "agent:manage", "agent:task:assign", "agent:task:view", "agent:task:operate"));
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
        var providers = mock(AiProviderConfigService.class);
        var provider = new AiProviderConfigEntity();
        provider.setId(1L);
        provider.setEnabled(true);
        provider.setChannelType("API");
        provider.setDefaultModel("configured-model");
        when(providers.requireExisting(1L)).thenReturn(provider);
        when(providers.getEnabledById(1L)).thenReturn(provider);
        var interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(new DataSourceTransactionManager(dataSource));
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var workbenchProxy = new ProxyFactory(new AgentWorkbenchService(mapper, access, providers, json, clock));
        workbenchProxy.addAdvice(interceptor);
        workbench = (AgentWorkbenchService) workbenchProxy.getProxy();
        var conversationProxy = new ProxyFactory(new AgentConversationService(mapper, access, workbench,
                new AgentReportService(sessions.getMapper(cn.aslight.workhub.dao.agent.AgentReportMapper.class), json),
                sessions.getMapper(cn.aslight.workhub.dao.agent.AgentMonitorRunMapper.class), json, clock));
        conversationProxy.addAdvice(interceptor);
        conversations = (AgentConversationService) conversationProxy.getProxy();
        broadcaster = new AgentRunEventBroadcaster();
        service = new AgentChatStreamService(mapper, access, broadcaster);
        var proxy = new ProxyFactory(new AgentRunStore(mapper, json, access, new AgentToolData(json),
                providers, new AgentCliProcessProbe(), clock));
        proxy.addAdvice(interceptor);
        store = (AgentRunStore) proxy.getProxy();
        process = new AgentProcessStream(mapper, service, broadcaster, json, true);
        var control = new AgentChatControl(mapper, store, access, mock(AgentExecutionCoordinator.class), broadcaster,
                mock(cn.aslight.workhub.service.mcp.AgentChatPreflight.class), json);
        org.springframework.test.util.ReflectionTestUtils.setField(process, "control", control);
        progress = progressWith(broadcaster);
    }

    @AfterEach
    void close() throws Exception {
        process.close();
        service.close();
        keepAlive.close();
    }

    /** 记录型传输：按序记录事件名与负载，模拟连接生命周期。 */
    private static class RecordingWire implements AgentChatStreamService.Wire {
        final List<String> events = new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<Object> payloads = new java.util.concurrent.CopyOnWriteArrayList<>();
        final List<String> comments = new ArrayList<>();
        volatile boolean completed;

        @Override public boolean event(String name, Object payload) {
            payloads.add(payload);
            events.add(name);
            return true;
        }

        @Override public boolean comment(String text) {
            comments.add(text);
            return true;
        }

        @Override public void complete() {
            completed = true;
        }

        String payloadText(int index) {
            return new ObjectMapper().writeValueAsString(payloads.get(index));
        }
    }

    private AgentDefinitionResponse enabledAgent(String user) {
        var agent = workbench.create(new AgentSaveRequest(null, new AgentConfiguration("叉车运维员",
                "按职责回答", 1L, "first-model", List.of(new AgentScope("BL000012", "TEST")), null)), user);
        return workbench.setEnabled(agent.id(), agent.version(), true, "owner");
    }

    private AgentConversationTurnResponse activeTurn(AgentDefinitionResponse agent) {
        var conversation = conversations.create(agent.id(), new AgentConversationCreateRequest("今日巡检"), "owner");
        return conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest("看下今早的账务差异", "k1"), "owner");
    }

    private AgentChatProgress progressWith(AgentRunEventBroadcaster bus) {
        return new AgentChatProgress(store, mapper, bus, new cn.aslight.workhub.service.mcp.McpCapabilityCatalog(),
                new AgentToolData(json), json, true);
    }

    private AgentRunEntity running() {
        var run = activeTurn(enabledAgent("owner")).run();
        var claim = store.claim();
        assertEquals(run.id(), claim.id());
        jdbc.update("UPDATE pm_agent_run SET external_handle=? WHERE id=?",
                json.writeValueAsString(Map.of("kind", "CLI", "key", "attempt")), run.id());
        var active = mapper.findRun(run.id());
        progress.begin(active, false);
        return active;
    }

    @Test void progressReportIsBoundFilteredAndIdempotent() {
        var run = running();
        assertFalse(progress.canReport(run.toolToken(),"another"));
        assertFalse(progress.report(run.toolToken(),run.id(),"u0","SELECT * FROM secret"));
        assertTrue(progress.report(run.toolToken(),run.id(),"u1","先核对任务范围。"));
        assertFalse(progress.report(run.toolToken(),run.id(),"u1","先核对任务范围。"));
        var steps = page(run,0,10,null).steps();
        assertEquals(1,steps.stream().filter(step -> "SUMMARY".equals(step.kind())).count());
        assertFalse(steps.toString().contains("SELECT"));
    }

    private AgentChatProcess.Page page(AgentRunEntity run, long after, int size, Long upper) {
        return process.page(run.agentId(), run.conversationId(), run.id(), "owner", after, size, upper);
    }

    private static void until(java.util.function.BooleanSupplier condition) throws Exception {
        long stop = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < stop) Thread.sleep(10);
        assertTrue(condition.getAsBoolean());
    }

    @Test
    void disabledAndSystemTurnsDoNotStartAProcessAndExistingHistoryStaysReadable() {
        var first = running();
        var off = new AgentChatProgress(store, mapper, broadcaster, new cn.aslight.workhub.service.mcp.McpCapabilityCatalog(),
                new AgentToolData(json), json, false);
        var turn = activeTurn(enabledAgent("owner")).run();
        store.claim();
        var other = mapper.findRun(turn.id());
        off.begin(other, true);
        assertEquals(0, mapper.processThrough(other.id()));
        jdbc.update("UPDATE pm_agent_conversation SET source='SCHEDULE' WHERE id=?", other.conversationId());
        progress.begin(other, false);
        assertEquals(0, mapper.processThrough(other.id()));
        assertTrue(off.active(first));
        assertEquals(1, page(first, 0, 10, null).steps().size());
    }

    @Test
    void repeatedStartAndEndAreIdempotentAndSchedulingDoesNotCountAsExecution() throws Exception {
        var run = running();
        var start = new AgentProcessEvent(AgentProcessEvent.id('t'), "TOOL", "CLI", "RUNNING",
                "读取文件", "Read", Instant.now(), null, null, null, false, null, 0);
        var end = new AgentProcessEvent(start.stepId(), "TOOL", "CLI", "SUCCEEDED", start.label(), "Read",
                start.startedAt(), 22L, "已完成", null, false, null, 0);
        var wire = new RecordingWire();
        process.new Connection(run, "owner", 0, wire).open();
        until(() -> wire.events.contains("step"));
        broadcaster.publish(run.id(), new AgentRunEventBroadcaster.ChatEvent("phase",
                Map.of("messageId", run.messageId(), "label", "工具已调度，等待执行")));
        until(() -> wire.events.contains("phase"));
        assertEquals(1, page(run, 0, 20, null).steps().size());
        assertNotNull(store.recordProgress(run.id(), run.ownerToken(), "attempt", start));
        assertNull(store.recordProgress(run.id(), run.ownerToken(), "attempt", start));
        assertNotNull(store.recordProgress(run.id(), run.ownerToken(), "attempt", end));
        assertNull(store.recordProgress(run.id(), run.ownerToken(), "attempt", end));
        assertNull(store.recordProgress(run.id(), run.ownerToken(), "attempt", start));
        var rows = page(run, 0, 20, null).steps();
        assertEquals(3, rows.size());
        assertEquals(rows.get(1).order(), rows.get(2).order());
        assertEquals(1, mapper.processSummaries(List.of(run.id())).getFirst().toolCount());
    }

    @Test
    void employeeGatewayJsonKeepsCountsAndTruncationButNeverStoresRowsOrDeniedQueries() {
        var run = running();
        var read = progress.startMcp("run_readonly_query", run.toolToken());
        read.completed(json.writeValueAsString(Map.of("dataMasked", true, "targetKey", "private-target",
                "result", Map.of("dataMasked", true, "truncatedByRows", true, "truncatedByBytes", false,
                        "rows", List.of(Map.of("name", "private-row"), Map.of("name", "private-row"))))));
        var denied = progress.startMcp("run_readonly_query", run.toolToken());
        denied.failed(new AgentQueryException(AgentQueryException.Reason.AGENT_ACCESS_DENIED), false);
        var steps = page(run, 0, 50, null).steps();
        assertEquals("返回 2 行", steps.get(2).resultSummary());
        assertTrue(steps.get(2).truncated());
        assertEquals("DENIED", steps.getLast().status());
        assertEquals(1, mapper.processSummaries(List.of(run.id())).getFirst().toolCount());
        assertFalse(mapper.listProcessSteps(run.id(), 0, mapper.processThrough(run.id()), 50).toString().contains("private-"));
        assertEquals("UNKNOWN", AgentToolSummary.maskedQuery(json.readTree("{\"result\":{\"rows\":[]}}")).status());
    }

    @Test
    void successWaitsForCommitAndAReceiptFailureCannotReplayTheTool() {
        var run = running();
        var transaction = new org.springframework.transaction.support.TransactionTemplate(
                new DataSourceTransactionManager(jdbc.getDataSource()));
        var first = progress.startMcp("search_repository_text", run.toolToken());
        transaction.executeWithoutResult(status -> {
            first.completed(Map.of("matches", List.of("hidden")));
            assertEquals("RUNNING", page(run, 0, 10, null).steps().getLast().status());
            status.setRollbackOnly();
        });
        assertEquals("ROLLED_BACK", page(run, 0, 10, null).steps().getLast().errorCode());
        var second = progress.startMcp("search_repository_text", run.toolToken());
        transaction.executeWithoutResult(status -> second.completed(Map.of("matches", List.of())));
        var third = progress.startMcp("search_repository_text", run.toolToken());
        third.failed(new IllegalStateException("hidden"), true);
        var steps = page(run, 0, 10, null).steps();
        assertEquals(7, steps.size());
        assertEquals("SUCCEEDED", steps.get(4).status());
        assertEquals("UNKNOWN", steps.getLast().status());
        assertEquals("TRANSFER", steps.getLast().errorCode());
        assertFalse(steps.toString().contains("hidden"));
    }

    @Test
    void ordinaryHistorySurvivesLongRunsAndReservesSpaceForAcceptedCompletions() {
        var run = running();
        var first = progress.startMcp("run_readonly_query", run.toolToken());
        // 1000 项已接纳（含阶段与开始），另有 4100 条运行记录，超过通用查询截断点。
        long from = mapper.nextEventOrdinal(run.id());
        jdbc.update("""
                INSERT INTO pm_agent_event (id,run_id,event_key,ordinal,kind,payload_json,actor,created_at)
                SELECT RANDOM_UUID(),?,CONCAT('proc:s',LPAD(CAST(X AS VARCHAR),32,'0'),':ok'),?+X-1,'CHAT_STEP',
                    CONCAT('{"stepId":"s', LPAD(CAST(X AS VARCHAR),32,'0'),
                        '","kind":"SUMMARY","source":"MODEL","status":"SUCCEEDED","label":"进展","truncated":false,"order":0}'),
                    'runtime',CURRENT_TIMESTAMP
                FROM SYSTEM_RANGE(1,998)
                """, run.id(), from);
        jdbc.update("""
                INSERT INTO pm_agent_event (id,run_id,event_key,ordinal,kind,payload_json,actor,created_at)
                SELECT RANDOM_UUID(),?,CONCAT('legacy:',X),?+X-1,'CHAT_ACTIVITY','{}','runtime',CURRENT_TIMESTAMP
                FROM SYSTEM_RANGE(1,4100)
                """, run.id(), mapper.nextEventOrdinal(run.id()));
        progress.summary(run, "attempt", "达到展示上限后不再写入");
        progress.summary(run, "attempt", "只显示一次不完整标记");
        first.completed(Map.of("result", Map.of("rows", List.of())));
        store.record(run.id(), run.ownerToken(), "monitor:1:result", "BUSINESS_MONITOR_RESULT", Map.of("monitorRunId", 1));
        store.record(run.id(), run.ownerToken(), "delivery:1", "DELIVERY_DECLARED", Map.of());
        var page = page(run, 0, 100, null);
        int total = page.steps().size();
        while (page.hasMore()) {
            page = page(run, page.nextAfter(), 100, page.through());
            total += page.steps().size();
        }
        assertEquals(1002, total);
        assertTrue(page.incomplete());
        assertEquals("返回 0 行", page.steps().getLast().resultSummary());
        assertEquals("DELIVERY_DECLARED", mapper.listEvents(run.id()).getLast().kind());
        var summary = conversations.detail(run.agentId(),run.conversationId(),null,20,"owner").messages().items().getFirst().process();
        assertEquals(1, summary.toolCount());
        assertEquals(998, summary.summaryCount());
        assertTrue(summary.incomplete());
        assertTrue(summary.hasMonitor());
    }

    @Test
    void concurrentSubscriptionsReceiveEveryCommittedVersionOnceInOrder() throws Exception {
        var runs = java.util.stream.IntStream.range(0,10).mapToObj(index -> running()).toList();
        var arrivals = new ConcurrentHashMap<String,Long>();
        var sent = new ConcurrentHashMap<String,Long>();
        var wires = new ArrayList<RecordingWire>();
        for (var run : runs) {
            var wire = new RecordingWire() {
                @Override public boolean event(String name,Object payload) {
                    if (payload instanceof AgentChatProcess.Step step && "TOOL".equals(step.kind())) {
                        arrivals.put(step.stepId() + step.status(), System.nanoTime());
                    }
                    return super.event(name, payload);
                }
            };
            wires.add(wire);
            process.new Connection(run,"owner",0,wire).open();
        }
        until(() -> wires.stream().allMatch(wire -> wire.events.contains("step")));
        try (var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var work = runs.stream().map(run -> pool.submit(() -> {
                var pending = new ArrayList<AgentChatProgress.Call>();
                for (int n=0; n<20; n++) {
                    var call = progress.startMcp("run_readonly_query",run.toolToken());
                    sent.put(call.id()+"RUNNING",System.nanoTime());
                    pending.add(call);
                }
                for (var call : pending.reversed()) {
                    call.completed(Map.of("rows",List.of()));
                    sent.put(call.id()+"SUCCEEDED",System.nanoTime());
                }
            })).toList();
            for (var task : work) task.get(30, java.util.concurrent.TimeUnit.SECONDS);
        }
        until(() -> arrivals.size()==400);
        for (var wire : wires) {
            var seqs = wire.payloads.stream().filter(AgentChatProcess.Step.class::isInstance)
                    .map(AgentChatProcess.Step.class::cast).map(AgentChatProcess.Step::seq).toList();
            assertEquals(41, seqs.size());
            assertEquals(seqs.stream().distinct().sorted().toList(),seqs);
        }
        var times = sent.entrySet().stream().mapToLong(e -> Math.max(0,arrivals.get(e.getKey())-e.getValue())/1_000_000)
                .sorted().toArray();
        System.out.println("Agent chat local wire: 10 sessions, 200 tools, 400 versions, p95=" + times[379] + "ms");
        assertTrue(times[379]<1000);
    }

    @Test
    void slowClientDoesNotBlockExecutionOrMissChangesBetweenSubscribeAndSnapshot() throws Exception {
        var run = running();
        var waiting = new java.util.concurrent.CountDownLatch(1);
        var unblock = new java.util.concurrent.CountDownLatch(1);
        var wire = new RecordingWire() {
            @Override public boolean event(String name, Object payload) {
                if ("snapshot".equals(name)) {
                    waiting.countDown();
                    try { if (!unblock.await(4, java.util.concurrent.TimeUnit.SECONDS)) return false; }
                    catch (InterruptedException ex) { return false; }
                }
                return super.event(name,payload);
            }
        };
        process.new Connection(run, "owner", 0, wire).open();
        try {
            assertTrue(waiting.await(2, java.util.concurrent.TimeUnit.SECONDS));
            var left = progress.startMcp("search_repository_text", run.toolToken());
            var right = progress.startMcp("search_repository_text", run.toolToken());
            right.completed(Map.of("matches", List.of()));
            left.failed(new java.net.SocketTimeoutException("hidden"), false);
            for (int n = 0; n < 300; n++) {
                broadcaster.publish(run.id(), AgentRunEventBroadcaster.ChatEvent.delta(run.messageId(), "正文" + n));
            }
            jdbc.update("UPDATE pm_agent_run SET status='CANCELLED' WHERE id=?",run.id());
            broadcaster.publish(run.id(), AgentRunEventBroadcaster.ChatEvent.done(run.messageId(), "STOPPED"));
        } finally { unblock.countDown(); }
        until(() -> wire.completed);
        assertEquals("done", wire.events.getLast());
        var rows = wire.payloads.stream().filter(AgentChatProcess.Step.class::isInstance)
                .map(AgentChatProcess.Step.class::cast).toList();
        assertEquals(5, rows.size());
        assertEquals("TIMEOUT", rows.getLast().errorCode());
        assertEquals("STOPPED", ((Map<?, ?>) wire.payloads.getLast()).get("status"));
        assertEquals(rows.stream().map(AgentChatProcess.Step::seq).distinct().sorted().toList(),
                rows.stream().map(AgentChatProcess.Step::seq).toList());
    }

    @Test
    void manyScopesUseOneLookupPerRequestAndChangesAreVisibleOnNextRead() {
        var lines = mock(BusinessLineMapper.class);
        var one = new BusinessLineEntity();
        one.setEnabled(true);
        one.setBusinessLineCode("BL000012");
        one.setSupportedEnvironments("TEST,PROD");
        when(lines.findAll(null)).thenReturn(List.of(one));
        var access = new AgentAccessService(mock(PermissionContextService.class), lines, mapper, json);
        var config = new AgentConfiguration("员工", "按职责回答", 1L, "first-model", List.of(), null);
        var agent = new AgentDefinitionEntity("id", "员工", json.writeValueAsString(config), true, "owner", 1, null, null);
        var spec = json.writeValueAsString(new AgentRunSpec("核对", List.of(
                new AgentScope("BL000012", "TEST"), new AgentScope("BL000012", "PROD"))));
        var visible = access.processVisibility(agent);
        assertTrue(visible.test(spec));
        assertTrue(visible.test(spec));
        verify(lines).findAll(null);
        verify(lines, never()).findByCode(anyString());
        one.setSupportedEnvironments("TEST");
        assertFalse(access.processVisibility(agent).test(spec));
        verify(lines, times(2)).findAll(null);
    }

    @Test
    void mismatchedLinksRevokedScopeAndUnverifiedOldThinkingStayPrivate() {
        var run = running();
        var other = enabledAgent("owner");
        assertThrows(IllegalArgumentException.class,
                () -> process.page(other.id(), run.conversationId(), run.id(), "owner", 0, 100, null));
        store.record(run.id(), run.ownerToken(), "old-thinking", "CHAT_THINKING", Map.of("text","private"));
        assertFalse(json.writeValueAsString(workbench.runDetail(run.agentId(), run.id(), "owner")).contains("private"));
        var wire = new RecordingWire();
        service.prepare(run.agentId(),run.conversationId(),run.id(),"owner",wire);
        assertFalse(wire.payloadText(0).contains("private"));
        jdbc.update("UPDATE pm_agent_definition SET configuration_json=? WHERE id=?", run.configurationJson().replace("TEST","PROD"), run.agentId());
        assertThrows(AccessDeniedException.class, () -> page(run,0,20,null));
        assertThrows(AccessDeniedException.class, () -> workbench.runDetail(run.agentId(), run.id(), "owner"));
        assertNull(conversations.detail(run.agentId(), run.conversationId(), null, 50, "owner")
                .messages().items().getFirst().process());
        broadcaster.publish(run.id(), AgentRunEventBroadcaster.ChatEvent.thinking(run.messageId(), "hidden", 0));
        assertTrue(wire.completed);
        assertEquals("error", wire.events.getLast());
        assertFalse(wire.payloads.toString().contains("hidden"));
    }

    @Test
    void duplicateEndsAndReverseCompletionsAreSafeAndHistoryUsesTheSameOrder() {
        var run = running();
        assertNull(progress.startMcp("search_business_logs", "unrelated"));
        assertNull(progress.startMcp("search_business_logs", null));
        var a = progress.startMcp("run_readonly_query", run.toolToken());
        var b = progress.startMcp("run_readonly_query", run.toolToken());
        var first = page(run, 0, 2, null);
        assertEquals(2, first.steps().size());
        assertTrue(first.hasMore());
        b.completed(Map.of("sql", "sensitive", "result", Map.of("rows", List.of("sensitive", "hidden"), "truncatedByRows", true)));
        a.failed(new AccessDeniedException("do not repeat"), false);
        a.completed(Map.of("rows", List.of("late")));
        var tail = page(run, first.nextAfter(), 2, first.through());
        assertEquals(1, tail.steps().size());
        assertFalse(tail.hasMore());
        var result = page(run, tail.nextAfter(), 10, null);
        assertEquals(2, result.steps().size());
        assertEquals("返回 2 行", result.steps().getFirst().resultSummary());
        assertTrue(result.steps().getFirst().truncated());
        assertEquals(tail.steps().getFirst().seq(), result.steps().getFirst().order());
        assertEquals(first.steps().getLast().stepId(), result.steps().getLast().stepId());
        assertEquals("DENIED", result.steps().getLast().status());
        var payload = json.writeValueAsString(result);
        assertFalse(payload.contains("sensitive") || payload.contains("do not repeat") || payload.contains(run.toolToken()));
        var summary = conversations.detail(run.agentId(), run.conversationId(), null, 20, "owner")
                .messages().items().getFirst().process();
        assertEquals(1, summary.toolCount(), "授权拒绝没有发出实际调用");
        assertTrue(summary.hasIssues());
        assertFalse(store.events(run.id()).stream().anyMatch(e -> "CHAT_STEP".equals(e.kind())));
        assertThrows(IllegalArgumentException.class, () -> page(run, 0, 101, null));
        assertThrows(IllegalArgumentException.class, () -> page(run, result.through()+1, 10, null));
        assertThrows(AccessDeniedException.class, () -> process.page(run.agentId(), run.conversationId(), run.id(), "other", 0, 10, null));
    }

    @Test
    void invalidStepDoesNotBlockLaterReceiptsOrHideTheIncompleteFlagAtCompletion() throws Exception {
        var run = running();
        var wire = new RecordingWire();
        var conn = process.new Connection(run, "owner", 0, wire);
        conn.open();
        until(() -> wire.events.contains("step"));
        store.record(run.id(), run.ownerToken(), "bad-record", "CHAT_STEP", Map.of("label", "private"));
        var bad = page(run, 0, 50, null);
        assertTrue(bad.incomplete());
        assertEquals(1, bad.steps().size());
        conn.signal();
        until(() -> wire.events.stream().filter("snapshot"::equals).count() == 2);
        progress.summary(run, "attempt", "继续核对");
        until(() -> wire.events.stream().filter("step"::equals).count() == 2);
        jdbc.update("UPDATE pm_agent_run SET status='COMPLETED',result_text='最终回复' WHERE id=?", run.id());
        conn.signal();
        until(() -> wire.completed);
        assertFalse(wire.payloads.toString().contains("private"));
        assertTrue(wire.payloads.toString().contains("继续核对"));
        assertTrue(wire.payloads.toString().contains("最终回复"));
        assertEquals(true, ((Map<?, ?>) wire.payloads.getLast()).get("incomplete"));
    }

    @Test
    void processReplaysAfterCursorAndChecksRemoteTerminalBeforeDone() throws Exception {
        var run = running();
        var initial = page(run, 0, 50, null);
        var wire = new RecordingWire();
        var conn = process.new Connection(run, "owner", initial.through(), wire);
        conn.open();
        until(() -> wire.events.contains("snapshot"));
        var remote = progressWith(new AgentRunEventBroadcaster());
        var call = remote.startMcp("search_repository_text", run.toolToken());
        process.poll();
        until(() -> wire.events.contains("step"));
        call.completed(Map.of("matches", List.of("private")));
        jdbc.update("UPDATE pm_agent_run SET status='COMPLETED',result_text='最终回复' WHERE id=?",run.id());
        process.poll();
        until(() -> wire.completed);
        assertEquals("snapshot", wire.events.getFirst());
        assertEquals("done", wire.events.getLast());
        assertEquals(2, wire.events.stream().filter("step"::equals).count());
        assertTrue(wire.payloadText(wire.events.lastIndexOf("step")).contains("找到 1 处匹配"));
        assertEquals(page(run, 0, 50, null).through(), ((Map<?,?>) wire.payloads.getLast()).get("through"));
    }

    @Test
    void localNotificationPushesCommittedEventsAndRevocationClosesTheConnection() throws Exception {
        var run = running();
        var wire = new RecordingWire();
        process.new Connection(run, "owner", 0, wire).open();
        until(() -> wire.events.contains("step"));
        progress.summary(run, "attempt", "已取得公开结果");
        until(() -> wire.events.stream().filter("step"::equals).count() == 2);
        grants.put(1L,List.of("agent:view"));
        progress.summary(run, "attempt", "不能继续查看");
        until(() -> wire.completed);
        assertEquals("error", wire.events.getLast());
        assertFalse(wire.payloads.toString().contains("不能继续查看"));
        assertThrows(AccessDeniedException.class, () -> page(run,0,50,null));
    }

    @Test
    void lateAttemptAndTruncatedRecordsNeverCauseNewToolExecution() {
        var run = running();
        progress.summary(run, "wrong-attempt", "无法归属");
        assertEquals(1, page(run, 0, 50, null).steps().size());
        var call = progress.startMcp("search_repository_text", run.toolToken());
        jdbc.update("UPDATE pm_agent_run SET owner_token='different' WHERE id=?",run.id());
        assertDoesNotThrow(() -> call.failed(new RuntimeException("secret"), false));
        assertEquals(2, page(run, 0, 50, null).steps().size());
        assertNull(progress.description("私密 password=secret"));
        assertNull(progress.description("SELECT * FROM x"));
        assertNull(progress.description("正在读取 /var/log/app.log"));
        assertNull(progress.description("请运行 curl -H 'header'"));
        assertNull(progress.description("需要核对 192.0.2.8 的访问记录"));
        assertNull(progress.description("客户姓名：测试用户"));
        assertEquals("已核对两个时间段，继续排查。", progress.description("已核对两个时间段，继续排查。"));
        assertEquals(300, progress.description("公开".repeat(200)).length());
    }

    @Test
    void snapshotThenDeltaActivityDoneInOrderAndConnectionCompletes() {
        var agent = enabledAgent("owner");
        var turn = activeTurn(agent);
        var run = mapper.findRun(turn.run().id());
        // 预置一条已落库的工具活动（执行器对每个活动同时广播与落库）；ordinal 避开 created 事件的 1
        jdbc.update("INSERT INTO pm_agent_event(id,run_id,event_key,ordinal,kind,payload_json,actor,created_at) VALUES (?,?,?,2,'CHAT_ACTIVITY',?,'agent-runtime',NOW())",
                UUID.randomUUID().toString(), run.id(), "chat:x:activity:1", json.writeValueAsString(Map.of("kind", "TOOL", "label", "search_business_logs", "detail", "scheduled")));
        var wire = new RecordingWire();
        assertTrue(service.prepare(agent.id(), run.conversationId(), run.id(), "owner", wire));
        // snapshot：员工消息当前文本（进行中为空）、状态与已发生的活动
        assertEquals("snapshot", wire.events.getFirst());
        assertEquals(turn.assistantMessage().id(), ((Map<?, ?>) wire.payloads.getFirst()).get("messageId"));
        assertEquals("REPLYING", ((Map<?, ?>) wire.payloads.getFirst()).get("status"));
        assertTrue(wire.payloadText(0).contains("search_business_logs"), wire.payloadText(0));
        assertFalse(wire.completed);
        // 执行器广播：delta（整段快照）→ activity → done
        broadcaster.publish(run.id(), AgentRunEventBroadcaster.ChatEvent.delta(turn.assistantMessage().id(), "已核对 12 条"));
        broadcaster.publish(run.id(), AgentRunEventBroadcaster.ChatEvent.activity(turn.assistantMessage().id(), "TOOL", "search_business_logs", "scheduled"));
        broadcaster.publish(run.id(), AgentRunEventBroadcaster.ChatEvent.done(turn.assistantMessage().id(), "COMPLETED"));
        assertEquals(List.of("snapshot", "delta", "activity", "done"), wire.events);
        assertEquals("已核对 12 条", ((Map<?, ?>) wire.payloads.get(1)).get("text"));
        // activity 负载为嵌套结构：{messageId, activity:{kind,label,detail}}
        var activityPayload = (Map<?, ?>) wire.payloads.get(2);
        var nested = (Map<?, ?>) activityPayload.get("activity");
        assertEquals("TOOL", nested.get("kind"));
        assertEquals("search_business_logs", nested.get("label"));
        assertEquals("scheduled", nested.get("detail"));
        var donePayload = (Map<?, ?>) wire.payloads.get(3);
        assertEquals("COMPLETED", donePayload.get("status"));
        assertTrue(wire.completed, "done 后连接结束");
    }

    @Test
    void terminalRunAtConnectSendsSnapshotThenDoneImmediately() {
        var agent = enabledAgent("owner");
        var turn = activeTurn(agent);
        var run = mapper.findRun(turn.run().id());
        jdbc.update("UPDATE pm_agent_run SET status='COMPLETED',result_text='最终回复' WHERE id=?", run.id());
        jdbc.update("UPDATE pm_agent_message SET content='最终回复' WHERE id=?", turn.assistantMessage().id());
        var wire = new RecordingWire();
        assertTrue(service.prepare(agent.id(), run.conversationId(), run.id(), "owner", wire));
        assertEquals(List.of("snapshot", "done"), wire.events);
        assertEquals("最终回复", ((Map<?, ?>) wire.payloads.getFirst()).get("text"));
        assertEquals("COMPLETED", ((Map<?, ?>) wire.payloads.get(1)).get("status"));
        assertTrue(wire.completed);
    }

    @Test
    void heartbeatSynthesizesDoneForTerminalRunWithoutLocalPublisher() {
        var agent = enabledAgent("owner");
        var turn = activeTurn(agent);
        var run = mapper.findRun(turn.run().id());
        // 本实例有发布者（执行器在线）：终态也由执行器发 done，心跳只发注释行
        var localWire = new RecordingWire();
        var localConnection = service.connect(localWire, run);
        assertEquals("snapshot", localWire.events.getFirst());
        broadcaster.executing(run.id(), true);
        jdbc.update("UPDATE pm_agent_run SET status='FAILED',error_message='CLI 失败' WHERE id=?", run.id());
        localConnection.heartbeat();
        assertTrue(localWire.comments.contains("ping"));
        assertFalse(localWire.events.contains("done"), "本地执行器在线时由执行器发 done");
        // 本实例无发布者 + 运行终态 → 心跳合成 done 并结束（跨实例兜底：执行器在另一实例）
        broadcaster.executing(run.id(), false);
        jdbc.update("UPDATE pm_agent_run SET status='RUNNING' WHERE id=?", run.id());
        var wire = new RecordingWire();
        var connection = service.connect(wire, run);
        assertEquals("snapshot", wire.events.getFirst());
        assertFalse(wire.completed);
        jdbc.update("UPDATE pm_agent_run SET status='FAILED',error_message='CLI 失败' WHERE id=?", run.id());
        connection.heartbeat();
        assertTrue(wire.comments.contains("ping"), "心跳先发注释行");
        assertEquals("done", wire.events.getLast());
        assertEquals("FAILED", ((Map<?, ?>) wire.payloads.getLast()).get("status"));
        assertTrue(wire.completed);
    }

    @Test
    void noActiveTurnEndsConnectionImmediatelyWithoutHoldingItOpen() {
        var agent = enabledAgent("owner");
        var conversation = conversations.create(agent.id(), new AgentConversationCreateRequest("空会话"), "owner");
        var wire = new RecordingWire();
        assertFalse(service.prepare(agent.id(), conversation.id(), null, "owner", wire));
        assertTrue(wire.completed);
        assertTrue(wire.events.isEmpty());
    }

    @Test
    void visibilityAndPermissionAreEnforcedBeforeStream() {
        var agent = enabledAgent("owner");
        var turn = activeTurn(agent);
        var run = mapper.findRun(turn.run().id());
        // 无 agent:task:view 的用户：权限拒绝（403 语义）
        grants.put(3L, List.of("agent:view"));
        assertThrows(org.springframework.security.access.AccessDeniedException.class,
                () -> service.prepare(agent.id(), run.conversationId(), run.id(), "third", new RecordingWire()));
        grants.put(3L, List.of("agent:view", "agent:task:view"));
        // 有查看权限但非会话创建人、非归属人、非管理员：可见性拒绝（403 语义）
        assertThrows(AccessDeniedException.class,
                () -> service.prepare(agent.id(), run.conversationId(), run.id(), "third", new RecordingWire()));
        // 归属人（兼创建人）可订阅；员工归属人即使非创建人也可看（管理需要）
        var wire = new RecordingWire();
        assertTrue(service.prepare(agent.id(), run.conversationId(), run.id(), "owner", wire));
        assertEquals("snapshot", wire.events.getFirst());
        // 他人会话的 runId 不能跨会话订阅
        var otherConversation = conversations.create(agent.id(), new AgentConversationCreateRequest("另一会话"), "owner");
        assertThrows(IllegalArgumentException.class,
                () -> service.prepare(agent.id(), otherConversation.id(), run.id(), "owner", new RecordingWire()));
    }

    @Test
    void broadcasterSwallowsSubscriberFailuresAndTracksLocalPublishers() {
        var bad = new java.util.concurrent.atomic.AtomicBoolean();
        var received = new ArrayList<AgentRunEventBroadcaster.ChatEvent>();
        try (var subscription = broadcaster.subscribe("run-x", event -> {
            if (bad.compareAndSet(false, true)) throw new IllegalStateException("订阅方连接已断");
            received.add(event);
        })) {
            assertDoesNotThrow(() -> broadcaster.publish("run-x", AgentRunEventBroadcaster.ChatEvent.delta("m", "t")));
        }
        // 异常订阅方已被移除；发布失败不影响执行
        broadcaster.publish("run-x", AgentRunEventBroadcaster.ChatEvent.done("m", "COMPLETED"));
        assertTrue(received.isEmpty());
        assertFalse(broadcaster.isExecutingLocally("run-x"));
        broadcaster.executing("run-x", true);
        assertTrue(broadcaster.isExecutingLocally("run-x"));
        broadcaster.executing("run-x", false);
        assertFalse(broadcaster.isExecutingLocally("run-x"));
    }
}
