package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.agent.AgentMonitorRunMapper;
import cn.aslight.workhub.dao.agent.AgentReportMapper;
import cn.aslight.workhub.dao.collaboration.A2aStore;
import cn.aslight.workhub.dao.collaboration.CollaborationStore;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.dao.system.DictMapper;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentConversationCreateRequest;
import cn.aslight.workhub.model.agent.AgentDefinitionResponse;
import cn.aslight.workhub.model.agent.AgentMessageSendRequest;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.model.collaboration.A2a;
import cn.aslight.workhub.model.collaboration.A2a.Delegation;
import cn.aslight.workhub.model.collaboration.A2a.GrantInput;
import cn.aslight.workhub.model.collaboration.A2a.GrantView;
import cn.aslight.workhub.model.collaboration.Collaboration.Subject;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.ai.AiProviderConfigService;
import cn.aslight.workhub.service.agent.AgentAccessService;
import cn.aslight.workhub.service.agent.AgentConversationService;
import cn.aslight.workhub.service.agent.AgentReportService;
import cn.aslight.workhub.service.agent.AgentWorkbenchService;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.system.SystemAuditService;
import org.apache.ibatis.session.Configuration;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.function.Executable;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.sql.Connection;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * REQ-79894896 员工委派（T-09 至 T-13）的测试基座：H2（MODE=MySQL）上执行真实的 agent 建表步骤、协作迁移与 A2A 迁移，
 * 生产 Mapper 与 Spring 事务；对端是 {@link FakeA2aPeer}；时钟可拨动。不连接业务数据库、不调用 AI。
 * admin、beta、gamma 是协作管理员（agent:view、agent:manage、agent:task:operate）；alice、bob、carol 是普通用户，
 * 可以建立自己的员工但没有 agent:manage；viewer 只读；outsider 没有任何权限。口径同 AgentOrgTestBase。
 */
abstract class A2aDelegationTestBase {
    static final String ADMIN = "admin", SECOND = "beta", THIRD = "gamma", OWNER = "alice", COLLEAGUE = "bob", VIEWER = "viewer";
    static final List<String> ADMIN_GRANTS = List.of("agent:view", "agent:manage", "agent:task:view", "agent:task:operate");
    static final List<String> USER_GRANTS = List.of("agent:view", "agent:task:view", "agent:task:operate");
    /** 对端别名（即连接表里的凭据引用名）、对端登记的身份与令牌。 */
    static final String ALIAS = "peer-a", PRINCIPAL = "partner-service", TOKEN = "wh_a2a_peer_token_secret";
    final ObjectMapper json = new ObjectMapper();
    final MutableClock clock = new MutableClock(Instant.parse("2026-12-24T03:00:00Z"));
    final AgentScope test = new AgentScope("BL000012", "TEST");
    final SystemAuditService audit = mock(SystemAuditService.class);
    final Map<Long, List<String>> permissions = new ConcurrentHashMap<>();
    private Connection keepAlive;
    private MockHttpServletRequest request;
    private RequestAttributes previous;
    JdbcTemplate jdbc;
    DataSourceTransactionManager manager;
    CollaborationStore collab;
    A2aStore a2a;
    AgentMapper mapper;
    AgentAccessService access;
    AiProviderConfigService providers;
    AgentWorkbenchService workbench;
    AgentReportService reports;
    AgentConversationService conversations;
    CollaborationSwitches switches;
    CollaborationCommands cmd;
    CollaborationAccess acl;
    PeerRegistry peers;
    A2aProperties properties;
    A2aDelegations delegations;
    A2aDelegationGrants grants;
    String team;
    /** 最近一次登记的对端号。 */
    String peerId;

