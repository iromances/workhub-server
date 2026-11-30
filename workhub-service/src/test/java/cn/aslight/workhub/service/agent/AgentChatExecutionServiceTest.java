package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.ai.AiAgentApiRequest;
import cn.aslight.workhub.service.ai.AiCliType;
import cn.aslight.workhub.service.ai.AiGatewayClient;
import cn.aslight.workhub.service.ai.AiGatewayResult;
import cn.aslight.workhub.service.ai.AiProviderConfigService;
import cn.aslight.workhub.service.ai.ChatConversation;
import cn.aslight.workhub.service.ai.TestPromptTemplates;
import cn.aslight.workhub.service.auth.PermissionContextService;
import org.apache.ibatis.session.Configuration;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** REQ-5e0a9e11 T-04：对话执行接入——夹具进程走真实 ZCode 会话协议（create/resume/回放/取消）、协调器分流、finishChat 落库与 API 通道回放。 */
class AgentChatExecutionServiceTest {
    private final ObjectMapper json = new ObjectMapper();
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-28T10:00:00Z"), ZoneOffset.UTC);
    @TempDir
    Path workspaceRoot;
    private Connection keepAlive;
    private JdbcTemplate jdbc;
    private AgentMapper mapper;
    private AgentWorkbenchService workbench;
    private AgentConversationService conversations;
    private AgentRunStore store;
    private AiProviderConfigService providers;
    private AgentWorkspaceService workspaces;
    private AgentMemoryService memory;
    private AgentRunEventBroadcaster broadcaster;
    private AgentChatExecutionService chatService;
    private AgentExecutionCoordinator coordinator;
    private AgentMonitorExecutionService monitorExecution;
    private AgentRunNotifier runNotifier;
    private AgentIssueService issueService;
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
        jdbc.update("INSERT INTO dict(dict_type,enum_code,enum_desc) VALUES ('agentPosition','OPS','运维')");
        ScriptUtils.executeSqlScript(keepAlive, new FileSystemResource("../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261104_014200__add_agent_workbench.sql"));
        AgentConversationSchema.apply(keepAlive);
        // 删除员工前的过程数据核对涉及多张表；只建最小结构供 COUNT 关联（同 AgentConversationServiceTest）。
        for (String[] table : new String[][]{
                {"pm_agent_observation", "id VARCHAR(36) PRIMARY KEY, run_id VARCHAR(36), agent_id VARCHAR(36)"},
                {"pm_agent_change_set", "id VARCHAR(36) PRIMARY KEY, run_id VARCHAR(36)"},
                {"pm_agent_code_workspace", "id VARCHAR(36) PRIMARY KEY, run_id VARCHAR(36)"},
                {"pm_agent_build_test", "id VARCHAR(36) PRIMARY KEY, run_id VARCHAR(36)"},
                {"pm_agent_release_plan", "id VARCHAR(36) PRIMARY KEY, run_id VARCHAR(36)"},
                {"pm_agent_deployment", "id VARCHAR(36) PRIMARY KEY, run_id VARCHAR(36)"},
                {"pm_agent_verification", "id VARCHAR(36) PRIMARY KEY, run_id VARCHAR(36)"},
                {"pm_agent_inspection_item", "id VARCHAR(36) PRIMARY KEY, assigned_run_id VARCHAR(36)"},
                {"pm_autonomy_case_run", "case_id VARCHAR(36), run_id VARCHAR(36), PRIMARY KEY(case_id, run_id)"}})
            jdbc.execute("CREATE TABLE " + table[0] + "(" + table[1] + ")");
        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(AgentMapper.class);
        configuration.addMapper(cn.aslight.workhub.dao.system.DictMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        var sessions = new SqlSessionTemplate(factory.getObject());
        mapper = sessions.getMapper(AgentMapper.class);
        var dicts = new cn.aslight.workhub.service.system.DictService(sessions.getMapper(cn.aslight.workhub.dao.system.DictMapper.class));

        var permissions = mock(PermissionContextService.class);
        when(permissions.requireActiveUser(anyString())).thenAnswer(invocation -> {
            String name = invocation.getArgument(0);
            var user = new SysUserEntity();
            user.setId(name.equals("owner") ? 1L : 2L);
            user.setUserName(name);
            return user;
        });
        // owner=管理员口径；other=普通用户（人人可创建口径：无 manage/assign）
        grants.put(1L, List.of("agent:view", "agent:manage", "agent:task:assign", "agent:task:view", "agent:task:operate"));
        grants.put(2L, List.of("agent:view", "agent:task:view", "agent:task:operate"));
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
        var cryptoProperties = new cn.aslight.workhub.config.PaymentProperties();
        cryptoProperties.setMasterKey("test-master-key");
        var interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(new DataSourceTransactionManager(dataSource));
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var workbenchProxy = new ProxyFactory(new AgentWorkbenchService(mapper, access, providers, dicts,
                new cn.aslight.workhub.service.payment.PaymentCryptoService(cryptoProperties), json, clock));
        workbenchProxy.addAdvice(interceptor);
        workbench = (AgentWorkbenchService) workbenchProxy.getProxy();
        var conversationProxy = new ProxyFactory(new AgentConversationService(mapper, access, workbench, json, clock));
        conversationProxy.addAdvice(interceptor);
        conversations = (AgentConversationService) conversationProxy.getProxy();
        var storeProxy = new ProxyFactory(new AgentRunStore(mapper, json, access, new AgentToolData(json), providers, clock,
                AgentAcceptanceTestSupport.withoutCode(mapper, access, json, clock)));
        storeProxy.addAdvice(interceptor);
        store = (AgentRunStore) storeProxy.getProxy();
        var configs = mock(cn.aslight.workhub.service.system.SysConfigService.class);
        when(configs.findPlainValue(any(), any())).thenReturn(null);
        workspaces = new AgentWorkspaceService(TestPromptTemplates.stubEnabledConfigService(),
                new cn.aslight.workhub.service.ai.AiPromptTemplateRenderer(json),
                new AgentPlatformGuide(configs), access, dicts, json, workspaceRoot.toString());
        memory = new AgentMemoryService(mapper, access, workspaces, json, clock);
        broadcaster = new AgentRunEventBroadcaster();
        monitorExecution = mock(AgentMonitorExecutionService.class);
        runNotifier = mock(AgentRunNotifier.class);
        issueService = mock(AgentIssueService.class);
    }

