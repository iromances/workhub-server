package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.agent.AgentMonitorRunMapper;
import cn.aslight.workhub.dao.agent.AgentReportMapper;
import cn.aslight.workhub.dao.im.AgentImTaskMapper;
import cn.aslight.workhub.dao.im.ImAgentIntegrationSchema;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentConversationCreateRequest;
import cn.aslight.workhub.model.agent.AgentConversationEntity;
import cn.aslight.workhub.model.agent.AgentDefinitionResponse;
import cn.aslight.workhub.model.agent.AgentMessageSendRequest;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.agent.AgentRunSpec;
import cn.aslight.workhub.model.agent.AgentSaveRequest;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.agent.AgentMemoryData.Mode;
import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.model.im.AgentImTaskEntity;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.ai.AiProviderConfigService;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.system.PermissionTestSchema;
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
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import tools.jackson.databind.ObjectMapper;

import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static cn.aslight.workhub.model.agent.AgentConversationEntity.ISSUE_FIX;
import static cn.aslight.workhub.model.agent.AgentConversationEntity.INTAKE_DEV;
import static cn.aslight.workhub.model.agent.AgentConversationEntity.SCHEDULE;
import static cn.aslight.workhub.model.agent.AgentConversationEntity.SIGNAL;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * REQ-f28567e3 T-06：AGENT_TASK 来源与准入。数字员工的真实迁移加一期迁移里的平台任务表建在 H2（MODE=MySQL）上，
 * 用生产 Mapper 与事务；不连接业务数据库、不调用 AI。
 * 口径：owner 是管理员；member 是接入平台里 @ 的普通同事（没有 agent:task:operate，也没有 agent:manage）；
 * operator 有 agent:task:operate 但不是任何员工的归属人；bare 是只持 agent:view 的归属人；noview 没有 agent:view。
 */
