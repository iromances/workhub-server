package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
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
        var cryptoProperties = new cn.aslight.workhub.config.PaymentProperties();
        cryptoProperties.setMasterKey("test-master-key");
        var interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(new DataSourceTransactionManager(dataSource));
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var workbenchProxy = new ProxyFactory(new AgentWorkbenchService(mapper, access, providers,
                new cn.aslight.workhub.service.payment.PaymentCryptoService(cryptoProperties), json, clock));
        workbenchProxy.addAdvice(interceptor);
        workbench = (AgentWorkbenchService) workbenchProxy.getProxy();
        var conversationProxy = new ProxyFactory(new AgentConversationService(mapper, access, workbench,
                new AgentReportService(sessions.getMapper(cn.aslight.workhub.dao.agent.AgentReportMapper.class), json),
                sessions.getMapper(cn.aslight.workhub.dao.agent.AgentMonitorRunMapper.class), json, clock));
        conversationProxy.addAdvice(interceptor);
        conversations = (AgentConversationService) conversationProxy.getProxy();
        broadcaster = new AgentRunEventBroadcaster();
        service = new AgentChatStreamService(mapper, access, broadcaster);
    }

    @AfterEach
    void close() throws Exception {
        service.close();
        keepAlive.close();
    }

    /** 记录型传输：按序记录事件名与负载，模拟连接生命周期。 */
    private static final class RecordingWire implements AgentChatStreamService.Wire {
        final List<String> events = new ArrayList<>();
        final List<Object> payloads = new ArrayList<>();
        final List<String> comments = new ArrayList<>();
        boolean completed;

        @Override public boolean event(String name, Object payload) {
            events.add(name);
            payloads.add(payload);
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
                "按职责回答", 1L, "first-model", List.of(new AgentScope("BL000012", "TEST")), 20, 60, 1), null), user);
        return workbench.setEnabled(agent.id(), agent.version(), true, "owner");
    }

    private AgentConversationTurnResponse activeTurn(AgentDefinitionResponse agent) {
        var conversation = conversations.create(agent.id(), new AgentConversationCreateRequest("今日巡检"), "owner");
        return conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest("看下今早的账务差异", "k1"), "owner");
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
