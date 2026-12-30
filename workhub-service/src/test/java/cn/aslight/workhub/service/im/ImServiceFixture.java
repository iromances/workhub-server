package cn.aslight.workhub.service.im;

import cn.aslight.workhub.config.McpProperties;
import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.dao.im.AgentImBindingMapper;
import cn.aslight.workhub.dao.im.AgentImTaskMapper;
import cn.aslight.workhub.dao.im.AgentIntegrationLinkMapper;
import cn.aslight.workhub.dao.im.ImIdentityMapper;
import cn.aslight.workhub.dao.im.ImPermissionUserMapper;
import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.dao.system.UserMapper;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.agent.AgentDefinitionResponse;
import cn.aslight.workhub.model.agent.AgentSaveRequest;
import cn.aslight.workhub.model.im.AgentImBindingEntity;
import cn.aslight.workhub.model.im.AgentImTaskEntity;
import cn.aslight.workhub.model.im.ImAccess;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.agent.AgentAccessService;
import cn.aslight.workhub.service.agent.AgentConfigurationModelService;
import cn.aslight.workhub.service.agent.AgentWorkbenchService;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.mcp.McpCryptoService;
import cn.aslight.workhub.service.notification.NotificationService;
import cn.aslight.workhub.service.system.SysConfigService;
import cn.aslight.workhub.service.system.SystemAuditService;
import tools.jackson.databind.ObjectMapper;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * REQ-f28567e3 T-05、T-08 服务层测试共用的装配：真实迁移建在 H2 上的绑定表、任务表、账号对应表、关联表，
 * 一个内存里的数字员工表（AgentMapper 与 AgentWorkbenchService 的替身背后就是它），账号与权限的替身，
 * 本地的假接入平台，一个装配好的 {@link AgentIntegrationLinkService}（T-23a），以及注入了它的 {@link ImBindingService}。
 */
final class ImServiceFixture implements AutoCloseable {
    static final String TOKEN = "agt-secret-7f3a9c";
    static final String TOKEN2 = "agt-secret-renewed-2";
    static final String MODEL = "new-provider/glm-5.3-flash";
    static final ObjectMapper JSON = new ObjectMapper();
    static final LocalDateTime NOW = ImServiceTestDatabase.T0;

    final ImFakePlatform platform;
    final ImServiceTestDatabase db;
    final ImTestClock clock = new ImTestClock(NOW.toInstant(java.time.ZoneOffset.UTC));
    final Map<String, AgentDefinitionEntity> agentStore = new LinkedHashMap<>();
    final Set<String> sharedAgents = new LinkedHashSet<>();
    /** 记下的审计：动作 + payload。 */
    final List<String> audits = new ArrayList<>();
    /** 系统配置 agent.integration 这组的内容，用例按需改。 */
    final Map<String, String> configValues = new HashMap<>();
    final AgentMapper agents;
    final AgentWorkbenchService workbench;
    final AgentConfigurationModelService models;
    final NotificationService notifications;
    final ImPermissionUserMapper permissionUsers;
    final McpCryptoService crypto = new McpCryptoService(new McpProperties());
    final ImIdentityService identities;
    final AgentAccessService access;
    final ImAgentClient client;
    final AgentImBindingMapper bindings;
    final AgentImTaskMapper tasks;
    final AgentIntegrationLinkMapper links;
    final UserMapper users;
    final ImIdentityMapper identityMapper;
    final AgentIntegrationLinkService linkService;
    final ImBindingService bindingService;
    private int agentSeq;