    @AfterEach
    void close() throws Exception {
        if (coordinator != null) coordinator.close();
        keepAlive.close();
    }

    private AgentChatExecutionService chatService(Supplier<String> mode, Function<String, Path> transcripts) {
        var protocol = new AgentCliProtocol() {
            @Override public boolean supports(AiProviderConfigEntity provider) { return "ZCODE".equals(provider.getCliType()); }
            @Override public void preflight(AiProviderConfigEntity provider) { }
            @Override public cn.aslight.workhub.service.ai.CliTaskLaunch prepare(AiProviderConfigEntity provider, String model, Path directory,
                    Path schema, Path output, String mcpUrl, String token, String prompt) {
                throw new UnsupportedOperationException("任务轮次不适用");
            }
            @Override public cn.aslight.workhub.service.ai.CliTaskLaunch prepareChat(AiProviderConfigEntity provider, String model, Path workspace,
                    Path turnDirectory, String resumeSessionId, String message, String mcpUrl, String token,
                    ChatConversation.Listener events) {
                Path transcript = transcripts.apply(resumeSessionId == null ? "create" : "resume");
                var builder = new ProcessBuilder(List.of(
                        Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                        "-cp", System.getProperty("java.class.path"),
                        FakeZCodeChatCliProcess.class.getName(), mode.get(), transcript.toString()));
                return new cn.aslight.workhub.service.ai.CliTaskLaunch(builder,
                        new cn.aslight.workhub.service.ai.ZCodeChatConversation(json, workspace.resolve("work"), resumeSessionId,
                                AiCliType.selection(model, "disabled"), message, mcpUrl, token, events));
            }
        };
        var properties = new cn.aslight.workhub.config.McpProperties();
        properties.setAccessToken("test-mcp-token");
        return new AgentChatExecutionService(mapper, store, workspaces, memory, mock(AiGatewayClient.class),
                List.of(protocol), broadcaster, json, properties, "", "8080", "");
    }

    private AgentDefinitionResponse enabledAgent(String user, String channelType) {
        var agent = workbench.create(new AgentSaveRequest(null, new AgentConfiguration("叉车运维员", "OPS",
                "按职责回答", 1L, channelType.equals("CLI") ? "fixture/glm-test" : null,
                List.of(new AgentScope("BL000012", "TEST")), 20, 300, 1)), user);
        return workbench.setEnabled(agent.id(), agent.version(), true, "owner");
    }

