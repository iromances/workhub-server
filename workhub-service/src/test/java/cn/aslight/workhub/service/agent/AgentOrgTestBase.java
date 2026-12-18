package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.agent.AgentMonitorRunMapper;
import cn.aslight.workhub.dao.agent.AgentOrgRelationMapper;
import cn.aslight.workhub.dao.agent.AgentOrgTaskMapper;
import cn.aslight.workhub.dao.agent.AgentReportMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.dao.system.DictMapper;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentConversationCreateRequest;
import cn.aslight.workhub.model.agent.AgentDefinitionResponse;
import cn.aslight.workhub.model.agent.AgentMessageSendRequest;
import cn.aslight.workhub.model.agent.AgentOrgTaskEntity;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.agent.AgentSaveRequest;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.model.project.BusinessLineEntity;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.ai.AiProviderConfigService;
import cn.aslight.workhub.service.auth.PermissionContextService;
import org.apache.ibatis.session.Configuration;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.annotation.AnnotationTransactionAttributeSource;
import org.springframework.transaction.interceptor.TransactionInterceptor;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.request.RequestAttributes;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.sql.Connection;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 数字员工组织关系（REQ-2f35ccc2）的测试基座：真实迁移（含组织关系与组织任务两张表）、生产 Mapper 与 Spring 事务，
 * 不连接业务数据库、不调用 AI。口径同 {@link AgentWorkbenchServiceTest}：admin 是管理员；alice、bob、carol 是普通用户，
 * 可以建立自己的员工但没有 agent:manage；viewer 只读。业务线 BL000012（TEST、PROD）与 BL000013（PROD）启用，BL000099 停用。
 */
abstract class AgentOrgTestBase {
    static final List<String> OWNER_GRANTS = List.of("agent:view", "agent:manage", "agent:task:view", "agent:task:operate");
    static final List<String> USER_GRANTS = List.of("agent:view", "agent:task:view", "agent:task:operate");
    final ObjectMapper json = new ObjectMapper();
    final MutableClock clock = new MutableClock(Instant.parse("2026-12-18T12:00:00Z"));
    final AgentScope test = new AgentScope("BL000012", "TEST");
    final AgentScope prod = new AgentScope("BL000012", "PROD");
    final AgentScope other = new AgentScope("BL000013", "PROD");
    final Map<Long, List<String>> grants = new ConcurrentHashMap<>();
    final Map<String, BusinessLineEntity> linesByName = new LinkedHashMap<>();

    private Connection keepAlive;
    private MockHttpServletRequest request;
    private RequestAttributes previous;
    JdbcTemplate jdbc;
    DataSourceTransactionManager manager;
    TransactionTemplate transaction;
    AgentMapper mapper;
    AgentReportMapper reportMapper;
    AgentOrgRelationMapper relations;
    AgentOrgTaskMapper taskMapper;
    BusinessLineMapper lines;
    AgentAccessService access;
    AgentWorkbenchService workbench;
    AgentReportService reports;
    AgentConversationService conversations;
    AgentRunStore store;
    AgentOrganizationService organization;
    AgentOrgTasks orgTasks;