    private ImServiceFixture() throws Exception {
        platform = ImFakePlatform.start().me("agt_shihao_001", "石浩分身").heartbeatOnline();
        db = ImServiceTestDatabase.create();
        configValues.putAll(Map.of("enabled", "true", "defaultRunMode", "SERVER", "defaultModel", MODEL,
                "defaultReasoningLevel", "high", "pollIntervalMs", "2000", "maxConcurrentTasks", "4"));
        bindings = db.mapper(AgentImBindingMapper.class);
        tasks = db.mapper(AgentImTaskMapper.class);
        links = db.mapper(AgentIntegrationLinkMapper.class);
        users = db.mapper(UserMapper.class);
        identityMapper = db.mapper(ImIdentityMapper.class);

        // 数字员工表在内存里：按归属人过滤、分页，建得晚的在前
        agents = mock(AgentMapper.class);
        when(agents.findAgent(anyString())).thenAnswer(call -> agentStore.get(call.<String>getArgument(0)));
        when(agents.insertAgent(any())).thenAnswer(call -> {
            AgentDefinitionEntity entity = call.getArgument(0);
            agentStore.put(entity.id(), entity);
            return 1;
        });
        when(agents.listAgents(any(), anyInt(), anyInt())).thenAnswer(call -> {
            String owner = call.getArgument(0);
            int offset = call.getArgument(1);
            int limit = call.getArgument(2);
            List<AgentDefinitionEntity> own = agentStore.values().stream()
                    .filter(agent -> agent.ownerName().equals(owner))
                    .sorted(Comparator.comparing(AgentDefinitionEntity::createdAt).reversed().thenComparing(AgentDefinitionEntity::id))
                    .toList();
            return new ArrayList<>(own.subList(Math.min(offset, own.size()), Math.min(offset + limit, own.size())));
        });
        when(agents.setEnabled(anyString(), anyLong(), anyBoolean(), any())).thenAnswer(call -> {
            AgentDefinitionEntity agent = agentStore.get(call.<String>getArgument(0));
            if (agent == null || agent.version() != call.<Long>getArgument(1)) return 0;
            agentStore.put(agent.id(), agent.withConfiguration(agent.configurationJson(), call.<Boolean>getArgument(2),
                    agent.version() + 1, NOW));
            return 1;
        });
        when(agents.findImShared(anyString())).thenAnswer(call -> sharedAgents.contains(call.<String>getArgument(0)));
        when(agents.updateImShared(anyString(), anyBoolean(), any())).thenAnswer(call -> {
            String id = call.getArgument(0);
            if (!agentStore.containsKey(id)) return 0;
            if (call.<Boolean>getArgument(1)) sharedAgents.add(id);
            else sharedAgents.remove(id);
            return 1;
        });
        when(agents.listSharedEnabledAgentIds()).thenAnswer(call -> agentStore.values().stream()
                .filter(agent -> agent.enabled() && sharedAgents.contains(agent.id())).map(AgentDefinitionEntity::id).toList());
        when(agents.insertAudit(any(), any(), any(), any(), any(), any(), any())).thenAnswer(call -> {
            audits.add(call.getArgument(3) + " " + call.getArgument(5));
            return 1;
        });

        // 现有的 create 建出来是停用的，由绑定服务接着启用
        workbench = mock(AgentWorkbenchService.class);
        when(workbench.create(any(), anyString())).thenAnswer(call -> {
            AgentSaveRequest request = call.getArgument(0);
            AgentDefinitionEntity entity = new AgentDefinitionEntity(UUID.randomUUID().toString(),
                    request.configuration().name(), JSON.writeValueAsString(request.configuration()), false,
                    call.getArgument(1), 0, NOW, NOW);
            agentStore.put(entity.id(), entity);
            return response(entity);
        });
        when(workbench.setEnabled(anyString(), anyLong(), anyBoolean(), anyString())).thenAnswer(call -> {
            AgentDefinitionEntity agent = agentStore.get(call.<String>getArgument(0));
            if (agent == null || agent.version() != call.<Long>getArgument(1)) {
                throw new IllegalStateException("版本已变化，请刷新后重试");
            }
            AgentDefinitionEntity updated = agent.withConfiguration(agent.configurationJson(), call.<Boolean>getArgument(2),
                    agent.version() + 1, NOW);
            agentStore.put(agent.id(), updated);
            return response(updated);
        });

        models = mock(AgentConfigurationModelService.class);
        when(models.resolve(MODEL, "high", null)).thenReturn(new AgentConfigurationModelService.Selection(7L, MODEL, "high"));

        // 账号与权限：shihao、wangwu、admin 有 agent:view，noview 没有；admin 另有 agent:integration:manage
        var permissions = mock(PermissionContextService.class);
        Map<String, Long> accountIds = Map.of("shihao", 1L, "wangwu", 2L, "noview", 3L, "admin", 4L);
        when(permissions.requireActiveUser(anyString())).thenAnswer(call -> {
            String name = call.getArgument(0);
            SysUserEntity user = new SysUserEntity();
            user.setId(accountIds.getOrDefault(name, 99L));
            user.setUserName(name);
            return user;
        });
        Map<Long, List<String>> grants = Map.of(1L, List.of("agent:view", "agent:manage"), 2L, List.of("agent:view"),
                3L, List.of("system:profile:view"), 4L, List.of("agent:view", "agent:manage", "agent:integration:manage", "agent:task:view"));
        when(permissions.permissionCodes(anyLong())).thenAnswer(call -> grants.getOrDefault(call.<Long>getArgument(0), List.of()));
        access = new AgentAccessService(permissions, mock(BusinessLineMapper.class), agents, JSON);

        notifications = mock(NotificationService.class);
        permissionUsers = mock(ImPermissionUserMapper.class);
        when(permissionUsers.listActiveUserNamesWithPermission("agent:integration:manage")).thenReturn(List.of("admin"));
        var configs = mock(SysConfigService.class);
        when(configs.findPlainValues("agent.integration")).thenReturn(configValues);
        identities = new ImIdentityService(identityMapper, users, tasks, mock(SystemAuditService.class));
        client = new ImAgentClient(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build(), Duration.ofSeconds(5));

        // 关联服务不依赖绑定服务：先装配它，绑定服务接线时要注入它
        linkService = new AgentIntegrationLinkService(links, agents, users, identities, crypto, db.transactions, JSON, clock);
        bindingService = new ImBindingService(bindings, tasks, agents, users, identities, workbench, models, access, client,
                crypto, new ImAgentSettings(configs), notifications, permissionUsers, linkService, db.transactions, JSON, clock);
    }

