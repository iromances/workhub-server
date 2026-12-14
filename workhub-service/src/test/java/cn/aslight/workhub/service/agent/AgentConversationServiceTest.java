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
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.Function;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 用真实迁移、生产 Mapper 与事务验证会话一致性（REQ-5e0a9e11 T-02）；不连接业务数据库或调用 AI。 */
class AgentConversationServiceTest {
    private final ObjectMapper json = new ObjectMapper();
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-28T09:00:00Z"), ZoneOffset.UTC);
    private Connection keepAlive;
    private JdbcTemplate jdbc;
    private AgentMapper mapper;
    private AgentWorkbenchService workbench;
    private AgentConversationService service;
    private BusinessLineMapper lines;
    private AiProviderConfigEntity provider;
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
        // owner：管理员口径；other：普通用户（无 manage/assign，体现 REQ-5e0a9e11 的人人可用口径）；third：仅只读
        grants.put(1L, List.of("agent:view", "agent:manage", "agent:task:assign", "agent:task:view", "agent:task:operate"));
        grants.put(2L, List.of("agent:view", "agent:task:view", "agent:task:operate"));
        grants.put(3L, List.of("agent:view", "agent:task:view"));
        when(permissions.permissionCodes(anyLong())).thenAnswer(invocation -> grants.get(invocation.getArgument(0)));
        lines = mock(BusinessLineMapper.class);
        var line = new BusinessLineEntity();
        line.setBusinessLineCode("BL000012");
        line.setEnabled(true);
        line.setSupportedEnvironments("TEST,PROD");
        when(lines.findByCode("BL000012")).thenReturn(line);
        var access = new AgentAccessService(permissions, lines, mapper, json);
        var providers = mock(AiProviderConfigService.class);
        provider = new AiProviderConfigEntity();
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
        service = (AgentConversationService) conversationProxy.getProxy();
    }

    @AfterEach
    void close() throws Exception {
        keepAlive.close();
    }

    @Test
    void sendCreatesTurnIdempotentlyAndSynthesizesAssistantStatus() {
        var agent = enabledAgent("owner");
        var conversation = service.create(agent.id(), new AgentConversationCreateRequest("今日巡检"), "owner");
        var turn = service.send(agent.id(), conversation.id(), send("看下今早的账务差异", "req-1"), "owner");
        assertEquals("看下今早的账务差异", turn.userMessage().content());
        assertEquals("USER", turn.userMessage().role());
        assertEquals("", turn.assistantMessage().content());
        assertEquals("QUEUED", turn.run().status());
        var run = mapper.findRun(turn.run().id());
        assertNull(run.toolToken(), "排队中的轮次尚未签发工具令牌");
        assertEquals(conversation.id(), run.conversationId());
        assertEquals(turn.assistantMessage().id(), run.messageId());
        assertTrue(run.triggerKey().startsWith("chat:"), run.triggerKey());
        // 重复 requestKey 幂等：返回同一结果，不产生新消息或运行
        var repeated = service.send(agent.id(), conversation.id(), send("看下今早的账务差异", "req-1"), "owner");
        assertEquals(turn.run().id(), repeated.run().id());
        assertEquals(turn.userMessage().id(), repeated.userMessage().id());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_message", Integer.class));
        assertEquals(1, mapper.countRunsByAgent(run.agentId()));
        // 同 requestKey 不同内容被拒绝
        assertThrows(IllegalArgumentException.class, () ->
                service.send(agent.id(), conversation.id(), send("换一个问题", "req-1"), "owner"));
        // 员工消息状态按运行合成
        var detail = service.detail(agent.id(), conversation.id(), null, 20, "owner");
        assertEquals(2, detail.messages().items().size());
        var assistantView = detail.messages().items().getFirst();
        assertEquals("ASSISTANT", assistantView.role());
        assertEquals("REPLYING", assistantView.status());
        assertFalse(assistantView.retryAllowed());
        jdbc.update("UPDATE pm_agent_run SET status='WAITING_RESOURCE' WHERE id=?", turn.run().id());
        assertEquals("INTERRUPTED", service.detail(agent.id(), conversation.id(), null, 20, "owner")
                .messages().items().getFirst().status());
        // 审计不落正文全文，只落长度与 requestKey
        var payload = jdbc.queryForObject("SELECT payload_json FROM pm_agent_audit WHERE object_type='CONVERSATION' AND action='SEND'",
                String.class);
        assertFalse(payload.contains("账务差异"), payload);
        assertTrue(payload.contains("req-1") && payload.contains("contentLength"), payload);
    }

    @Test
    void concurrentSendsWithSameRequestKeyCreateOneTurn() throws Exception {
        var agent = enabledAgent("owner");
        var conversation = service.create(agent.id(), null, "owner");
        try (var pool = Executors.newFixedThreadPool(6)) {
            List<Future<AgentConversationTurnResponse>> futures = new ArrayList<>();
            for (int i = 0; i < 12; i++) futures.add(pool.submit(() ->
                    service.send(agent.id(), conversation.id(), send("相同内容", "same-key"), "owner")));
            Set<String> runIds = new HashSet<>();
            for (var future : futures) runIds.add(future.get(20, TimeUnit.SECONDS).run().id());
            assertEquals(1, runIds.size());
        }
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_message", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_run", Integer.class));
    }

    @Test
    void activeTurnQueuesNewMessagesInSameConversationAndPreservesIdempotency() {
        var agent = enabledAgent("owner");
        var first = service.create(agent.id(), new AgentConversationCreateRequest("第一会话"), "owner");
        var turn1 = service.send(agent.id(), first.id(), send("先处理这个", "k1"), "owner");
        // REQ-a94537c5：同一会话有进行中轮次时继续发送进入排队，而不是拒绝
        var turn2 = service.send(agent.id(), first.id(), send("再来一条", "k2"), "owner");
        assertEquals("QUEUED", turn2.run().status());
        assertNotEquals(turn1.run().id(), turn2.run().id());
        assertEquals(turn1.assistantMessage().ordinal() + 2, turn2.assistantMessage().ordinal());
        // 后续消息已排队后，旧 requestKey 幂等重放仍须返回第一轮，不能误取最新一条
        var replayFirst = service.send(agent.id(), first.id(), send("先处理这个", "k1"), "owner");
        assertEquals(turn1.run().id(), replayFirst.run().id());
        assertEquals(turn1.assistantMessage().id(), replayFirst.assistantMessage().id());
        // 会话的活跃轮次与排队顺序以第一条为先
        assertEquals(turn1.run().id(), mapper.findActiveRunByConversation(first.id()).id());
        assertEquals(List.of(turn1.run().id(), turn2.run().id()), mapper.findQueuedRunIds());
        // 同一员工的其他会话同样排队
        var second = service.create(agent.id(), new AgentConversationCreateRequest("第二会话"), "owner");
        var turn3 = service.send(agent.id(), second.id(), send("另一个会话的问题", "k3"), "owner");
        assertEquals("QUEUED", turn3.run().status());
        assertEquals(3, mapper.countActiveRuns(agent.id()));
        // 存在排队中的轮次时仍禁止删除会话
        assertThrows(IllegalArgumentException.class, () -> service.delete(agent.id(), first.id(), first.version(), "owner"));
        // 队列中第二条可直接取消，不影响第一条
        assertEquals("CANCELLED", workbench.cancel(agent.id(), turn2.run().id(), turn2.run().version(), "owner").status());
        assertEquals(turn1.run().id(), mapper.findActiveRunByConversation(first.id()).id());
    }

    @Test
    void retryOnlyAppliesToLastFailedOrCancelledAssistantMessage() {
        var agent = enabledAgent("owner");
        var conversation = service.create(agent.id(), null, "owner");
        var firstTurn = service.send(agent.id(), conversation.id(), send("第一轮问题", "k1"), "owner");
        jdbc.update("UPDATE pm_agent_run SET status='FAILED' WHERE id=?", firstTurn.run().id());
        var assistantId = service.detail(agent.id(), conversation.id(), null, 20, "owner").messages().items().getFirst().id();
        var failedView = service.detail(agent.id(), conversation.id(), null, 20, "owner").messages().items().getFirst();
        assertEquals("FAILED", failedView.status());
        assertTrue(failedView.retryAllowed());
        // 对用户消息重发被拒绝
        assertThrows(IllegalArgumentException.class, () ->
                service.retry(agent.id(), conversation.id(), firstTurn.userMessage().id(), retry("r0"), "owner"));
        // 重发生成新运行，原消息不变
        var retried = service.retry(agent.id(), conversation.id(), assistantId, retry("r1"), "owner");
        assertNotEquals(firstTurn.run().id(), retried.run().id());
        assertEquals(assistantId, retried.assistantMessage().id());
        assertEquals("QUEUED", retried.run().status());
        assertEquals(firstTurn.userMessage().id(), retried.userMessage().id());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_message", Integer.class));
        // 重复 requestKey 幂等：返回同一运行
        var repeated = service.retry(agent.id(), conversation.id(), assistantId, retry("r1"), "owner");
        assertEquals(retried.run().id(), repeated.run().id());
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_run", Integer.class));
        // 非终态不能重发（当前为排队中的新运行）
        var active = assertThrows(IllegalArgumentException.class, () ->
                service.retry(agent.id(), conversation.id(), assistantId, retry("r2"), "owner"));
        assertTrue(active.getMessage().contains("不能重发"));
        // 已停止状态可重发，状态合成为 STOPPED 且 retryAllowed
        jdbc.update("UPDATE pm_agent_run SET status='CANCELLED' WHERE id=?", retried.run().id());
        var view = service.detail(agent.id(), conversation.id(), null, 20, "owner").messages().items().getFirst();
        assertEquals("STOPPED", view.status());
        assertTrue(view.retryAllowed());
        var third = service.retry(agent.id(), conversation.id(), assistantId, retry("r3"), "owner");
        jdbc.update("UPDATE pm_agent_run SET status='COMPLETED',result_text='第一轮回复' WHERE id=?", third.run().id());
        // 非最后一条不能重发：结束本轮后发送第二轮，再对第一轮的员工消息重发被拒绝
        service.send(agent.id(), conversation.id(), send("第二轮问题", "k2"), "owner");
        var detail = service.detail(agent.id(), conversation.id(), null, 20, "owner").messages().items();
        // 倒序：最后一条是第二轮的员工消息，get(2) 是第一轮的员工消息
        assertEquals(4, detail.size());
        var notLast = detail.get(2);
        assertEquals("ASSISTANT", notLast.role());
        jdbc.update("UPDATE pm_agent_run SET status='FAILED' WHERE id=?", notLast.runId());
        var stale = assertThrows(IllegalArgumentException.class, () ->
                service.retry(agent.id(), conversation.id(), notLast.id(), retry("r4"), "owner"));
        assertTrue(stale.getMessage().contains("最后一条"));
        // 审计按实际重发次数落库（幂等重复不重复记）
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_audit WHERE object_type='CONVERSATION' AND action='RETRY'", Integer.class));
    }

    @Test
    void deletionProtectsActiveTurnAndCascadesMessagesRunsAndEvents() {
        var agent = enabledAgent("owner");
        var conversation = service.create(agent.id(), null, "owner");
        var turn = service.send(agent.id(), conversation.id(), send("将被删除的轮次", "k1"), "owner");
        var other = service.create(agent.id(), null, "owner");
        var protectedDelete = assertThrows(IllegalArgumentException.class, () ->
                service.delete(agent.id(), conversation.id(), 0, "owner"));
        assertTrue(protectedDelete.getMessage().contains("进行中"));
        jdbc.update("UPDATE pm_agent_run SET status='COMPLETED',result_text='回复' WHERE id=?", turn.run().id());
        service.delete(agent.id(), conversation.id(), 0, "owner");
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_conversation", Integer.class), "同一员工的其他会话不受影响");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_message", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_run WHERE conversation_id=?", Integer.class, conversation.id()));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_event WHERE run_id=?", Integer.class, turn.run().id()));
        assertNotNull(mapper.findConversation(other.id()));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_audit WHERE object_type='CONVERSATION' AND action='DELETE'", Integer.class));
        // 删除后再查会话与消息：均不可见
        assertThrows(IllegalArgumentException.class, () -> service.detail(agent.id(), conversation.id(), null, 20, "owner"));
    }

    /** 删除会话须回传乐观锁版本：列表与详情都要给出，界面据此带最新版本删除。 */
    @Test
    void listAndDetailExposeConversationVersionForDelete() {
        var agent = enabledAgent("owner");
        var conversation = service.create(agent.id(), new AgentConversationCreateRequest("带版本的会话"), "owner");
        assertEquals(0, conversation.version());
        assertEquals(0, service.list(agent.id(), null, 1, 20, "owner").items().getFirst().version());
        // 首轮结束绑定原生会话、员工配置变更后的下一轮都会递增版本
        jdbc.update("UPDATE pm_agent_conversation SET version=version+1 WHERE id=?", conversation.id());
        assertEquals(1, service.detail(agent.id(), conversation.id(), null, 20, "owner").version());
        assertEquals(1, service.list(agent.id(), null, 1, 20, "owner").items().getFirst().version());
        var stale = assertThrows(IllegalStateException.class, () -> service.delete(agent.id(), conversation.id(), 0, "owner"));
        assertEquals("版本已变化，请刷新后重试", stale.getMessage());
        service.delete(agent.id(), conversation.id(), 1, "owner");
        assertEquals(0, service.list(agent.id(), null, 1, 20, "owner").total());
    }

    @Test
    void creationRelaxesToAgentViewAndConversationsStayIsolated() {
        // 普通用户（无 agent:manage/assign）可创建归属自己的员工；REQ-5e0a9e11 T-04 起归属人也可启停自己的员工
        var own = workbench.create(new AgentSaveRequest(null, config("我的员工"), null), "other");
        assertEquals("other", own.ownerName());
        var enabledOther = workbench.setEnabled(own.id(), own.version(), true, "other");
        var conversation = service.create(enabledOther.id(), null, "other");
        var turn = service.send(enabledOther.id(), conversation.id(), send("自己的问题", "k1"), "other");
        assertEquals("other", mapper.findRun(turn.run().id()).requestedBy());
        jdbc.update("UPDATE pm_agent_run SET status='COMPLETED',result_text='回复' WHERE id=?", turn.run().id());
        // 员工列表按归属过滤；无归属且无管理权限的访问被拒绝
        var owners = workbench.create(new AgentSaveRequest(null, config("管理员的员工"), null), "owner");
        workbench.setEnabled(owners.id(), owners.version(), true, "owner");
        assertEquals(1, workbench.list("other", 1, 20).total());
        assertEquals(2, workbench.list("owner", 1, 20).total());
        assertThrows(AccessDeniedException.class, () -> workbench.detail(enabledOther.id(), "third"));
        assertThrows(AccessDeniedException.class, () -> service.list(enabledOther.id(), null, 1, 20, "third"));
        assertThrows(AccessDeniedException.class, () -> service.detail(enabledOther.id(), conversation.id(), null, 20, "third"));
        assertThrows(AccessDeniedException.class, () ->
                service.send(enabledOther.id(), conversation.id(), send("越权消息", "kx"), "third"));
        // 会话可见性：员工归属人与 agent:manage 都可看该员工全部会话（Design §3 管理需要；默认过滤仅约束无归属无管理权的访问者）
        var ownerConversation = service.create(enabledOther.id(), new AgentConversationCreateRequest("管理员建"), "owner");
        assertEquals(2, service.list(enabledOther.id(), null, 1, 20, "owner").total());
        assertEquals(2, service.list(enabledOther.id(), null, 1, 20, "other").total());
        assertEquals(1, service.list(enabledOther.id(), "管理员", 1, 20, "owner").total());
        assertEquals(0, service.list(enabledOther.id(), "不存在的关键词", 1, 20, "owner").total());
        // 会话删除权限：创建人可删自己的；非创建人且无 agent:manage 时不能删他人会话
        service.delete(enabledOther.id(), conversation.id(), 0, "other");
        assertThrows(AccessDeniedException.class, () -> service.delete(enabledOther.id(), ownerConversation.id(), 0, "other"));
    }

    @Test
    void deleteAgentCascadesConversationsMessagesAndDeliverablesWithAudit() {
        var agent = enabledAgent("owner");
        var conversation = service.create(agent.id(), null, "owner");
        var turn = service.send(agent.id(), conversation.id(), send("随员工删除", "k1"), "owner");
        jdbc.update("UPDATE pm_agent_run SET status='COMPLETED',result_text='回复' WHERE id=?", turn.run().id());
        jdbc.update("INSERT INTO pm_agent_deliverable(id,agent_id,run_id,message_id,filename,content_type,size_bytes,sha256,description,content,created_by,created_at) "
                        + "VALUES ('del-1',?,?,?,?, 'text/plain', 3, ?, NULL, X'616263', 'owner', NOW())",
                agent.id(), turn.run().id(), turn.assistantMessage().id(), "note.txt", "a".repeat(64));
        var disabled = workbench.setEnabled(agent.id(), agent.version(), false, "owner");
        workbench.deleteAgent(agent.id(), disabled.version(), "owner");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_conversation", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_message", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_deliverable", Integer.class));
        var payload = jdbc.queryForObject("SELECT payload_json FROM pm_agent_audit WHERE object_type='AGENT' AND action='DELETE'", String.class);
        assertTrue(payload.contains("deletedConversations") && payload.contains("deletedMessages") && payload.contains("deletedDeliverables"), payload);
        assertTrue(payload.contains("\"deletedConversations\":1"), payload);
    }

    @Test
    void messageDetailCarriesDeliverablesOfTheTurnRun() {
        var agent = enabledAgent("owner");
        var conversation = service.create(agent.id(), null, "owner");
        var turn = service.send(agent.id(), conversation.id(), send("出一份巡检报告", "k1"), "owner");
        jdbc.update("UPDATE pm_agent_run SET status='COMPLETED',result_text='回复' WHERE id=?", turn.run().id());
        // REQ-5e0a9e11 T-15：交付物经 finishChat 回填 message_id 后随消息 DTO 交付（前端契约字段）
        jdbc.update("INSERT INTO pm_agent_deliverable(id,agent_id,run_id,message_id,filename,content_type,size_bytes,sha256,description,content,created_by,created_at) "
                        + "VALUES ('del-1',?,?,?, 'report.html', 'text/html', 12, ?, '巡检报告', X'616263', 'owner', '2026-11-28 10:00:00')",
                agent.id(), turn.run().id(), turn.assistantMessage().id(), "a".repeat(64));
        var detail = service.detail(agent.id(), conversation.id(), null, 20, "owner");
        var assistantView = detail.messages().items().getFirst();
        assertEquals("ASSISTANT", assistantView.role());
        assertEquals(1, assistantView.deliverables().size());
        var deliverable = assistantView.deliverables().getFirst();
        assertEquals("del-1", deliverable.id());
        assertEquals("report.html", deliverable.filename());
        assertEquals("text/html", deliverable.contentType());
        assertEquals(12, deliverable.sizeBytes());
        assertEquals("巡检报告", deliverable.description());
        assertEquals(turn.run().id(), deliverable.runId());
        assertEquals(turn.assistantMessage().id(), deliverable.messageId());
        assertNotNull(deliverable.createdAt());
        // 用户消息不携带附件
        var userView = detail.messages().items().get(1);
        assertEquals("USER", userView.role());
        assertTrue(userView.deliverables().isEmpty());
        // 无交付物关联的运行消息保持空数组
        var second = service.send(agent.id(), conversation.id(), send("第二轮", "k2"), "owner");
        jdbc.update("UPDATE pm_agent_run SET status='COMPLETED',result_text='回复二' WHERE id=?", second.run().id());
        assertEquals(0, service.detail(agent.id(), conversation.id(), null, 20, "owner")
                .messages().items().getFirst().deliverables().size());
    }

    @Test
    void turnSpecificationSnapshotCarriesMessageAndScopes() {
        var agent = enabledAgent("owner");
        var conversation = service.create(agent.id(), null, "owner");
        var turn = service.send(agent.id(), conversation.id(), send("用户消息成为目标", "k1"), "owner");
        var run = mapper.findRun(turn.run().id());
        var specification = json.readValue(run.specificationJson(), AgentRunSpec.class);
        assertEquals("用户消息成为目标", specification.objective());
        assertEquals(List.of(new AgentScope("BL000012", "TEST")), specification.scopes());
        var configuration = json.readValue(run.configurationJson(), AgentConfiguration.class);
        assertEquals("first-model", configuration.model());
        assertEquals("owner", run.requestedBy());
        // 未限定范围的员工：对话轮次范围回落到全部启用业务线及其环境
        var enabledLine = lines.findByCode("BL000012");
        when(lines.findAll(null)).thenReturn(List.of(enabledLine));
        jdbc.update("UPDATE pm_agent_definition SET configuration_json=? WHERE id=?",
                json.writeValueAsString(new AgentConfiguration("不限范围", "职责", 1L, null, List.of(), 20, 60, 1)), agent.id());
        jdbc.update("UPDATE pm_agent_run SET status='COMPLETED',result_text='done' WHERE id=?", run.id());
        var second = service.send(agent.id(), conversation.id(), send("第二轮", "k2"), "owner");
        var secondSpecification = json.readValue(mapper.findRun(second.run().id()).specificationJson(), AgentRunSpec.class);
        assertEquals(List.of(new AgentScope("BL000012", "TEST"), new AgentScope("BL000012", "PROD")), secondSpecification.scopes());
    }

    @Test
    void disabledAgentRejectsConversationCreationAndSend() {
        var agent = workbench.create(new AgentSaveRequest(null, config("未启用"), null), "owner");
        assertThrows(IllegalArgumentException.class, () -> service.create(agent.id(), null, "owner"));
        var enabled = workbench.setEnabled(agent.id(), agent.version(), true, "owner");
        var conversation = service.create(enabled.id(), null, "owner");
        var disabled = workbench.setEnabled(enabled.id(), enabled.version(), false, "owner");
        assertThrows(IllegalArgumentException.class, () -> service.create(disabled.id(), null, "owner"));
        assertThrows(IllegalArgumentException.class, () ->
                service.send(disabled.id(), conversation.id(), send("停用后发送", "k1"), "owner"));
    }

    /** 系统发起的轮次（REQ-c051a911）：平台建会话并写入首条消息；定时每次新开会话，需求开发按关联对象复用会话。 */
    @Test
    void systemTurnsCreateSourceConversationsAndReuseThemByReference() {
        var agent = enabledAgent("owner");
        var first = service.startSystemTurn(agent.id(), AgentConversationEntity.SCHEDULE, null, "定时执行", "巡检指令", "owner");
        assertEquals("QUEUED", first.run().status());
        jdbc.update("UPDATE pm_agent_run SET status='COMPLETED',result_text='回复' WHERE id=?", first.run().id());
        var second = service.startSystemTurn(agent.id(), AgentConversationEntity.SCHEDULE, null, "定时执行", "巡检指令", "owner");
        assertNotEquals(first.conversationId(), second.conversationId(), "定时每次新开会话");
        jdbc.update("UPDATE pm_agent_run SET status='COMPLETED',result_text='回复' WHERE id=?", second.run().id());

        var dev = service.startSystemTurn(agent.id(), AgentConversationEntity.INTAKE_DEV, "277", "需求 AI 开发", "开发指令", "owner");
        assertEquals("277", mapper.findConversation(dev.conversationId()).sourceRef());
        jdbc.update("UPDATE pm_agent_run SET status='FAILED' WHERE id=?", dev.run().id());
        var retried = service.startSystemTurn(agent.id(), AgentConversationEntity.INTAKE_DEV, "277", "需求 AI 开发", "开发指令", "owner");
        assertEquals(dev.conversationId(), retried.conversationId(), "重试在同一会话追加消息");

        var detail = service.detail(agent.id(), dev.conversationId(), null, 20, "owner");
        assertEquals("INTAKE_DEV", detail.source());
        assertEquals(4, detail.messages().items().size());
        assertEquals("USER", detail.messages().items().get(1).role());
        assertEquals("开发指令", detail.messages().items().get(1).content());
        assertEquals("SCHEDULE", service.list(agent.id(), null, 1, 20, "owner").items().stream()
                .filter(item -> item.id().equals(first.conversationId())).findFirst().orElseThrow().source());
        // 人工会话的来源是 USER；未知来源与人工来源不能由系统发起
        assertEquals("USER", service.create(agent.id(), null, "owner").source());
        assertThrows(IllegalArgumentException.class, () ->
                service.startSystemTurn(agent.id(), "UNKNOWN", "x", "标题", "内容", "owner"));
        assertThrows(IllegalArgumentException.class, () ->
                service.startSystemTurn(agent.id(), AgentConversationEntity.USER, null, "标题", "内容", "owner"));
    }

    /** 消息上的报告卡片标记：本轮提交过正式报告时 reportAvailable=true。 */
    @Test
    void assistantMessageExposesReportCardFlag() {
        var agent = enabledAgent("owner");
        var conversation = service.create(agent.id(), null, "owner");
        var turn = service.send(agent.id(), conversation.id(), send("出一份报告", "k1"), "owner");
        assertFalse(service.detail(agent.id(), conversation.id(), null, 20, "owner").messages().items().getFirst().reportAvailable());
        jdbc.update("UPDATE pm_agent_run SET status='COMPLETED',result_text='报告已提交' WHERE id=?", turn.run().id());
        jdbc.update("INSERT INTO pm_agent_report(id,run_id,agent_id,schema_version,report_type,title,conclusion,assessment,scope_json,limitations_json,payload_hash,created_at) "
                        + "VALUES (?,?,?,2,'GENERAL','报告','结论','ISSUES_FOUND','{}','[]','h',NOW())",
                java.util.UUID.randomUUID().toString(), turn.run().id(), agent.id());
        var view = service.detail(agent.id(), conversation.id(), null, 20, "owner").messages().items().getFirst();
        assertTrue(view.reportAvailable());
        assertEquals("COMPLETED", view.status());
    }

    /** 排队中的轮次可直接停止：状态合成为 STOPPED 且可重发；轮次不属于该员工时拒绝。 */
    @Test
    void queuedTurnCanBeStoppedFromWorkbench() {
        var agent = enabledAgent("owner");
        var conversation = service.create(agent.id(), null, "owner");
        var turn = service.send(agent.id(), conversation.id(), send("排队中", "k1"), "owner");
        assertEquals("CANCELLED", workbench.cancel(agent.id(), turn.run().id(), turn.run().version(), "owner").status());
        var view = service.detail(agent.id(), conversation.id(), null, 20, "owner").messages().items().getFirst();
        assertEquals("STOPPED", view.status());
        assertTrue(view.retryAllowed());
        assertThrows(IllegalArgumentException.class, () -> workbench.cancel("another-agent", turn.run().id(), 0, "owner"));
    }

    /** REQ-a94537c5：CLI 接入支持按会话覆盖模型与推理档位，入队时快照到轮次；清空后回落默认；不破坏删除版本号。 */
    @Test
    void cliConversationOverridesModelAndReasoningInRunSnapshot() {
        provider.setChannelType("CLI");
        provider.setCliType("ZCODE");
        provider.setDefaultModel("new-provider/glm-5.3");
        provider.setDefaultReasoningLevel("medium");
        var agent = enabledAgent("owner");

        // 新建会话时可带初始模型与推理档位
        var created = service.create(agent.id(), new AgentConversationCreateRequest("选模型会话", "new-provider/glm-5.4", "high"), "owner");
        assertEquals("new-provider/glm-5.4", created.model());
        assertEquals("high", created.reasoningLevel());
        var first = service.send(agent.id(), created.id(), send("第一条", "m1"), "owner");
        var firstRun = mapper.findRun(first.run().id());
        assertEquals("new-provider/glm-5.4", json.readValue(firstRun.configurationJson(), AgentConfiguration.class).model());
        assertEquals("high", json.readValue(firstRun.specificationJson(), AgentRunSpec.class).reasoningLevel());

        // 对话进行中可随时修改：仅影响之后新发送的消息，不改已排队轮次的快照，也不改变删除用 version
        var updated = service.updateModel(agent.id(), created.id(), new AgentConversationModelRequest("new-provider/glm-5.3", "low"), "owner");
        assertEquals("new-provider/glm-5.3", updated.model());
        assertEquals("low", updated.reasoningLevel());
        assertEquals(created.version(), updated.version());
        var second = service.send(agent.id(), created.id(), send("第二条", "m2"), "owner");
        var secondRun = mapper.findRun(second.run().id());
        assertEquals("new-provider/glm-5.3", json.readValue(secondRun.configurationJson(), AgentConfiguration.class).model());
        assertEquals("low", json.readValue(secondRun.specificationJson(), AgentRunSpec.class).reasoningLevel());
        // 第一轮快照保持原值
        assertEquals("new-provider/glm-5.4", json.readValue(mapper.findRun(first.run().id()).configurationJson(), AgentConfiguration.class).model());

        // 清空覆盖：恢复员工配置的模型与接入默认推理档位
        var reset = service.updateModel(agent.id(), created.id(), new AgentConversationModelRequest("  ", ""), "owner");
        assertNull(reset.model());
        assertNull(reset.reasoningLevel());
        var third = service.send(agent.id(), created.id(), send("第三条", "m3"), "owner");
        var thirdRun = mapper.findRun(third.run().id());
        assertEquals("first-model", json.readValue(thirdRun.configurationJson(), AgentConfiguration.class).model());
        assertEquals("medium", json.readValue(thirdRun.specificationJson(), AgentRunSpec.class).reasoningLevel());

        // 非法格式被拒绝；只读或越权账号被拒绝
        assertThrows(IllegalArgumentException.class, () ->
                service.updateModel(agent.id(), created.id(), new AgentConversationModelRequest("bad model$1", "high"), "owner"));
        assertThrows(AccessDeniedException.class, () ->
                service.updateModel(agent.id(), created.id(), new AgentConversationModelRequest("new-provider/glm-5.4", "high"), "third"));
        // 审计留痕
        assertEquals(2, jdbc.queryForObject("SELECT COUNT(*) FROM pm_agent_audit WHERE object_type='CONVERSATION' AND action='UPDATE_MODEL'", Integer.class));
        // 删除用旧版本号依然有效
        jdbc.update("UPDATE pm_agent_run SET status='COMPLETED' WHERE conversation_id=?", created.id());
        service.delete(agent.id(), created.id(), created.version(), "owner");
    }

    /** REQ-a94537c5：API 接入拒绝设置会话级模型或推理覆盖，入队也忽略任何遗留覆盖值。 */
    @Test
    void apiConversationRejectsModelOverrideAndIgnoresLegacyValues() {
        var agent = enabledAgent("owner");
        var conversation = service.create(agent.id(), new AgentConversationCreateRequest("API 会话"), "owner");
        assertNull(conversation.model());
        assertNull(conversation.reasoningLevel());
        var error = assertThrows(IllegalArgumentException.class, () ->
                service.updateModel(agent.id(), conversation.id(), new AgentConversationModelRequest("other-model", "high"), "owner"));
        assertTrue(error.getMessage().contains("CLI"));
        assertThrows(IllegalArgumentException.class, () ->
                service.create(agent.id(), new AgentConversationCreateRequest("带覆盖", "other-model", null), "owner"));
        // 即使库里已有遗留覆盖值，API 接入入队也忽略且可清空
        jdbc.update("UPDATE pm_agent_conversation SET model='legacy-model',reasoning_level='high' WHERE id=?", conversation.id());
        var turn = service.send(agent.id(), conversation.id(), send("API 消息", "api-1"), "owner");
        var run = mapper.findRun(turn.run().id());
        assertEquals("first-model", json.readValue(run.configurationJson(), AgentConfiguration.class).model());
        assertNull(json.readValue(run.specificationJson(), AgentRunSpec.class).reasoningLevel());
        var cleared = service.updateModel(agent.id(), conversation.id(), new AgentConversationModelRequest(null, null), "owner");
        assertNull(cleared.model());
        assertNull(cleared.reasoningLevel());
    }

    private AgentDefinitionResponse enabledAgent(String user) {
        var agent = workbench.create(new AgentSaveRequest(null, config("Agent"), null), user);
        return workbench.setEnabled(agent.id(), agent.version(), true, "owner");
    }

    private AgentConfiguration config(String name) {
        return new AgentConfiguration(name, "按职责执行", 1L, "first-model", List.of(new AgentScope("BL000012", "TEST")), 20, 60, 1);
    }

    private AgentMessageSendRequest send(String content, String requestKey) {
        return new AgentMessageSendRequest(content, requestKey);
    }

    private AgentMessageRetryRequest retry(String requestKey) {
        return new AgentMessageRetryRequest(requestKey);
    }
}