    @BeforeEach
    void setUpDelegation() throws Exception {
        var dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=5000");
        keepAlive = dataSource.getConnection();
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE sys_permission(permission_code VARCHAR(100) PRIMARY KEY,permission_name VARCHAR(100),permission_type VARCHAR(30),parent_code VARCHAR(100),route_path VARCHAR(200),sort_order INT,enabled INT,remark VARCHAR(500))");
        jdbc.execute("CREATE TABLE sys_role(id BIGINT PRIMARY KEY,role_code VARCHAR(100))");
        jdbc.execute("CREATE TABLE sys_role_permission(role_id BIGINT,permission_code VARCHAR(100),UNIQUE(role_id,permission_code))");
        jdbc.update("INSERT INTO sys_role VALUES (1,'SUPER_ADMIN')");
        for (String file : List.of("V20261104_014200__add_agent_workbench.sql", "V20261114_200000__add_agent_issue.sql",
                "V20261122_150000__agent_structured_reports.sql"))
            ScriptUtils.executeSqlScript(keepAlive, new FileSystemResource(A2aTestSupport.migration(file)));
        A2aTestSupport.agentSchema(keepAlive, jdbc);
        // PeerTraffic 用数据库时钟算滚动窗口；H2 没有这个函数，换成当前时间。
        jdbc.execute("CREATE ALIAS IF NOT EXISTS UTC_TIMESTAMP FOR \"" + A2aTestSupport.class.getName() + ".utcTimestamp\"");
        A2aTestSupport.collaborationSchema(keepAlive);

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

        var context = mock(PermissionContextService.class);
        when(context.requireActiveUser(anyString())).thenAnswer(invocation -> {
            String name = invocation.getArgument(0);
            var user = new SysUserEntity();
            user.setId(switch (name) { case ADMIN -> 1L; case OWNER -> 2L; case COLLEAGUE -> 3L; case "carol" -> 4L; case VIEWER -> 5L; case "outsider" -> 6L; case THIRD -> 7L; default -> 9L; });
            user.setUserName(name);
            return user;
        });
        permissions.put(1L, ADMIN_GRANTS);
        permissions.put(2L, USER_GRANTS);
        permissions.put(3L, USER_GRANTS);
        permissions.put(4L, USER_GRANTS);
        permissions.put(5L, List.of("agent:view"));
        // outsider 是没有任何权限的登录用户。
        permissions.put(6L, List.of());
        permissions.put(7L, ADMIN_GRANTS);
        permissions.put(9L, ADMIN_GRANTS);
        when(context.permissionCodes(anyLong())).thenAnswer(invocation -> permissions.getOrDefault(invocation.getArgument(0), List.of()));
        var lines = mock(BusinessLineMapper.class);
        var line = new BusinessLineEntity();
        line.setBusinessLineCode("BL000012");
        line.setEnabled(true);
        line.setSupportedEnvironments("TEST,PROD");
        when(lines.findByCode(anyString())).thenReturn(line);
        when(lines.findAll(nullable(String.class))).thenReturn(List.of(line));
        access = new AgentAccessService(context, lines, mapper, json);
        providers = mock(AiProviderConfigService.class);
        var provider = new AiProviderConfigEntity();
        provider.setId(1L);
        provider.setEnabled(true);
        provider.setChannelType("API");
        provider.setDefaultModel("configured-model");
        when(providers.requireExisting(1L)).thenReturn(provider);
        when(providers.getEnabledById(1L)).thenReturn(provider);
        manager = new DataSourceTransactionManager(dataSource);
        collab = new CollaborationStore(jdbc);
        a2a = new A2aStore(jdbc);
        var interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(manager);
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var monitorRuns = sessions.getMapper(AgentMonitorRunMapper.class);
        reports = proxy(new AgentReportService(sessions.getMapper(AgentReportMapper.class), json), interceptor);
        // 受控协作的轮次准入不在本需求的范围：这里一律拒绝，回报会话走普通准入。
        var patrol = mock(PatrolEvidence.class);
        doThrow(new AccessDeniedException("受控协作轮次")).when(patrol).validateDispatch(any(), any(), any(), any());
        var workbenchTarget = new AgentWorkbenchService(mapper, access, providers, json);
        ReflectionTestUtils.setField(workbenchTarget, "patrolEvidence", patrol);
        workbenchTarget.setReports(reports);
        workbenchTarget.setMonitorRuns(monitorRuns);
        workbench = proxy(workbenchTarget, interceptor);
        var conversationsTarget = new AgentConversationService(mapper, access, workbench, reports, monitorRuns, json);
        ReflectionTestUtils.setField(conversationsTarget, "patrolEvidence", patrol);
        conversations = proxy(conversationsTarget, interceptor);

        team = id();
        jdbc.update("""
                insert into pm_collab_team(id,name,kind,leader_agent_id,takeover_user,enabled,auto_review,valid_until,version,created_by,updated_at)
                values(?,?,?,?,'leader',true,false,?,1,?,?)
                """, team, "委派测试团队-" + team.substring(0, 8), "INSPECTION", "leader-" + team.substring(0, 8),
                utc().plusDays(2), ADMIN, utc());
        // 默认沿用隔离试点：治理与对外入口关闭，只接受回环地址；数字员工委派开启。
        open(false, false, true, "");

        // 工具请求带本轮令牌（地址参数 turn）
        request = new MockHttpServletRequest();
        previous = RequestContextHolder.getRequestAttributes();
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    @AfterEach
    void closeDelegation() throws Exception {
        RequestContextHolder.setRequestAttributes(previous);
        keepAlive.close();
    }

    /**
     * 开关与目的地。governance 是治理开关；publicEntry 是对外入口开关，打开后白名单内的非回环对端可以登记；
     * delegation 是数字员工委派开关；allowedHosts 是出站目的地白名单。协作、派发、协助与 A2A 四个开关始终开启。
     */
    void open(boolean governance, boolean publicEntry, boolean delegation, String allowedHosts) {
        open(new CollaborationSwitches(true, true, true, true, governance), publicEntry, delegation, allowedHosts);
    }

    /** 同上，协作开关逐个指定（enabled、dispatch、assistance、a2a、governance）。 */
    void open(CollaborationSwitches collaboration, boolean publicEntry, boolean delegation, String allowedHosts) {
        switches = collaboration;
        properties = new A2aProperties("", "", 20, 20, 1800, allowedHosts, publicEntry, delegation);
        cmd = new CollaborationCommands(collab, switches, json, manager, clock);
        acl = new CollaborationAccess(access, mapper, cmd);
        peers = new PeerRegistry(cmd, acl);
        peers.setA2aProperties(properties);
        peers.setCredentials(A2aPeerCredentials.none());
        delegations = new A2aDelegations(cmd, a2a, mapper, access, acl, peers);
        delegations.setProperties(properties);
        delegations.setAudit(audit);
        delegations.setConversations(conversations);
        grants = new A2aDelegationGrants(cmd, a2a, acl, mapper, peers);
        grants.setAudit(audit);
    }

    /** 把引用名的令牌放进配置（应用启动时绑定一次的那一份）。 */
    void configToken(String reference, String token) {
        peers.setCredentials(new A2aPeerCredentials(new MockEnvironment().withProperty(A2aPeerCredentials.PREFIX + "." + reference, token)));
    }

    @SuppressWarnings("unchecked")
    private <T> T proxy(T target, TransactionInterceptor interceptor) {
        var factory = new ProxyFactory(target);
        factory.addAdvice(interceptor);
        return (T) factory.getProxy();
    }

    // ---- 造数与操作 ----

    /** 建立并启用一名员工；scopes 为空表示未限定授权范围。 */
    AgentDefinitionResponse agent(String name, String owner, List<AgentScope> scopes) {
        var configuration = new AgentConfiguration(name, "负责" + name + "相关业务的数字员工", 1L, "model", scopes, null);
        var created = workbench.create(new cn.aslight.workhub.model.agent.AgentSaveRequest(null, configuration), owner);
        return workbench.setEnabled(created.id(), created.version(), true, owner);
    }

    /** 在员工的新会话里由 user 发起一轮，并把这一轮置为执行中（带工具令牌）。 */
    AgentRunEntity startTurn(AgentDefinitionResponse agent, String user) {
        var conversation = conversations.create(agent.id(), new AgentConversationCreateRequest("处理业务"), user);
        var turn = conversations.send(agent.id(), conversation.id(),
                new AgentMessageSendRequest("帮我处理", "key-" + UUID.randomUUID()), user);
        return activate(turn.run().id());
    }

    /** 模拟执行器领取并开始执行：状态置为执行中，带租约与工具令牌。租约按可调时钟计算，拨动时钟一两天后仍然有效。 */
    AgentRunEntity activate(String runId) {
        jdbc.update("UPDATE pm_agent_run SET status='RUNNING', owner_token=?, tool_token=?, lease_until=? WHERE id=?",
                owner(runId), token(runId), utc().plusDays(3), runId);
        return mapper.findRun(runId);
    }

    /** 让之后的工具调用都带上这一轮的令牌。 */
    AgentRunEntity useToken(AgentRunEntity run) {
        request.setParameter("turn", run.toolToken());
        return run;
    }

    /** 去掉令牌，模拟不在轮次里的调用。 */
    void clearToken() { request.removeParameter("turn"); }

    /** 换成任意一个令牌（例如受控协作轮次的标识）。 */
    void useRawToken(String token) { request.setParameter("turn", token); }

    static String owner(String runId) { return "owner-" + runId; }

    static String token(String runId) { return "turn-" + runId; }

    /** 时钟的当前时刻（UTC）。 */
    LocalDateTime utc() { return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC); }