class AgentImTurnAdmissionTest {
    /** 一期迁移（已执行过，文件不改）：这里的平台任务表从它建出来，再走改名迁移。 */
    private static final String PHASE_ONE_MIGRATION =
            "../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261224_093500__im_agent_integration.sql";
    private static final AgentScope SCOPE = new AgentScope("BL000012", "TEST");
    private final ObjectMapper json = new ObjectMapper();
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-24T09:00:00Z"), ZoneOffset.UTC);
    private final LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
    private final Map<Long, List<String>> grants = new ConcurrentHashMap<>();
    private Connection keepAlive;
    private JdbcTemplate jdbc;
    private AgentMapper mapper;
    private AgentImTaskMapper imTasks;
    private AgentAccessService access;
    private AgentWorkbenchService workbench;
    private AgentConversationService service;
    private AgentRunStore store;
    private AiProviderConfigEntity provider;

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
        ScriptUtils.executeSqlScript(keepAlive, new FileSystemResource("../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261104_014200__add_agent_workbench.sql"));
        AgentConversationSchema.apply(keepAlive);
        AgentChatOnlySchema.upgradeToChatOnly(keepAlive, jdbc);
        // 平台任务表：一期迁移里那一条建表语句（旧名字），再执行改名迁移里与它有关的语句，表名列名和真实库一致
        PermissionTestSchema.statements(PHASE_ONE_MIGRATION).stream()
                .filter(statement -> statement.startsWith("CREATE TABLE IF NOT EXISTS pm_agent_im_task"))
                .forEach(jdbc::execute);
        ImAgentIntegrationSchema.applyNamingMigrationFor(jdbc, "pm_agent_im_task");

        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(AgentMapper.class);
        configuration.addMapper(AgentReportMapper.class);
        configuration.addMapper(AgentMonitorRunMapper.class);
        configuration.addMapper(AgentImTaskMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        var sessions = new SqlSessionTemplate(factory.getObject());
        mapper = sessions.getMapper(AgentMapper.class);
        imTasks = sessions.getMapper(AgentImTaskMapper.class);

        var permissions = mock(PermissionContextService.class);
        Map<String, Long> accounts = Map.of("owner", 1L, "member", 2L, "third", 3L, "noview", 4L, "bare", 5L,
                "operator", 6L, "disabled", 7L);
        when(permissions.requireActiveUser(anyString())).thenAnswer(invocation -> {
            String name = invocation.getArgument(0);
            if ("disabled".equals(name)) throw new IllegalArgumentException("账号已停用");
            if ("missing".equals(name)) throw new IllegalArgumentException("用户不存在");
            var user = new SysUserEntity();
            user.setId(accounts.getOrDefault(name, 9L));
            user.setUserName(name);
            return user;
        });
        grants.put(1L, List.of("agent:view", "agent:manage", "agent:task:view", "agent:task:operate", "ops:accounting:run"));
        grants.put(2L, List.of("agent:view", "agent:task:view"));
        grants.put(3L, List.of("agent:view", "agent:task:view"));
        grants.put(4L, List.of("system:profile:view"));
        grants.put(5L, List.of("agent:view"));
        grants.put(6L, List.of("agent:view", "agent:task:view", "agent:task:operate"));
        grants.put(7L, List.of("agent:view", "agent:task:view"));
        when(permissions.permissionCodes(anyLong())).thenAnswer(invocation -> grants.getOrDefault(invocation.getArgument(0), List.of()));
        var lines = mock(BusinessLineMapper.class);
        var line = new BusinessLineEntity();
        line.setBusinessLineCode("BL000012");
        line.setEnabled(true);
        line.setSupportedEnvironments("TEST,PROD");
        when(lines.findByCode("BL000012")).thenReturn(line);

        // 生产环境里平台任务表是字段注入的，这里按同样的方式装配到访问口径上
        access = new AgentAccessService(permissions, lines, mapper, json);
        ReflectionTestUtils.setField(access, "imTasks", imTasks);
        var providers = mock(AiProviderConfigService.class);
        provider = new AiProviderConfigEntity();
        provider.setId(1L);
        provider.setEnabled(true);
        provider.setChannelType("API");
        provider.setDefaultModel("configured-model");
        when(providers.requireExisting(1L)).thenReturn(provider);
        when(providers.getEnabledById(1L)).thenReturn(provider);

        var interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(new DataSourceTransactionManager(dataSource));
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        workbench = proxy(new AgentWorkbenchService(mapper, access, providers, json, clock), interceptor);
        var conversations = new AgentConversationService(mapper, access, workbench,
                new AgentReportService(sessions.getMapper(AgentReportMapper.class), json),
                sessions.getMapper(AgentMonitorRunMapper.class), json, clock);
        ReflectionTestUtils.setField(conversations, "imTasks", imTasks);
        service = proxy(conversations, interceptor);
        store = proxy(new AgentRunStore(mapper, json, access, new AgentToolData(json), providers, new AgentCliProcessProbe(), clock),
                interceptor);
    }

    @AfterEach
    void close() throws Exception {
        keepAlive.close();
    }