    @BeforeEach
    void setUpOrgSchema() throws Exception {
        var dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=5000");
        keepAlive = dataSource.getConnection();
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("CREATE TABLE sys_permission(permission_code VARCHAR(100) PRIMARY KEY,permission_name VARCHAR(100),permission_type VARCHAR(30),parent_code VARCHAR(100),route_path VARCHAR(200),sort_order INT,enabled INT,remark VARCHAR(500))");
        jdbc.execute("CREATE TABLE sys_role(id BIGINT PRIMARY KEY,role_code VARCHAR(100))");
        jdbc.execute("CREATE TABLE sys_role_permission(role_id BIGINT,permission_code VARCHAR(100),UNIQUE(role_id,permission_code))");
        jdbc.update("INSERT INTO sys_role VALUES (1,'SUPER_ADMIN')");
        Path migrations = Path.of("../workhub-bootstrap/src/main/resources/db/schema/mysql");
        ScriptUtils.executeSqlScript(keepAlive, new FileSystemResource(migrations.resolve("V20261104_014200__add_agent_workbench.sql")));
        ScriptUtils.executeSqlScript(keepAlive, new FileSystemResource(migrations.resolve("V20261114_200000__add_agent_issue.sql")));
        ScriptUtils.executeSqlScript(keepAlive, new FileSystemResource(migrations.resolve("V20261122_150000__agent_structured_reports.sql")));
        AgentConversationSchema.apply(keepAlive);
        AgentChatOnlySchema.upgradeToChatOnly(keepAlive, jdbc);
        ScriptUtils.executeSqlScript(keepAlive, new FileSystemResource(migrations.resolve("V20261218_200000__agent_org_relation.sql")));

        var configuration = new Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(AgentMapper.class);
        configuration.addMapper(AgentReportMapper.class);
        configuration.addMapper(AgentMonitorRunMapper.class);
        configuration.addMapper(AgentOrgRelationMapper.class);
        configuration.addMapper(AgentOrgTaskMapper.class);
        configuration.addMapper(DictMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setConfiguration(configuration);
        var sessions = new SqlSessionTemplate(factory.getObject());
        mapper = sessions.getMapper(AgentMapper.class);
        reportMapper = sessions.getMapper(AgentReportMapper.class);
        relations = sessions.getMapper(AgentOrgRelationMapper.class);
        taskMapper = sessions.getMapper(AgentOrgTaskMapper.class);

        var permissions = mock(PermissionContextService.class);
        when(permissions.requireActiveUser(anyString())).thenAnswer(invocation -> {
            String name = invocation.getArgument(0);
            var user = new SysUserEntity();
            user.setId(switch (name) { case "admin" -> 1L; case "alice" -> 2L; case "bob" -> 3L; case "carol" -> 4L; case "viewer" -> 5L; default -> 9L; });
            user.setUserName(name);
            return user;
        });
        grants.put(1L, OWNER_GRANTS);
        grants.put(2L, USER_GRANTS);
        grants.put(3L, USER_GRANTS);
        grants.put(4L, USER_GRANTS);
        grants.put(5L, List.of("agent:view"));
        grants.put(9L, USER_GRANTS);
        when(permissions.permissionCodes(anyLong())).thenAnswer(invocation -> grants.getOrDefault(invocation.getArgument(0), List.of()));
        lines = mock(BusinessLineMapper.class);
        linesByName.put("BL000012", line("BL000012", true, "TEST,PROD"));
        linesByName.put("BL000013", line("BL000013", true, "PROD"));
        linesByName.put("BL000099", line("BL000099", false, "PROD"));
        when(lines.findByCode(anyString())).thenAnswer(invocation -> linesByName.get(invocation.getArgument(0)));
        when(lines.findAll(nullable(String.class))).thenAnswer(invocation -> List.copyOf(linesByName.values()));
        access = new AgentAccessService(permissions, lines, mapper, json);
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
        manager = new DataSourceTransactionManager(dataSource);
        transaction = new TransactionTemplate(manager);
        var interceptor = new TransactionInterceptor();
        interceptor.setTransactionManager(manager);
        interceptor.setTransactionAttributeSource(new AnnotationTransactionAttributeSource());
        var monitorRuns = sessions.getMapper(AgentMonitorRunMapper.class);
        workbench = proxy(new AgentWorkbenchService(mapper, access, providers,
                new cn.aslight.workhub.service.payment.PaymentCryptoService(cryptoProperties), json, clock), interceptor);
        reports = proxy(new AgentReportService(reportMapper, json), interceptor);
        workbench.setReports(reports);
        workbench.setMonitorRuns(monitorRuns);
        conversations = proxy(new AgentConversationService(mapper, access, workbench, reports, monitorRuns, json, clock), interceptor);
        var processes = mock(AgentCliProcessProbe.class);
        when(processes.observe(any(), any(), any())).thenReturn("REMOTE_HOST");
        store = proxy(new AgentRunStore(mapper, json, access, new AgentToolData(json), providers, processes, clock), interceptor);
        organization = proxy(new AgentOrganizationService(mapper, relations, access, lines, store, reportMapper, json, clock), interceptor);
        orgTasks = proxy(new AgentOrgTasks(mapper, taskMapper, relations, conversations, store, access, json, manager, clock), interceptor);
        // 生产环境里这几处是延迟注入的字段，这里按同样的方式装配
        organization.setTasks(orgTasks);
        workbench.setOrganization(organization);
        workbench.setOrgTasks(orgTasks);
        ReflectionTestUtils.setField(access, "orgTasks", orgTasks);
        ReflectionTestUtils.setField(conversations, "orgTasks", orgTasks);
        // 受控协作未启用：带范围的系统轮次只有组织任务这一条路径，其余来源一律被拒
        var patrol = mock(cn.aslight.workhub.service.collaboration.PatrolEvidence.class);
        doThrow(new AccessDeniedException("受控协作轮次")).when(patrol).validateDispatch(any(), any(), any(), any());
        ReflectionTestUtils.setField(workbench, "patrolEvidence", patrol);
        ReflectionTestUtils.setField(access, "patrol", patrol);

        // 工具请求带本轮令牌（地址参数 turn）
        request = new MockHttpServletRequest();
        previous = RequestContextHolder.getRequestAttributes();
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    @AfterEach
    void closeOrgSchema() throws Exception {
        RequestContextHolder.setRequestAttributes(previous);
        keepAlive.close();
    }

    private static BusinessLineEntity line(String code, boolean enabled, String environments) {
        var line = new BusinessLineEntity();
        line.setBusinessLineCode(code);
        line.setEnabled(enabled);
        line.setSupportedEnvironments(environments);
        return line;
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
        var configuration = new AgentConfiguration(name, "负责" + name + "相关业务线巡检的数字员工", 1L, "model", scopes, 20, 60, 1);
        var created = workbench.create(new AgentSaveRequest(null, configuration, null), owner);
        return workbench.setEnabled(created.id(), created.version(), true, owner);
    }

    /** 把员工的授权范围改成指定值，返回更新后的员工。 */
    AgentDefinitionResponse rescope(AgentDefinitionResponse agent, List<AgentScope> scopes, String user) {
        var current = workbench.detail(agent.id(), user).configuration();
        var configuration = new AgentConfiguration(current.name(), current.description(), current.providerConfigId(), current.model(),
                scopes, current.maxSteps(), current.maxRunSeconds(), current.maxConcurrentRuns(), current.alertLevel(), current.alertChannels());
        return workbench.update(agent.id(), new AgentSaveRequest(agent.version(), configuration, null), user);
    }

    /** 在员工的新会话里由 user 发起一轮，并把这一轮置为执行中（带工具令牌）。 */
    AgentRunEntity startTurn(AgentDefinitionResponse agent, String user) {
        var conversation = conversations.create(agent.id(), new AgentConversationCreateRequest("巡检"), user);
        var turn = conversations.send(agent.id(), conversation.id(),
                new AgentMessageSendRequest("开始巡检", "key-" + UUID.randomUUID()), user);
        return activate(turn.run().id());
    }

    /** 模拟执行器领取并开始执行：状态置为执行中，带租约与工具令牌。 */
    AgentRunEntity activate(String runId) {
        jdbc.update("UPDATE pm_agent_run SET status='RUNNING', owner_token=?, tool_token=?, lease_until=? WHERE id=?",
                owner(runId), token(runId), LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).plusMinutes(10), runId);
        return mapper.findRun(runId);
    }

    /** 让之后的工具调用都带上这一轮的令牌。 */
    AgentRunEntity useToken(AgentRunEntity run) {
        request.setParameter("turn", run.toolToken());
        return run;
    }

    /** 去掉令牌，模拟没有在轮次里的调用。 */
    void clearToken() { request.removeParameter("turn"); }

    static String owner(String runId) { return "owner-" + runId; }

    static String token(String runId) { return "turn-" + runId; }

    /** 时钟的当前时刻（各服务都按 UTC 记时间）。 */
    java.time.LocalDateTime utc() { return LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC); }