    static String id() { return UUID.randomUUID().toString(); }

    /** 登记并启用一个对端：新建、核验、启用。受信连接由宿主注入，地址取对端监听的回环地址；delegationEnabled 是“允许数字员工委派”。 */
    String registerPeer(FakeA2aPeer peer, boolean delegationEnabled) { return registerPeer(peer.base, delegationEnabled); }

    /** endpoint 是受信地址：对端须在这个地址上提供与之一致的卡片。 */
    String registerPeer(String endpoint, boolean delegationEnabled) {
        peers.bindings = List.of(binding(endpoint));
        return registerPeer(delegationEnabled);
    }

    private String registerPeer(boolean delegationEnabled) {
        var admin = Subject.human(ADMIN);
        var created = peers.save(admin, null, new PeerRegistry.Change(id(), null, team, ALIAS, false, false));
        var verified = peers.verify(admin, created.id(), new PeerRegistry.Change(id(), created.version(), team, ALIAS, false));
        peers.save(admin, created.id(), new PeerRegistry.Change(id(), verified.version(), team, ALIAS, true, delegationEnabled));
        peerId = created.id();
        return peerId;
    }

    /** 宿主注入的受信连接：端点、身份与令牌都来自绑定，不来自请求。 */
    private PeerRegistry.Binding binding(String endpoint) {
        return new PeerRegistry.Binding() {
            @Override public String alias() { return ALIAS; }
            @Override public String teamId() { return team; }
            @Override public String principal() { return PRINCIPAL; }
            @Override public URI endpoint() { return URI.create(endpoint); }
            @Override public String token() { return TOKEN; }
            @Override public Instant validUntil() { return clock.instant().plus(Duration.ofDays(1)); }
        };
    }