    static ImServiceFixture start() {
        try {
            return new ImServiceFixture();
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    /** 换一个关联服务装配绑定服务（例如让关联写入时出错，看员工和绑定会不会跟着回滚）。其余装配与 {@link #bindingService} 相同。 */
    ImBindingService bindingService(AgentIntegrationLinkService withLinkService) {
        return new ImBindingService(bindings, tasks, agents, users, identities, workbench, models, access, client,
                crypto, new ImAgentSettings(configs()), notifications, permissionUsers, withLinkService, db.transactions, JSON, clock);
    }

    /** 装配连接器服务；settings 用真实的（读 configValues），processor 按需再设。 */
    ImTaskService taskService() {
        return taskService(client);
    }

    /** 换一个出站客户端装配连接器服务（例如更短的超时）。 */
    ImTaskService taskService(ImAgentClient outbound) {
        return new ImTaskService(bindings, tasks, agents, users, identities, bindingService, outbound,
                new ImAgentSettings(configs()), JSON, clock, "workhub-test-host");
    }

    /** 绑定服务里注入的那个关联服务（T-23a）：关联表用真实迁移建在 H2 上，员工表和审计是替身，账号是真实的 UserMapper。 */
    AgentIntegrationLinkService linkService() {
        return linkService;
    }

    /** 更短超时的出站客户端：连接 3 秒、请求 timeout。 */
    static ImAgentClient clientWithTimeout(Duration timeout) {
        return new ImAgentClient(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(3)).followRedirects(HttpClient.Redirect.NEVER).build(), timeout);
    }

    private SysConfigService configs() {
        var configs = mock(SysConfigService.class);
        when(configs.findPlainValues("agent.integration")).thenReturn(configValues);
        return configs;
    }

    /** 在内存里的员工表放一个员工。 */
    String agent(String name, String owner, boolean enabled, String description) {
        String id = "agent-" + (++agentSeq);
        AgentConfiguration configuration = new AgentConfiguration(name, description, 7L, MODEL, List.of(), null, "high");
        agentStore.put(id, new AgentDefinitionEntity(id, name, JSON.writeValueAsString(configuration), enabled, owner, 0,
                NOW.plusSeconds(agentSeq), NOW.plusSeconds(agentSeq)));
        return id;
    }

    /** 直接在库里放一条启用的绑定，密钥是 TOKEN。 */
    AgentImBindingEntity bound(String agentId, String imAgentId, LocalDateTime lastHeartbeat) {
        AgentImBindingEntity binding = new AgentImBindingEntity();
        binding.setAgentId(agentId);
        binding.setImAgentId(imAgentId);
        binding.setImAgentName(imAgentId + "名");
        binding.setImGateway(platform.base);
        binding.setImTokenEncrypted(crypto.encrypt(TOKEN));
        binding.setRunMode(AgentImBindingEntity.RUN_MODE_SERVER);
        binding.setStatus(AgentImBindingEntity.STATUS_ACTIVE);
        binding.setImOnline(false);
        binding.setLastHeartbeatAt(lastHeartbeat);
        binding.setCreatedBy("tester");
        binding.setCreatedAt(NOW);
        binding.setUpdatedAt(NOW);
        binding.setVersion(0L);
        bindings.insert(binding);
        return binding;
    }

    /** 直接在库里放一条任务。 */
    AgentImTaskEntity task(Long bindingId, String imTaskId, String status, LocalDateTime acceptedAt, LocalDateTime updatedAt) {
        AgentImTaskEntity task = new AgentImTaskEntity();
        task.setBindingId(bindingId);
        task.setImTaskId(imTaskId);
        task.setImGroupId("grp_workhub");
        task.setTriggerText("@石浩分身 帮我查一下");
        task.setSenderId("shihao");
        task.setSenderDisplayName("石浩");
        task.setRequesterUsername("shihao");
        task.setStatus(status);
        task.setReportAttempts(0);
        task.setImAcceptBefore(NOW.plusMinutes(4));
        task.setAcceptedAt(acceptedAt);
        task.setCreatedAt(acceptedAt == null ? NOW.minusMinutes(2) : acceptedAt);
        task.setUpdatedAt(updatedAt == null ? NOW : updatedAt);
        tasks.insert(task);
        return task;
    }

    /** 密钥不出现在任何审计里。 */
    void assertNoTokenLeak() {
        assertNoLeak(TOKEN, TOKEN2);
    }

    /** 这些明文不出现在任何审计里：接入密钥、WorkHub 发出的关联凭据、对方 Agent 给的凭据。 */
    void assertNoLeak(String... secrets) {
        for (String audit : audits) {
            for (String secret : secrets) {
                org.junit.jupiter.api.Assertions.assertFalse(audit.contains(secret), "审计里不能有明文密钥：" + audit);
            }
        }
    }

    /**
     * 让审计真的写进库（默认 {@link #audits} 只是内存里的一个列表，回滚不了）：表照 V20261104_014200 的建表语句，
     * 写入走同一个数据源，才看得出它和别的写入在不在同一个事务里。
     */
    void auditsToTheDatabase() {
        auditsToTheDatabase(action -> false);
    }

    /**
     * 同上，并且对 {@code failAfterWriting} 认可的动作，写完这一条就抛错：用来模拟「写库之后才失败」，
     * 看同一个事务里前面的写入和这条审计会不会一起回滚。
     */
    void auditsToTheDatabase(Predicate<String> failAfterWriting) {
        db.jdbc.execute("""
                CREATE TABLE pm_agent_audit (
                  id VARCHAR(36) NOT NULL PRIMARY KEY,
                  object_type VARCHAR(32) NOT NULL,
                  object_id VARCHAR(36) NOT NULL,
                  action VARCHAR(32) NOT NULL,
                  actor VARCHAR(100) NOT NULL,
                  payload_json LONGTEXT NOT NULL,
                  created_at DATETIME(6) NOT NULL
                )
                """);
        doAnswer(call -> {
            db.jdbc.update("INSERT INTO pm_agent_audit(id, object_type, object_id, action, actor, payload_json, created_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?)", call.getArgument(0), call.getArgument(1), call.getArgument(2),
                    call.getArgument(3), call.getArgument(4), call.getArgument(5), call.getArgument(6));
            if (failAfterWriting.test(call.getArgument(3))) {
                throw new IllegalStateException("审计写入之后出错：" + call.getArgument(3));
            }
            return 1;
        }).when(agents).insertAudit(any(), any(), any(), any(), any(), any(), any());
    }

    private static AgentDefinitionResponse response(AgentDefinitionEntity entity) {
        return new AgentDefinitionResponse(entity.id(), JSON.readValue(entity.configurationJson(), AgentConfiguration.class),
                entity.enabled(), entity.ownerName(), entity.agentType(), entity.scheduleEnabled(), entity.version(), entity.createdAt(), entity.updatedAt());
    }

    /** 便捷：以 TOKEN 访问假平台的 access。 */
    ImAccess access() {
        return new ImAccess(platform.base, TOKEN);
    }

    @Override
    public void close() throws Exception {
        platform.close();
        db.close();
    }
}