    /** 员工会话里的全部消息，按顺序。 */
    List<String> messageTexts(String conversationId) {
        return mapper.listConversationMessages(conversationId).stream().map(message -> message.content()).toList();
    }

    AgentOrgTaskEntity task(String id) { return taskMapper.find(id); }

    /** 给员工的执行中轮次一个正常结束并提交一份正式报告（report-v2 样例，标题可指定）。 */
    void finishWithReport(AgentRunEntity run, String title) { finishWithReport(run, title, null); }

    /** 同上，结论可指定（验证投影的文本截断）。 */
    void finishWithReport(AgentRunEntity run, String title, String conclusion) {
        transaction.executeWithoutResult(status -> {
            store.finishChat(run.id(), owner(run.id()), "巡检完成", null, null, null);
            try {
                var result = AgentReportContractTest.fixture();
                var report = (ObjectNode) result.path("report");
                report.put("title", title);
                if (conclusion != null) report.put("conclusion", conclusion);
                reports.save(mapper.findRun(run.id()), result, null);
            } catch (Exception ex) {
                throw new IllegalStateException(ex);
            }
        });
    }

    /** 可拨动的时钟：验证逾期、每日数量这类按时间判断的分支。 */
    static final class MutableClock extends Clock {
        private Instant at;
        MutableClock(Instant at) { this.at = at; }
        @Override public ZoneId getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return at; }
        void advance(long seconds) { at = at.plusSeconds(seconds); }
    }
}