    /** 非归属人发起的 AGENT_TASK 轮次可以入队并运行；发起人没有 agent:task:operate 也能入队；模型在入队前写进了会话。 */
    @Test
    void groupMemberWithoutTaskOperateStartsAnImTurnThatKeepsRunning() {
        useCliChannel();
        var agent = enabledAgent("owner");
        imTask("im_t001", "member", STATUS_ACCEPTED);

        var turn = service.startImTurn(agent.id(), "im_t001", "会话", "@分身 这个需求几号上线？", "member",
                new AgentConfigurationModelService.Selection(1L, "new-provider/glm-5.4", "high"));

        var conversation = mapper.findConversation(turn.conversationId());
        assertEquals(AgentConversationEntity.AGENT_TASK, conversation.source());
        assertTrue(AgentConversationEntity.isKnownSource(AgentConversationEntity.AGENT_TASK));
        assertEquals("im_t001", conversation.sourceRef());
        assertEquals("member", conversation.createdBy(), "会话与轮次的发起人都是 @ 的人，不是归属人");
        // 会话建好后、入队前写入了模型，入队快照取到的就是这个值
        assertEquals("new-provider/glm-5.4", conversation.model());
        assertEquals("high", conversation.reasoningLevel());
        var run = turn.run();
        assertEquals("QUEUED", run.status());
        assertEquals("member", run.requestedBy());
        assertEquals("new-provider/glm-5.4", json.readValue(run.configurationJson(), AgentConfiguration.class).model());
        assertEquals("high", json.readValue(run.specificationJson(), AgentRunSpec.class).reasoningLevel());
        // 会话已登记到任务记录上；状态仍留给任务处理方去改成 QUEUED
        var stored = imTasks.findByImTaskId("im_t001");
        assertEquals(turn.conversationId(), stored.getConversationId());
        assertEquals(STATUS_ACCEPTED, stored.getStatus());

        // 执行中的复核走生产入口：发起人不是归属人、没有 agent:task:operate，照样通过
        var active = activate(run);
        assertEquals(active.agentId(), store.toolContext(active.id()).agentId(), "对话内工具取运行上下文");
        store.requireActive(active.id(), owner(active));
        // 任务处理方把它标成已发起后仍然通过
        assertEquals(1, imTasks.markQueued(stored.getId(), turn.conversationId(), run.id(), "new-provider/glm-5.4", now.plusSeconds(1)));
        store.requireActive(active.id(), owner(active));
        store.toolContext(active.id());
        // 任务收口后这一轮不再继续：回落到原有准入，非归属人被拒
        jdbc.update("UPDATE pm_agent_integration_task SET status='COMPLETED' WHERE id=?", stored.getId());
        assertThrows(AccessDeniedException.class, () -> store.requireActive(active.id(), owner(active)));
        assertThrows(AccessDeniedException.class, () -> store.toolContext(active.id()));
    }

    /** 伪造的 AGENT_TASK 会话去入队被拒绝：没有任务记录、任务记录对不上、任务已不在待发起状态，都不留会话和轮次。 */
    @Test
    void forgedImTaskConversationsAreRejected() {
        var agent = enabledAgent("owner");
        // 没有任务记录：非归属人把 AGENT_TASK 当系统来源去入队
        var noTask = assertThrows(AccessDeniedException.class, () -> service.startSystemTurn(agent.id(),
                AgentConversationEntity.AGENT_TASK, "im_ghost", "伪造", "帮我查数据", "member"));
        assertEquals("平台任务的会话只能由对应的平台任务发起轮次", noTask.getMessage());
        // 归属人自己也不行：AGENT_TASK 会话只能由对应的平台任务发起
        assertThrows(AccessDeniedException.class, () -> service.startSystemTurn(agent.id(),
                AgentConversationEntity.AGENT_TASK, "im_ghost", "伪造", "帮我查数据", "owner"));
        assertEquals(0L, mapper.countRunsByAgent(agent.id()));
        assertEquals(0L, mapper.countConversationsByAgent(agent.id()), "被拒绝的发起不留会话");

        // 任务记录在，但轮次的发起人不是任务记录里的发起人：会话登记随入队一起回滚
        imTask("im_t002", "third", STATUS_ACCEPTED);
        var otherRequester = assertThrows(AccessDeniedException.class, () -> service.startImTurn(agent.id(), "im_t002", "群", "问题", "member", null));
        assertEquals("平台任务的会话只能由对应的平台任务发起轮次", otherRequester.getMessage());
        assertEquals(0L, mapper.countRunsByAgent(agent.id()));
        assertNull(imTasks.findByImTaskId("im_t002").getConversationId(), "入队被拒时会话登记一并回滚");
        assertEquals(0L, mapper.countConversationsByAgent(agent.id()));

        // 任务记录登记的是另一个会话：直接拿一个 AGENT_TASK 会话去入队，被拒
        var elsewhere = imTask("im_t003", "member", STATUS_ACCEPTED);
        jdbc.update("UPDATE pm_agent_integration_task SET conversation_id=? WHERE id=?", UUID.randomUUID().toString(), elsewhere.getId());
        var stray = conversationRow(agent.id(), "im_t003", "member");
        var mismatch = assertThrows(AccessDeniedException.class, () ->
                workbench.enqueueTurn(agent.id(), stray, null, "system:stray", "目标", "member"));
        assertEquals("平台任务的会话只能由对应的平台任务发起轮次", mismatch.getMessage());

        // 任务已不在待发起状态，或根本没有这个任务
        for (String status : List.of(STATUS_RECEIVED, STATUS_REJECTED, STATUS_COMPLETED, STATUS_REPORTED, STATUS_EXPIRED, STATUS_DUPLICATE)) {
            imTask("im_s_" + status, "member", status);
            assertEquals("平台任务已发起过轮次或已不在待发起状态", assertThrows(IllegalStateException.class, () ->
                    service.startImTurn(agent.id(), "im_s_" + status, "群", "问题", "member", null), status).getMessage(), status);
        }
        assertEquals("平台任务不存在: im_missing", assertThrows(IllegalArgumentException.class, () ->
                service.startImTurn(agent.id(), "im_missing", "群", "问题", "member", null)).getMessage());
        assertThrows(IllegalArgumentException.class, () -> service.startImTurn(agent.id(), " ", "群", "问题", "member", null));
        assertEquals(0L, mapper.countRunsByAgent(agent.id()));
    }