    /** 新建授权的输入：有效期到次日，默认启用。 */
    GrantInput grantInput(String agentId, boolean text, boolean data, List<String> skills, int dailyLimit) {
        return grantInput(null, agentId, text, data, skills, dailyLimit);
    }

    /** 授权输入；修改时 expectedVersion 是所见到的版本。 */
    GrantInput grantInput(Long expectedVersion, String agentId, boolean text, boolean data, List<String> skills, int dailyLimit) {
        return new GrantInput(id(), expectedVersion, agentId, text, data, skills, dailyLimit, clock.instant().plus(Duration.ofDays(1)), true, null);
    }

    /** 管理员为员工在对端上建立授权，返回授权号。 */
    String grant(AgentDefinitionResponse agent, boolean text, boolean data, List<String> skills, int dailyLimit) {
        return created(grants.save(Subject.human(ADMIN), peerId, null, grantInput(agent.id(), text, data, skills, dailyLimit)), agent.id()).id();
    }

    /** 授权清单里属于该员工的那一条（清单按建立时间排序，时间相同时先后不定）。 */
    GrantView created(List<GrantView> views, String agentId) {
        return views.stream().filter(view -> view.agentId().equals(agentId)).findFirst().orElseThrow();
    }

    // ---- 调用与读取 ----