    private AgentRunEntity chatRun(AgentDefinitionResponse agent, String content, String requestKey, String user) {
        var conversation = conversations.create(agent.id(), new AgentConversationCreateRequest("今日巡检"), user);
        var turn = conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest(content, requestKey), user);
        return mapper.findRun(turn.run().id());
    }

    private void useCliChannel() {
        providers.getEnabledById(1L).setChannelType("CLI");
        providers.getEnabledById(1L).setCliType("ZCODE");
    }

    @Test
    void coordinatorRoutesChatTurnsToChatServiceSkippingTaskFinalizers() throws Exception {
        var agent = enabledAgent("owner", "API");
        var run = chatRun(agent, "看下今早的账务差异", "k1", "owner");
        var chatSpy = mock(AgentChatExecutionService.class);
        coordinator = new AgentExecutionCoordinator(mapper, workbench, store, providers, runNotifier, issueService, List.of());
        coordinator.setMonitorExecution(monitorExecution);
        coordinator.setChatExecution(chatSpy);
        coordinator.tick();
        var claimed = mapper.findRun(run.id());
        verify(chatSpy, timeout(5000)).execute(eq(run.id()), eq(claimed.ownerToken()));
        // 等执行线程出口后断言任务轮次“三件套”零交互（Design §3 运行分流）
        Thread.sleep(300);
        verifyNoInteractions(monitorExecution, runNotifier, issueService);
    }

    @Test
    void chatTurnRunsThroughFixtureCliPersistsResultAndBindsSession() throws Exception {
        useCliChannel();
        var agent = enabledAgent("owner", "CLI");
        chatService = chatService(() -> "create", phase -> workspaceRoot.resolve(agent.id()).resolve("transcript-" + phase + ".txt"));
        var run = chatRun(agent, "看下今早的账务差异", "k1", "owner");
        var received = new ArrayList<AgentRunEventBroadcaster.ChatEvent>();
        broadcaster.subscribe(run.id(), received::add);
        var claim = store.claim();
        chatService.execute(claim.id(), claim.ownerToken());
        assertEquals("COMPLETED", store.get(run.id()).status());
        // 员工消息内容与运行 result 均为最终回复
        var message = mapper.findMessage(run.conversationId(), run.messageId());
        assertEquals("已核对 12 条规则，结论如下", message.content());
        assertEquals("已核对 12 条规则，结论如下", store.get(run.id()).resultText());
        // 会话回填原生会话标识与通道
        var conversation = mapper.findConversation(run.conversationId());
        assertEquals("sess-fixture-chat-0001", conversation.nativeSessionId());
        assertEquals("ZCODE", conversation.cliType());
        // 不落 REPORT 产物、不做验收（与任务轮次收尾分流）
        assertTrue(mapper.listArtifacts(run.id()).isEmpty());
        assertFalse(store.events(run.id()).stream().anyMatch(event -> "ACCEPTANCE_CHECKED".equals(event.kind())));
        // CHAT_ACTIVITY 落库、流式原文留痕
        assertTrue(store.events(run.id()).stream().anyMatch(event -> "CHAT_ACTIVITY".equals(event.kind())
                && json.readTree(event.payloadJson()).path("label").asText().contains("search_business_logs")));
        assertTrue(store.events(run.id()).stream().anyMatch(event -> "CLI_RAW_RESULT".equals(event.kind())));
        // SSE 顺序：delta（整段快照）→ activity → done
        assertTrue(received.stream().anyMatch(event -> "delta".equals(event.name())
                && "已核对 12 条规则".equals(event.payload().get("text"))));
        assertTrue(received.stream().anyMatch(event -> "activity".equals(event.name())));
        assertEquals("done", received.getLast().name());
        assertEquals("COMPLETED", received.getLast().payload().get("status"));
        // 首轮无原生会话：send 内容为组合提示词（AGENTS.md 上下文 + 本次消息）；AGENTS.md 已写入工位
        String transcript = Files.readString(workspaceRoot.resolve(agent.id()).resolve("transcript-create.txt"));
        assertTrue(transcript.contains("叉车运维员"), "组合提示词以工位 AGENTS.md 开头");
        assertTrue(transcript.contains("本次使用者消息\n看下今早的账务差异"));
        assertTrue(Files.isRegularFile(workspaceRoot.resolve(agent.id()).resolve("AGENTS.md")));
    }

    @Test
    void finishChatBackfillsTurnDeliverablesOntoAssistantMessage() {
        var agent = enabledAgent("owner", "API");
        var run = chatRun(agent, "出一份巡检报告", "k1", "owner");
        var claim = store.claim();
        // 模拟 CLI 在本轮经 submit_deliverable 入库的交付物（message_id 为空）
        jdbc.update("INSERT INTO pm_agent_deliverable(id,agent_id,run_id,message_id,filename,content_type,size_bytes,sha256,description,content,created_by,created_at) "
                        + "VALUES ('del-1',?,?,NULL,'report.html','text/html',6,?, '巡检报告', X'616263','owner','2026-11-28 10:00:00')",
                agent.id(), claim.id(), "a".repeat(64));
        store.finishChat(claim.id(), claim.ownerToken(), "报告已生成交付", null, "API", null);
        assertEquals("COMPLETED", store.get(run.id()).status());
        assertEquals(run.messageId(), jdbc.queryForObject("SELECT message_id FROM pm_agent_deliverable WHERE id='del-1'", String.class));
        // 消息 DTO 携带附件卡片数据（同一事务可见）
        var detail = conversations.detail(agent.id(), run.conversationId(), null, 20, "owner");
        var assistantView = detail.messages().items().getFirst();
        assertEquals("COMPLETED", assistantView.status());
        assertEquals(1, assistantView.deliverables().size());
        assertEquals("report.html", assistantView.deliverables().getFirst().filename());
    }

    @Test
    void resumeSuccessSendsOnlyUserMessageWithoutReplay() throws Exception {
        useCliChannel();
        var agent = enabledAgent("owner", "CLI");
        chatService = chatService(() -> "create", phase -> workspaceRoot.resolve(agent.id()).resolve("transcript-" + phase + ".txt"));
        var conversation = conversations.create(agent.id(), new AgentConversationCreateRequest("续接会话"), "owner");
        var first = conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest("第一轮问题", "k1"), "owner");
        jdbc.update("UPDATE pm_agent_run SET status='COMPLETED',result_text='第一轮回复' WHERE id=?", first.run().id());
        jdbc.update("UPDATE pm_agent_message SET content='第一轮回复' WHERE id=?", first.assistantMessage().id());
        jdbc.update("UPDATE pm_agent_conversation SET native_session_id='sess-fixture-chat-0001',cli_type='ZCODE' WHERE id=?", conversation.id());
        // 第二轮：cliType 匹配且 resume 成功 → 只发用户消息（工具级上下文由原生会话保留）
        var second = conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest("第二轮问题", "k2"), "owner");
        var claim = store.claim();
        chatService.execute(claim.id(), claim.ownerToken());
        assertEquals("COMPLETED", store.get(second.run().id()).status());
        assertEquals("第二轮问题", Files.readString(workspaceRoot.resolve(agent.id()).resolve("transcript-resume.txt")));
        assertFalse(Files.exists(workspaceRoot.resolve(agent.id()).resolve("transcript-create.txt")), "续接成功不重放历史");
    }

    @Test
    void resumeFailureFallsBackToReplayPromptWithHistory() throws Exception {
        useCliChannel();
        var agent = enabledAgent("owner", "CLI");
        chatService = chatService(() -> "resume-fail", phase -> workspaceRoot.resolve(agent.id()).resolve("transcript-" + phase + ".txt"));
        var conversation = conversations.create(agent.id(), new AgentConversationCreateRequest("回放会话"), "owner");
        // 第一轮：完成并绑定原生会话
        var first = conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest("第一轮问题", "k1"), "owner");
        jdbc.update("UPDATE pm_agent_run SET status='COMPLETED',result_text='第一轮回复' WHERE id=?", first.run().id());
        jdbc.update("UPDATE pm_agent_message SET content='第一轮回复' WHERE id=?", first.assistantMessage().id());
        jdbc.update("UPDATE pm_agent_conversation SET native_session_id='sess-fixture-chat-0001',cli_type='ZCODE' WHERE id=?", conversation.id());
        // 第二轮：resume 失败 → 新建会话 + 回放组合提示词（旧消息不丢）
        var second = conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest("第二轮问题", "k2"), "owner");
        var claim = store.claim();
        chatService.execute(claim.id(), claim.ownerToken());
        assertEquals("COMPLETED", store.get(second.run().id()).status());
        String replayPrompt = Files.readString(workspaceRoot.resolve(agent.id()).resolve("transcript-create.txt"));
        assertTrue(replayPrompt.contains("此前对话回放"), replayPrompt);
        assertTrue(replayPrompt.contains("使用者：第一轮问题"), replayPrompt);
        assertTrue(replayPrompt.contains("数字员工：第一轮回复"), replayPrompt);
        assertTrue(replayPrompt.contains("本次使用者消息\n第二轮问题"), replayPrompt);
        assertTrue(replayPrompt.contains("叉车运维员"), "组合提示词以工位 AGENTS.md 开头");
        // 同值绑定幂等：回填与既有值一致，不报唯一键冲突
        assertEquals("sess-fixture-chat-0001", mapper.findConversation(conversation.id()).nativeSessionId());
    }

    @Test
    void cancellingChatTurnStopsProcessAndMarksCancelled() throws Exception {
        useCliChannel();
        var agent = enabledAgent("owner", "CLI");
        chatService = chatService(() -> "hang", phase -> workspaceRoot.resolve(agent.id()).resolve("transcript-" + phase + ".txt"));
        var run = chatRun(agent, "长时间的问题", "k1", "owner");
        var claim = store.claim();
        try (var pool = Executors.newSingleThreadExecutor()) {
            var running = pool.submit(() -> chatService.execute(claim.id(), claim.ownerToken()));
            String handle = null;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (System.nanoTime() < deadline) {
                String text = store.get(run.id()).externalHandle();
                if (text != null && text.contains("\"pid\"")) { handle = text; break; }
                Thread.sleep(20);
            }
            assertNotNull(handle, "外部句柄应带 pid");
            long pid = json.readTree(handle).path("pid").asLong();
            workbench.cancel(run.taskId(), run.id(), store.get(run.id()).version(), "owner");
            var stopped = assertThrows(ExecutionException.class, () -> running.get(10, TimeUnit.SECONDS));
            assertInstanceOf(AgentRunStore.StopRequested.class, stopped.getCause());
            assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "CLI 进程树须已停止");
            assertNull(store.get(run.id()).externalHandle(), "进程树确认停止后解除外部句柄");
            // 协调器口径：取消后的 FAILED 收尾实际落为 CANCELLED
            store.finish(run.id(), claim.ownerToken(), "FAILED", null, "cancelled");
            assertEquals("CANCELLED", store.get(run.id()).status());
        }
    }

    @Test
    void apiChannelComposesAgentsMdMemoryReplayAndUserMessage() throws Exception {
        var agent = enabledAgent("owner", "API");
        memory.create(agent.id(), new AgentMemoryEntryResponse.CreateRequest("shift-handover", "交接班注意事项", "reference",
                "夜班需重点核对账务差异"), "owner");
        var conversation = conversations.create(agent.id(), new AgentConversationCreateRequest("API 会话"), "owner");
        var first = conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest("第一轮问题", "k1"), "owner");
        jdbc.update("UPDATE pm_agent_run SET status='COMPLETED',result_text='第一轮回复' WHERE id=?", first.run().id());
        jdbc.update("UPDATE pm_agent_message SET content='第一轮回复' WHERE id=?", first.assistantMessage().id());
        var prompts = new ArrayList<String>();
        var gateway = mock(AiGatewayClient.class);
        when(gateway.executeAgentApi(any())).thenAnswer(invocation -> {
            prompts.add(((AiAgentApiRequest) invocation.getArgument(0)).prompt());
            return AiGatewayResult.succeeded("API 回复", "configured", "configured-model", 10);
        });
        chatService = new AgentChatExecutionService(mapper, store, workspaces, memory, gateway, List.of(),
                broadcaster, json, new cn.aslight.workhub.config.McpProperties(), "", "8080", "");
        var second = conversations.send(agent.id(), conversation.id(), new AgentMessageSendRequest("第二轮问题", "k2"), "owner");
        var claim = store.claim();
        chatService.execute(claim.id(), claim.ownerToken());
        assertEquals("COMPLETED", store.get(second.run().id()).status());
        assertEquals("API 回复", mapper.findMessage(conversation.id(), second.assistantMessage().id()).content());
        assertEquals(1, prompts.size());
        String prompt = prompts.getFirst();
        assertTrue(prompt.contains("叉车运维员"), "以 AGENTS.md 上下文开头");
        assertTrue(prompt.contains("长期记忆"), prompt);
        assertTrue(prompt.contains("夜班需重点核对账务差异"), "记忆正文注入");
        assertTrue(prompt.contains("使用者：第一轮问题") && prompt.contains("数字员工：第一轮回复"), "回放历史");
        assertTrue(prompt.contains("本次使用者消息\n第二轮问题"));
        // API 通道清空原生会话绑定（通道更换后下一轮自然回放重建）
        assertNull(mapper.findConversation(conversation.id()).nativeSessionId());
    }

    @Test
    void finishChatPersistsUsageAndRejectsDoubleFinish() {
        var agent = enabledAgent("owner", "API");
        var run = chatRun(agent, "正常问题", "k1", "owner");
        var claim = store.claim();
        store.finishChat(claim.id(), claim.ownerToken(), "回复内容", "sess-x", "ZCODE", "{\"totalTokens\":123}");
        var completed = store.get(run.id());
        assertEquals("COMPLETED", completed.status());
        assertEquals("回复内容", mapper.findMessage(run.conversationId(), run.messageId()).content());
        var conversation = mapper.findConversation(run.conversationId());
        assertEquals("sess-x", conversation.nativeSessionId());
        assertEquals("ZCODE", conversation.cliType());
        assertTrue(conversation.contextVersion() > 0, "context_version 记录最近一轮的员工配置版本");
        assertTrue(store.events(run.id()).stream().anyMatch(event -> "CHAT_USAGE".equals(event.kind())));
        assertTrue(mapper.listArtifacts(run.id()).isEmpty(), "对话轮次不产生 REPORT artifact");
        // 已终态的运行不能再次收尾（租约口径拒绝）
        assertThrows(AgentRunStore.LeaseLost.class,
                () -> store.finishChat(claim.id(), claim.ownerToken(), "再次", "sess-x", "ZCODE", null));
    }

    @Test
    void chatTurnsAcceptOperatePermissionForOrdinaryOwners() {
        // 普通用户创建自己的员工并发起对话：requireRunAuthorization 的 CHAT 口径（agent:task:operate，不再要求 assign）
        var own = workbench.create(new AgentSaveRequest(null, new AgentConfiguration("我的员工", "OPS",
                "职责", 1L, null, List.of(new AgentScope("BL000012", "TEST")), 20, 300, 1)), "other");
        workbench.setEnabled(own.id(), own.version(), true, "other");
        var run = chatRun(own, "我的问题", "k1", "other");
        var claim = store.claim();
        assertEquals("other", claim.requestedBy());
        // requireActive（含 CHAT 准入）在归属人持 operate 下通过
        assertDoesNotThrow(() -> store.requireActive(claim.id(), claim.ownerToken()));
        // TASK 口径不变：普通用户（无 assign）发起任务轮次运行仍被拒
        var duty = workbench.dutyTask(own.id(), "other");
        assertThrows(org.springframework.security.access.AccessDeniedException.class, () ->
                workbench.run(duty.id(), new AgentRunRequest("task-key", duty.version()), "other"));
    }

    @Test
    void ownerCanNowUpdateEnableAndDeleteOwnAgent() {
        var own = workbench.create(new AgentSaveRequest(null, new AgentConfiguration("我的员工", "OPS",
                "职责", 1L, null, List.of(new AgentScope("BL000012", "TEST")), 20, 300, 1)), "other");
        // 归属人可启停、修改、删除自己的员工（原要求 agent:manage；停用级联取消等安全校验保留）
        var enabled = workbench.setEnabled(own.id(), own.version(), true, "other");
        var updated = workbench.update(enabled.id(), new AgentSaveRequest(enabled.version(),
                new AgentConfiguration("改名后的员工", "OPS", "新职责", 1L, null, List.of(new AgentScope("BL000012", "TEST")), 20, 300, 1)), "other");
        assertEquals("改名后的员工", updated.configuration().name());
        var disabled = workbench.setEnabled(updated.id(), updated.version(), false, "other");
        workbench.deleteAgent(disabled.id(), disabled.version(), "other");
        assertNull(mapper.findAgent(disabled.id()));
        // 无归属且无管理权的第三方仍被拒
        var owners = workbench.create(new AgentSaveRequest(null, new AgentConfiguration("管理员员工", "OPS",
                "职责", 1L, null, List.of(new AgentScope("BL000012", "TEST")), 20, 300, 1)), "owner");
        workbench.setEnabled(owners.id(), owners.version(), true, "owner");
        assertThrows(org.springframework.security.access.AccessDeniedException.class, () ->
                workbench.setEnabled(owners.id(), owners.version(), false, "other"));
    }
}