    /** 同一个任务只发起一轮：第二次发起被拒，不产生第二条会话、消息或轮次。 */
    @Test
    void anImTaskStartsOnlyOneTurn() {
        var agent = enabledAgent("owner");
        imTask("im_t005", "member", STATUS_ACCEPTED);
        var first = service.startImTurn(agent.id(), "im_t005", "群", "第一次", "member", null);
        imTasks.markQueued(imTasks.findByImTaskId("im_t005").getId(), first.conversationId(), first.run().id(), null, now.plusSeconds(1));
        assertThrows(IllegalStateException.class, () -> service.startImTurn(agent.id(), "im_t005", "群", "第二次", "member", null));
        assertEquals(1L, mapper.countRunsByAgent(agent.id()));
        assertEquals(1L, mapper.countConversationsByAgent(agent.id()));
        assertEquals(2L, mapper.countMessages(first.conversationId()));
        assertEquals(first.conversationId(), imTasks.findByImTaskId("im_t005").getConversationId());
    }

    /** 发起人的账号停用或不存在时入队被拒；归属人没有 agent:view、员工停用时沿用现有判断。 */
    @Test
    void imTurnStillNeedsAnActiveRequesterAnEnabledEmployeeAndViewingOwner() {
        var agent = enabledAgent("owner");
        imTask("im_d001", "disabled", STATUS_ACCEPTED);
        assertEquals("账号已停用", assertThrows(IllegalArgumentException.class, () ->
                service.startImTurn(agent.id(), "im_d001", "群", "问题", "disabled", null)).getMessage());
        imTask("im_d002", "missing", STATUS_ACCEPTED);
        assertEquals("用户不存在", assertThrows(IllegalArgumentException.class, () ->
                service.startImTurn(agent.id(), "im_d002", "群", "问题", "missing", null)).getMessage());
        assertEquals(0L, mapper.countRunsByAgent(agent.id()));

        // 员工停用
        imTask("im_d003", "member", STATUS_ACCEPTED);
        var off = workbench.setEnabled(agent.id(), mapper.findAgent(agent.id()).version(), false, "owner");
        assertEquals("数字员工已停用，不能开始对话轮次", assertThrows(IllegalArgumentException.class, () ->
                service.startImTurn(agent.id(), "im_d003", "群", "问题", "member", null)).getMessage());
        workbench.setEnabled(agent.id(), off.version(), true, "owner");

        // 归属人没有 agent:view：入队不拦（沿用），执行中的复核拦下
        var bare = enabledAgent("bare");
        jdbc.update("UPDATE pm_agent_definition SET owner_name='noview' WHERE id=?", bare.id());
        imTask("im_d004", "member", STATUS_ACCEPTED);
        var turn = service.startImTurn(bare.id(), "im_d004", "群", "问题", "member", null);
        var active = activate(turn.run());
        assertEquals("缺少权限: agent:view", assertThrows(AccessDeniedException.class, () ->
                store.requireActive(active.id(), owner(active))).getMessage());
    }