    /** 以当前令牌的轮次调用工具；args 是键值交替的参数。 */
    Map<String, Object> call(String tool, Object... args) {
        String arguments = json.writeValueAsString(CollaborationRules.fields(args));
        return switch (tool) {
            case A2aTools.DELEGATE -> delegations.delegate(arguments);
            case A2aTools.LIST -> delegations.list(arguments);
            case A2aTools.GET -> delegations.get(arguments);
            case A2aTools.SUPPLY -> delegations.supply(arguments);
            case A2aTools.CANCEL -> delegations.cancel(arguments);
            default -> throw new IllegalArgumentException(tool);
        };
    }

    Map<String, Object> delegate(Object... args) { return call(A2aTools.DELEGATE, args); }

    /** 发起一个文本委派，返回委派号。 */
    String delegateText(String text) { return (String) delegate("peer", ALIAS, "text", text).get("taskId"); }

    Delegation row(String delegationId) { return a2a.delegation(delegationId, false); }

    String status(String delegationId) { return row(delegationId).status(); }

    /**
     * 某个委派的事件，按写入先后。可调时钟不动时各事件的时间相同，所以同一时刻内按 H2 的行号读（它随写入递增）。
     * 生产库里的时间由真实时钟给出，各事件相隔一次网络往返以上，不会落在同一微秒。
     */
    private <T> List<T> events(String delegationId, java.util.function.Function<A2a.Event, T> pick) {
        return a2a.list(A2a.Event.class, "select *,_ROWID_ as seq from pm_a2a_event where target_type='DELEGATION' and target_id=?"
                + " order by created_at,seq", delegationId).stream().sorted(
                java.util.Comparator.comparing((A2a.Event event) -> event.createdAt())).map(pick).toList();
    }

    /** 委派的事件类型，按发生先后。 */
    List<String> events(String delegationId) { return events(delegationId, A2a.Event::eventType); }

    /** 委派事件的说明，按发生先后。 */
    List<String> eventDetails(String delegationId) { return events(delegationId, A2a.Event::detail); }

    /** 回报给员工的轮次：来源 A2A_REPORT、关联该委派的会话里的轮次号。 */
    List<String> reportRuns(String delegationId) {
        return jdbc.queryForList("""
                select r.id from pm_agent_run r join pm_agent_conversation c on c.id=r.conversation_id
                where c.source='A2A_REPORT' and c.source_ref=?
                """, String.class, delegationId);
    }

    /** 员工审计里执行某操作的操作者，按先后。 */
    List<String> auditActors(String action) {
        return jdbc.queryForList("select actor from pm_agent_audit where action=? order by created_at,id", String.class, action);
    }

    /** 员工审计里某操作的载荷（JSON 文本），按先后。 */
    List<String> auditPayloads(String action) {
        return jdbc.queryForList("select payload_json from pm_agent_audit where action=? order by created_at,id", String.class, action);
    }

    /** 协作审计（pm_collab_audit）里的动作，按先后。 */
    List<String> collaborationAudits() {
        return jdbc.queryForList("select action_code from pm_collab_audit order by created_at,id", String.class);
    }

    long delegations() { return a2a.count("select count(*) from pm_a2a_delegation"); }

    /** 调用失败时的原因。成功时测试失败。 */
    static String reason(Executable call) {
        try {
            call.execute();
        } catch (Throwable ex) {
            return ex.getMessage();
        }
        return fail("应当被拒绝");
    }

    /** 可拨动的时钟：验证回查间隔、逾期、每日数量这类按时间判断的分支。 */
    static final class MutableClock extends Clock {
        private Instant at;
        MutableClock(Instant at) { this.at = at; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return at; }
        void advance(long seconds) { at = at.plusSeconds(seconds); }
    }
}