    /** 主人自己 @ 时记忆模式是 PRIVATE（哪怕他只有 agent:view）；别人 @ 时是 NONE。 */
    @Test
    void imTurnMemoryIsPrivateForTheOwnerAndNoneForAnyoneElse() {
        var agent = enabledAgent("owner");
        imTask("im_m001", "member", STATUS_ACCEPTED);
        var theirs = service.startImTurn(agent.id(), "im_m001", "群", "别人问", "member", null);
        assertEquals(Mode.NONE, memoryMode(theirs.run()));
        assertEquals(AgentConversationEntity.AGENT_TASK, mapper.memoryContext(theirs.run().id()).source());

        imTask("im_m002", "owner", STATUS_ACCEPTED);
        var mine = service.startImTurn(agent.id(), "im_m002", "群", "主人自己问", "owner", null);
        assertEquals(Mode.PRIVATE, memoryMode(mine.run()));

        // 只持 agent:view 的归属人自己 @：不需要 agent:task:operate
        var bare = enabledAgent("bare");
        imTask("im_m003", "bare", STATUS_ACCEPTED);
        var own = service.startImTurn(bare.id(), "im_m003", "群", "问题", "bare", null);
        assertEquals(Mode.PRIVATE, memoryMode(own.run()));
        // 执行中的复核同样通过：发起人就是归属人，持 agent:view 即可
        var active = activate(own.run());
        assertDoesNotThrow(() -> store.requireActive(active.id(), owner(active)));
    }

    /** 记忆模式对各来源的取值：AGENT_TASK 之外一行没变。 */
    @Test
    void memoryModeKeepsEveryExistingSourceUnchanged() {
        var agent = mapper.findAgent(enabledAgent("owner").id());
        var chat = chat(USER_SOURCE, null, "owner");
        assertEquals(Mode.PRIVATE, AgentMemoryPolicy.mode(chat, agent, "owner", null));
        assertEquals(Mode.NONE, AgentMemoryPolicy.mode(chat, agent, "member", null), "USER：不是创建人或归属人");
        assertEquals(Mode.SCOPED, AgentMemoryPolicy.mode(chat, agent, "owner", SCOPE));
        assertEquals(Mode.NONE, AgentMemoryPolicy.mode(chat(SCHEDULE, null, "owner"), agent, "owner", null));
        assertEquals(Mode.CONTROLLED, AgentMemoryPolicy.mode(chat(SCHEDULE, "attempt-1", "owner"), agent, "owner", null));
        assertEquals(Mode.CONTROLLED, AgentMemoryPolicy.mode(chat(AgentConversationEntity.COLLAB, "attempt-1", "owner"), agent, "owner", null));
        assertEquals(Mode.NONE, AgentMemoryPolicy.mode(chat(INTAKE_DEV, "277", "owner"), agent, "owner", null));
        assertEquals(Mode.NONE, AgentMemoryPolicy.mode(chat(ISSUE_FIX, "9", "owner"), agent, "owner", null));
        assertEquals(Mode.NONE, AgentMemoryPolicy.mode(chat(SIGNAL, "SIGNAL:BL000012:TEST:1:1", "owner"), agent, "owner", null));
        assertEquals(Mode.SCOPED, AgentMemoryPolicy.mode(chat(SIGNAL, "SIGNAL:BL000012:TEST:1:1", "owner"), agent, "owner", SCOPE));
        assertEquals(Mode.NONE, AgentMemoryPolicy.mode(chat(AgentConversationEntity.ORG_TASK, "org-1", "owner"), agent, "owner", null));
        assertEquals(Mode.SCOPED, AgentMemoryPolicy.mode(chat(AgentConversationEntity.ORG_TASK, "org-1", "owner"), agent, "owner", SCOPE));
        assertEquals(Mode.NONE, AgentMemoryPolicy.mode(chat(AgentConversationEntity.ORG_REPORT, "org-1", "owner"), agent, "owner", SCOPE));
        assertEquals(Mode.SCOPED, AgentMemoryPolicy.mode(chat(AgentConversationEntity.TICKET_RECHECK, "7", "owner"), agent, "owner", SCOPE));
        assertEquals(Mode.NONE, AgentMemoryPolicy.mode(chat("SOMETHING_ELSE", "x", "owner"), agent, "owner", SCOPE), "清单外的来源一律不读不写");
        // 新增的分支
        assertEquals(Mode.PRIVATE, AgentMemoryPolicy.mode(chat(AgentConversationEntity.AGENT_TASK, "im_1", "owner"), agent, "owner", null));
        assertEquals(Mode.NONE, AgentMemoryPolicy.mode(chat(AgentConversationEntity.AGENT_TASK, "im_1", "member"), agent, "member", null));
    }

    /** 轮次记录里的模型是传入的值，运行记录里能看到；不传沿用员工自己的模型；写不进去的模型在入队前就拒绝。 */
    @Test
    void imTurnWritesTheModelIntoTheRunSnapshot() {
        useCliChannel();
        var agent = enabledAgent("owner");
        // 不指定模型：沿用员工自己的模型，会话上不写覆盖值
        imTask("im_p001", "member", STATUS_ACCEPTED);
        var plain = service.startImTurn(agent.id(), "im_p001", "群", "问题", "member", null);
        assertNull(mapper.findConversation(plain.conversationId()).model());
        assertEquals("first-model", json.readValue(plain.run().configurationJson(), AgentConfiguration.class).model());

        // 会话级覆盖只换模型名，接入仍是员工自己的：别的接入上的模型写不进去
        imTask("im_p002", "member", STATUS_ACCEPTED);
        assertEquals("所选模型不在该数字员工当前的 AI 接入上，不能用于平台任务轮次", assertThrows(IllegalArgumentException.class, () ->
                service.startImTurn(agent.id(), "im_p002", "群", "问题", "member",
                        new AgentConfigurationModelService.Selection(2L, "new-provider/glm-5.4", "high"))).getMessage());
        assertNull(imTasks.findByImTaskId("im_p002").getConversationId());
        // 与页面换模型同一套格式校验
        imTask("im_p003", "member", STATUS_ACCEPTED);
        assertThrows(IllegalArgumentException.class, () -> service.startImTurn(agent.id(), "im_p003", "群", "问题", "member",
                new AgentConfigurationModelService.Selection(1L, "bad model$", "high")));
        assertNull(imTasks.findByImTaskId("im_p003").getConversationId());

        // API 接入不支持会话级模型（沿用现有口径）；不指定模型则照常发起
        provider.setChannelType("API");
        provider.setCliType(null);
        imTask("im_p004", "member", STATUS_ACCEPTED);
        assertThrows(IllegalArgumentException.class, () -> service.startImTurn(agent.id(), "im_p004", "群", "问题", "member",
                new AgentConfigurationModelService.Selection(1L, "new-provider/glm-5.4", "high")));
        imTask("im_p005", "member", STATUS_ACCEPTED);
        var api = service.startImTurn(agent.id(), "im_p005", "群", "问题", "member", null);
        assertEquals("QUEUED", api.run().status());
        assertEquals("first-model", json.readValue(api.run().configurationJson(), AgentConfiguration.class).model());
    }

    /** 企业工具的复核没有动：仍是「发起人和归属人两边都要有」，且非归属人发起的轮次到不了企业工具。 */
    @Test
    void enterpriseToolCheckStillRequiresBothSides() {
        // 发起人是管理员（有权限），但员工的归属人 third 没有这项权限：拒绝
        var third = enabledAgent("third");
        imTask("im_e001", "owner", STATUS_ACCEPTED);
        var adminAsked = service.startImTurn(third.id(), "im_e001", "群", "问题", "owner", null);
        var denied = assertThrows(AccessDeniedException.class, () -> access.requireExecution(context(adminAsked.run()),
                "monitor.scenario.execute", Set.of("ops:accounting:run")));
        assertEquals("无权使用工具: monitor.scenario.execute", denied.getMessage());
        // 普通同事发起的轮次：企业工具照旧要求发起人是归属人或 agent:manage
        var agent = enabledAgent("owner");
        imTask("im_e002", "member", STATUS_ACCEPTED);
        var theirs = service.startImTurn(agent.id(), "im_e002", "群", "问题", "member", null);
        assertEquals("无权访问该数字员工", assertThrows(AccessDeniedException.class, () -> access.requireExecution(context(theirs.run()),
                "monitor.scenario.execute", Set.of("ops:accounting:run"))).getMessage());
    }

    /** 回归：接入平台分支装上以后，USER、SCHEDULE、SIGNAL、INTAKE_DEV、ISSUE_FIX 的准入与执行中复核都不变。 */
    @Test
    void existingSourcesKeepTheirAdmission() {
        var agent = enabledAgent("owner");
        // USER：照旧要求 agent:task:operate，且发起人须是归属人或 agent:manage
        var conversation = service.create(agent.id(), new AgentConversationCreateRequest("人工对话"), "owner");
        assertEquals("缺少权限: agent:task:operate", assertThrows(AccessDeniedException.class, () ->
                workbench.enqueueTurn(agent.id(), conversation.id(), null, "chat:a", "目标", "member")).getMessage());
        assertEquals("无权访问该数字员工", assertThrows(AccessDeniedException.class, () ->
                workbench.enqueueTurn(agent.id(), conversation.id(), null, "chat:b", "目标", "operator")).getMessage());
        var sent = service.send(agent.id(), conversation.id(), new AgentMessageSendRequest("你好", "u1"), "owner");
        var userTurn = mapper.findRun(sent.run().id());
        assertEquals(USER_SOURCE, mapper.findConversation(userTurn.conversationId()).source());
        assertEquals(Mode.PRIVATE, memoryMode(userTurn));

        // SCHEDULE：归属人照旧每次新开会话；非归属人照旧被拒
        var scheduled = service.startSystemTurn(agent.id(), SCHEDULE, null, "定时执行", "巡检指令", "owner");
        assertEquals("无权访问该数字员工", assertThrows(AccessDeniedException.class, () ->
                service.startSystemTurn(agent.id(), SCHEDULE, null, "定时执行", "巡检指令", "operator")).getMessage());
        assertEquals("缺少权限: agent:task:operate", assertThrows(AccessDeniedException.class, () ->
                service.startSystemTurn(agent.id(), SCHEDULE, null, "定时执行", "巡检指令", "member")).getMessage());
        assertEquals(Mode.NONE, memoryMode(scheduled.run()));

        // SIGNAL：受范围的平台轮次照旧按归属关系准入
        var signal = service.startPatrolTurn(agent.id(), SIGNAL, "SIGNAL:BL000012:TEST:20806:1", "信号核实", "核实任务", "owner", SCOPE);
        assertEquals("无权访问该数字员工", assertThrows(AccessDeniedException.class, () -> service.startPatrolTurn(agent.id(), SIGNAL,
                "SIGNAL:BL000012:TEST:20806:2", "信号核实", "核实任务", "operator", SCOPE)).getMessage());
        assertEquals(Mode.SCOPED, memoryMode(signal.run()));

        // INTAKE_DEV：照旧按关联对象复用会话；sourceRef 撞上平台任务号也不会被当成平台任务轮次
        var dev = service.startSystemTurn(agent.id(), INTAKE_DEV, "277", "需求 AI 开发", "开发指令", "owner");
        assertEquals(dev.conversationId(), service.startSystemTurn(agent.id(), INTAKE_DEV, "277", "需求 AI 开发", "重试", "owner").conversationId());
        assertEquals("无权访问该数字员工", assertThrows(AccessDeniedException.class, () ->
                service.startSystemTurn(agent.id(), INTAKE_DEV, "278", "需求 AI 开发", "开发指令", "operator")).getMessage());
        imTask("im_x001", "member", STATUS_ACCEPTED);
        jdbc.update("UPDATE pm_agent_integration_task SET conversation_id=? WHERE platform_task_id='im_x001'", conversation.id());
        assertEquals("缺少权限: agent:task:operate", assertThrows(AccessDeniedException.class, () ->
                service.startSystemTurn(agent.id(), INTAKE_DEV, "im_x001", "需求 AI 开发", "开发指令", "member")).getMessage());
        assertEquals(Mode.NONE, memoryMode(dev.run()));

        // ISSUE_FIX
        var fix = service.startSystemTurn(agent.id(), ISSUE_FIX, "9", "问题修复", "修复指令", "owner");
        assertEquals(Mode.NONE, memoryMode(fix.run()));

        // 未知来源照旧不能由系统发起
        assertThrows(IllegalArgumentException.class, () ->
                service.startSystemTurn(agent.id(), "UNKNOWN", "x", "标题", "内容", "owner"));
        // 这些来源的轮次执行中照旧通过（发起人是归属人）
        for (var run : List.of(userTurn, scheduled.run(), signal.run(), dev.run(), fix.run())) {
            var active = activate(run);
            assertDoesNotThrow(() -> store.requireActive(active.id(), owner(active)), run.triggerKey());
        }
        // 人工 1 轮、定时 1 轮、信号 1 轮、需求开发 2 轮（重试同一会话）、问题修复 1 轮
        assertEquals(6L, mapper.countRunsByAgent(agent.id()));
    }

    // ---- 造数 ----

    private static final String USER_SOURCE = AgentConversationEntity.USER;

    private static AgentConversationEntity chat(String source, String sourceRef, String createdBy) {
        return new AgentConversationEntity("c", "a", "标题", null, null, 0, createdBy, 0,
                LocalDateTime.of(2026, 12, 24, 9, 0), LocalDateTime.of(2026, 12, 24, 9, 0), source, sourceRef);
    }

    private AgentImTaskEntity imTask(String imTaskId, String requester, String status) {
        var task = new AgentImTaskEntity();
        task.setBindingId(1L);
        task.setImTaskId(imTaskId);
        task.setImGroupId("grp_workhub");
        task.setImGroupName("联调测试群");
        task.setSenderId(requester);
        task.setSenderDisplayName(requester + "的显示名");
        task.setRequesterUsername(requester);
        task.setStatus(status);
        task.setReportAttempts(0);
        task.setImAcceptBefore(now.plusMinutes(4));
        task.setAcceptedAt(status.equals(STATUS_RECEIVED) ? null : now);
        task.setCreatedAt(now.minusMinutes(1));
        task.setUpdatedAt(now);
        imTasks.insert(task);
        return task;
    }

    private String conversationRow(String agentId, String sourceRef, String createdBy) {
        String id = UUID.randomUUID().toString();
        mapper.insertConversation(new AgentConversationEntity(id, agentId, "伪造的平台任务会话", null, null, 0, createdBy, 0, now, now,
                AgentConversationEntity.AGENT_TASK, sourceRef));
        return id;
    }

    private AgentDefinitionResponse enabledAgent(String owner) {
        var configuration = new AgentConfiguration("石浩分身", "替归属人回答同事的日常问题", 1L, "first-model", List.of(SCOPE), null);
        var created = workbench.create(new AgentSaveRequest(null, configuration), owner);
        return workbench.setEnabled(created.id(), created.version(), true, owner);
    }

    private void useCliChannel() {
        provider.setChannelType("CLI");
        provider.setCliType("ZCODE");
        provider.setDefaultModel("new-provider/glm-5.3");
        provider.setDefaultReasoningLevel("medium");
    }

    /** 模拟执行器领取：状态置为执行中，带租约与工具令牌。 */
    private AgentRunEntity activate(AgentRunEntity run) {
        jdbc.update("UPDATE pm_agent_run SET status='RUNNING', owner_token=?, tool_token=?, lease_until=? WHERE id=?",
                owner(run), "turn-" + run.id(), now.plusMinutes(10), run.id());
        return mapper.findRun(run.id());
    }

    private static String owner(AgentRunEntity run) { return "owner-" + run.id(); }

    private Mode memoryMode(AgentRunEntity run) { return mapper.memoryContext(run.id()).memoryMode(); }

    private AgentToolContext context(AgentRunEntity run) {
        return new AgentToolContext(run.id(), run.agentId(), run.requestedBy(), null,
                json.readValue(run.configurationJson(), AgentConfiguration.class),
                json.readValue(run.specificationJson(), AgentRunSpec.class));
    }

    @SuppressWarnings("unchecked")
    private static <T> T proxy(T target, TransactionInterceptor interceptor) {
        var factory = new ProxyFactory(target);
        factory.addAdvice(interceptor);
        return (T) factory.getProxy();
    }
}
