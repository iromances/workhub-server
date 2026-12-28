package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.collaboration.A2aStore;
import cn.aslight.workhub.model.agent.AgentDefinitionResponse;
import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.collaboration.A2a;
import cn.aslight.workhub.model.collaboration.A2a.CredentialCreated;
import cn.aslight.workhub.model.collaboration.A2a.ServiceInput;
import cn.aslight.workhub.model.collaboration.A2a.SkillInput;
import cn.aslight.workhub.model.collaboration.A2a.VersionInput;
import cn.aslight.workhub.service.collaboration.A2aProperties;
import cn.aslight.workhub.service.collaboration.A2aProtocol.Rejected;
import cn.aslight.workhub.service.collaboration.A2aServices;
import cn.aslight.workhub.service.collaboration.CollaborationCommands;
import cn.aslight.workhub.service.collaboration.CollaborationRules;
import cn.aslight.workhub.dao.collaboration.CollaborationStore;
import cn.aslight.workhub.service.collaboration.CollaborationSwitches;
import cn.aslight.workhub.service.mcp.McpCryptoSupport;
import cn.aslight.workhub.service.mcp.McpRuntimeService;
import cn.aslight.workhub.service.system.SystemAuditService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.access.AccessDeniedException;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import static cn.aslight.workhub.model.collaboration.A2a.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * REQ-79894896：员工 A2A 服务的设置、结构化技能与调用凭据。同一套测试基座：alice 是员工归属人，bob 是普通用户，
 * viewer 只读，admin 持 agent:manage。操作日志经 {@link SystemAuditService} 的替身核对。
 */
class A2aServicesTest extends AgentOrgTestBase {
    private A2aStore a2a;
    private CollaborationCommands cmd;
    private A2aProperties properties;
    private A2aServices services;
    private SystemAuditService audit;
    private MockHttpServletRequest request;
    private AgentDefinitionResponse worker;

    @BeforeEach
    void a2a() throws Exception {
        try (var connection = jdbc.getDataSource().getConnection()) {
            A2aTestSchema.apply(connection);
        }
        // 请求键与协作审计两张表照迁移原样建出，其余协作表与本需求的管理接口无关。
        jdbc.execute("""
                CREATE TABLE pm_collab_command(key_hash CHAR(64) PRIMARY KEY, principal_ref VARCHAR(180) NOT NULL,
                    action_code VARCHAR(40) NOT NULL, target_id VARCHAR(100) NOT NULL, request_key VARCHAR(100) NOT NULL,
                    content_hash CHAR(64) NOT NULL, result_json TEXT, created_at DATETIME(6) NOT NULL)
                """);
        jdbc.execute("""
                CREATE TABLE pm_collab_audit(id VARCHAR(36) PRIMARY KEY, trace_id VARCHAR(36) NOT NULL, team_id VARCHAR(36),
                    item_id VARCHAR(36), actor_ref VARCHAR(180) NOT NULL, action_code VARCHAR(48) NOT NULL,
                    target_id VARCHAR(100) NOT NULL, version BIGINT NOT NULL, outcome VARCHAR(40) NOT NULL, created_at DATETIME(6) NOT NULL)
                """);
        a2a = new A2aStore(jdbc);
        cmd = new CollaborationCommands(new CollaborationStore(jdbc), new CollaborationSwitches(true, false, false, true, false),
                json, manager);
        properties = new A2aProperties("http://10.0.0.8:8080", "", 20, 20, 1800, "", true, true);
        services = new A2aServices(a2a, cmd, mapper, access, properties);
        audit = mock(SystemAuditService.class);
        services.setAudit(audit);
        var runtime = mock(McpRuntimeService.class);
        when(runtime.a2aReadOnlyTools()).thenReturn(List.of(Map.of("name", "list_mcp_targets", "description", "发现目标与业务线目录")));
        services.setRuntime(runtime);
        // 员工停用时服务随之停用：把任务服务接到工作台上，与生产装配一致。
        var providers = mock(cn.aslight.workhub.service.ai.AiProviderConfigService.class);
        var provider = new cn.aslight.workhub.model.ai.AiProviderConfigEntity();
        provider.setId(1L);
        provider.setEnabled(true);
        provider.setDefaultModel("configured-model");
        when(providers.getEnabledById(1L)).thenReturn(provider);
        var tasks = new A2aTasks(mapper, a2a, store, access, providers, json, manager, clock);
        tasks.setConversations(conversations);
        services.setTasks(tasks);
        workbench.setA2aTasks(tasks);
        request = new MockHttpServletRequest();
        request.setRemoteAddr("10.0.0.8");
        worker = agent("A2A 巡检员", "alice", List.of(test, prod));
    }

    @Test
    void viewShowsOnlyOptionsBeforeTheServiceIsSaved() {
        var view = services.view(worker.id(), "alice", request);
        assertFalse(view.configured());
        assertFalse(view.enabled());
        assertNull(view.serviceId());
        assertNull(view.serviceUrl());
        assertEquals(List.of(test, prod), view.options().scopes());
        assertEquals(List.of("list_mcp_targets"), view.options().tools().stream().map(A2a.ToolOption::name).toList());
        assertTrue(view.options().entryEnabled());
        assertThrows(AccessDeniedException.class, () -> services.view(worker.id(), "bob", request), "别人的员工看不到");
        assertEquals("A2A 巡检员", services.view(worker.id(), "admin", request).agentName(), "持 agent:manage 可以看");
    }

    @Test
    void savingCreatesTheServiceOnceAndOnlyItsOwnerOrAManagerCanDoIt() {
        String key = "save-1";
        var saved = services.save(worker.id(), input(key, null, "bob", test, true, true, List.of()), "alice", request, "10.0.0.8");
        assertTrue(saved.configured());
        assertFalse(saved.enabled());
        assertEquals(16, saved.serviceCode().length());
        assertTrue(saved.serviceCode().matches("[A-Za-z0-9_-]{16}"));
        assertEquals("http://10.0.0.8:8080/a2a/" + saved.serviceCode(), saved.serviceUrl());
        assertNotNull(saved.serviceId());
        assertEquals(a2a.serviceByAgent(worker.id(), false).id(), saved.serviceId(), "页面用它在凭据的可访问服务里认出本服务");
        assertNull(saved.card(), "未开启时没有卡片");
        assertEquals("bob", saved.operatorUser());
        // 同一请求键重放：不重复建服务。
        assertEquals(saved.serviceCode(), services.save(worker.id(), input(key, null, "bob", test, true, true, List.of()), "alice", request, "10.0.0.8").serviceCode());
        assertEquals(1, a2a.count("select count(*) from pm_a2a_service"));
        var stale = input("save-2", 99L, "bob", test, true, true, List.of());
        assertEquals("数据已更新，请刷新后重新核对",
                assertThrows(CollaborationRules.Rejected.class, () -> services.save(worker.id(), stale, "alice", request, "10.0.0.8")).getMessage());
        assertThrows(AccessDeniedException.class, () -> services.save(worker.id(),
                input("save-3", null, "bob", test, true, true, List.of()), "bob", request, "10.0.0.8"));
        assertThrows(AccessDeniedException.class, () -> services.save(worker.id(),
                input("save-4", null, "bob", test, true, true, List.of()), "viewer", request, "10.0.0.8"));
        assertTrue(services.save(worker.id(), input("save-5", saved.version(), "bob", prod, false, true, List.of()),
                "admin", request, "10.0.0.8").allowData());
    }

    @Test
    void enablingChecksTheSixRulesAndPublishesACardWithoutInternalIdentifiers() {
        var operator = input("k1", null, "viewer", test, true, true, List.of());
        assertThrows(AccessDeniedException.class, () -> services.save(worker.id(), operator, "alice", request, "10.0.0.8"),
                "经办人没有 agent:task:operate");
        var outside = input("k2", null, "bob", other, true, true, List.of());
        assertEquals("所选业务线与环境不在该员工的授权范围内",
                assertThrows(RuntimeException.class, () -> services.save(worker.id(), outside, "alice", request, "10.0.0.8")).getMessage());
        var noMode = input("k3", null, "bob", test, false, false, List.of());
        assertEquals("至少开放文本或结构化一种模式",
                assertThrows(RuntimeException.class, () -> services.save(worker.id(), noMode, "alice", request, "10.0.0.8")).getMessage());
        var write = input("k4", null, "bob", test, true, false, List.of("run_business_monitor"));
        assertEquals("放行清单里不是可放行的只读工具: run_business_monitor",
                assertThrows(RuntimeException.class, () -> services.save(worker.id(), write, "alice", request, "10.0.0.8")).getMessage());
        assertEquals(0, a2a.count("select count(*) from pm_a2a_service"));

        var saved = services.save(worker.id(), input("k5", null, "bob", test, true, true, List.of("list_mcp_targets")), "alice", request, "10.0.0.8");
        services.createSkill(worker.id(), new SkillInput("skill-1", null, "alert-summary", "告警汇总", "按业务线汇总告警", schema("{\"type\":\"object\"}"),
                schema("{\"type\":\"object\",\"properties\":{\"total\":{\"type\":\"integer\"}}}"), null, null), "alice", "10.0.0.8");
        var enabled = services.setEnabled(worker.id(), new VersionInput("enable-1", saved.version(), "试点"), true, "alice", request, "10.0.0.8");
        assertTrue(enabled.enabled());
        assertEquals(2L, enabled.version().longValue());
        String card = json.writeValueAsString(enabled.card());
        assertTrue(card.contains("\"name\":\"A2A 巡检员\"") && card.contains("\"url\":\"http://10.0.0.8:8080/a2a/" + saved.serviceCode() + "\""), card);
        assertTrue(card.contains("\"securitySchemes\":{\"auth\":{\"httpAuthSecurityScheme\":{\"scheme\":\"bearer\"}}}"), card);
        assertTrue(card.contains("\"id\":\"task\"") && card.contains("\"id\":\"alert-summary\""), card);
        assertFalse(card.contains(worker.id()) || card.contains("alice") || card.contains("bob") || card.contains("operatorUser")
                || card.contains("BL000012"), "卡片不含员工内部标识、经办人和范围：" + card);
        assertEquals(enabled.serviceCode(), services.enabledService(saved.serviceCode()).serviceCode());
        verify(audit).operation(eq("alice"), eq("agent:manage"), eq("A2A_SERVICE_ENABLE"), eq("A2A_SERVICE"),
                eq(a2a.serviceByAgent(worker.id(), false).id()), isNull(), anyString(), eq("SUCCESS"), isNull(), eq("10.0.0.8"));

        // 停用：卡片不再提供，新任务找不到服务；重复停用按请求键幂等。
        var disabled = services.setEnabled(worker.id(), new VersionInput("disable-1", enabled.version(), "暂停"), false, "alice", request, "10.0.0.8");
        assertFalse(disabled.enabled());
        assertNull(disabled.card());
        assertEquals("SERVICE_NOT_FOUND", assertThrows(Rejected.class, () -> services.enabledService(saved.serviceCode())).reason);
        assertEquals(404, assertThrows(Rejected.class, () -> services.enabledService(saved.serviceCode())).http);
        verify(audit, times(1)).operation(eq("alice"), eq("agent:manage"), eq("A2A_SERVICE_DISABLE"), eq("A2A_SERVICE"), anyString(),
                isNull(), anyString(), eq("SUCCESS"), isNull(), eq("10.0.0.8"));
    }

    @Test
    void aDisabledEmployeeCannotBeEnabledAndItsServiceStopsWithIt() {
        var saved = services.save(worker.id(), input("k1", null, "bob", test, true, false, List.of()), "alice", request, "10.0.0.8");
        assertTrue(services.setEnabled(worker.id(), new VersionInput("k2", saved.version(), null), true, "alice", request, "10.0.0.8").enabled());
        // 员工停用：服务随之停用并留痕。
        workbench.setEnabled(worker.id(), mapper.findAgent(worker.id()).version(), false, "alice");
        assertFalse(a2a.serviceByAgent(worker.id(), false).enabled());
        assertEquals("数字员工已停用，不能开启 A2A 服务", assertThrows(RuntimeException.class, () -> services.setEnabled(
                worker.id(), new VersionInput("k3", a2a.serviceByAgent(worker.id(), false).version(), null), true, "alice", request, "10.0.0.8")).getMessage());
    }

    /** 对外入口开关关闭时服务可以保存和开启，但页面拿不到服务地址和卡片；入口打开后随开启给出。 */
    @Test
    void theServiceAddressAndCardStayHiddenWhileTheEntrySwitchIsOff() {
        var closed = new A2aServices(a2a, cmd, mapper, access,
                new A2aProperties("http://10.0.0.8:8080", "", 20, 20, 1800, "", false, true));
        closed.setAudit(audit);
        var saved = closed.save(worker.id(), input("off-1", null, "bob", test, true, false, List.of()), "alice", request, "10.0.0.8");
        assertFalse(saved.options().entryEnabled());
        assertNull(saved.serviceUrl());
        var enabled = closed.setEnabled(worker.id(), new VersionInput("off-2", saved.version(), "试点"), true, "alice", request, "10.0.0.8");
        assertTrue(enabled.enabled());
        assertNotNull(enabled.serviceCode());
        assertNull(enabled.serviceUrl(), "入口未打开时不给出服务地址");
        assertNull(enabled.card(), "卡片里带服务地址，同样不给出");

        var open = services.view(worker.id(), "alice", request);
        assertTrue(open.options().entryEnabled());
        assertEquals("http://10.0.0.8:8080/a2a/" + open.serviceCode(), open.serviceUrl());
        assertNotNull(open.card());
    }

    @Test
    void credentialsReturnThePlaintextOnceAndStopWorkingWhenRevokedOrExpired() {
        services.save(worker.id(), input("k1", null, "bob", test, true, false, List.of()), "alice", request, "10.0.0.8");
        String serviceId = a2a.serviceByAgent(worker.id(), false).id();
        var input = new CredentialInput("cred-1", "财务对端", null, null, List.of(serviceId));
        CredentialCreated created = services.createCredential(worker.id(), input, "alice", "10.0.0.8");
        String token = created.token();
        assertTrue(token.startsWith("wh_a2a_") && token.length() >= 48);
        assertEquals(token.substring(0, 14) + "...", created.credential().tokenPrefix());
        assertEquals(List.of(serviceId), created.credential().serviceIds());
        assertEquals(serviceId, services.view(worker.id(), "alice", request).serviceId(), "服务视图与凭据用的是同一个服务标识");
        assertEquals(90, java.time.Duration.between(a2a.credential(created.credential().id(), false).createdAt(),
                created.credential().expiresAt()).toDays());
        assertEquals(100, created.credential().dailyQuota());
        // 库里只有摘要和前缀。
        var stored = a2a.credential(created.credential().id(), false);
        assertEquals(McpCryptoSupport.sha256Hex(token), stored.tokenHash());
        assertEquals(0L, jdbc.queryForObject("select count(*) from pm_a2a_credential where token_hash=? or token_prefix=? or name=?",
                Long.class, token, token, token));
        var audited = ArgumentCaptor.forClass(String.class);
        verify(audit).operation(eq("alice"), eq("agent:manage"), eq("A2A_CREDENTIAL_CREATE"), eq("A2A_CREDENTIAL"),
                eq(created.credential().id()), isNull(), audited.capture(), eq("SUCCESS"), isNull(), eq("10.0.0.8"));
        assertFalse(audited.getValue().contains(token), "操作日志里不含明文");
        var caller = services.authenticate(token);
        assertEquals(created.credential().id(), caller.credentialId());
        assertEquals(List.of(serviceId), caller.serviceIds().stream().sorted().toList());
        // 同一请求键重放：不再返回明文。
        var replay = assertThrows(CollaborationRules.Rejected.class,
                () -> services.createCredential(worker.id(), input, "alice", "10.0.0.8"));
        assertEquals("该请求键已创建过凭据，明文令牌只在首次创建时返回", replay.getMessage());
        assertEquals(1, a2a.count("select count(*) from pm_a2a_credential"));

        // 吊销立即生效。
        var revoked = services.revokeCredential(worker.id(), created.credential().id(), new KeyInput("revoke-1"), "alice", "10.0.0.8");
        assertNotNull(revoked.getFirst().revokedAt());
        assertEquals("alice", revoked.getFirst().revokedBy());
        assertEquals(401, assertThrows(Rejected.class, () -> services.authenticate(token)).http);
        verify(audit).operation(eq("alice"), eq("agent:manage"), eq("A2A_CREDENTIAL_REVOKE"), eq("A2A_CREDENTIAL"),
                eq(created.credential().id()), isNull(), anyString(), eq("SUCCESS"), isNull(), eq("10.0.0.8"));

        // 过期同样失效；错误、缺失、非本类令牌一律 401。
        var second = services.createCredential(worker.id(), new CredentialInput("cred-2", "另一个", 5, 20, List.of(serviceId)), "admin", "10.0.0.8");
        assertEquals(20, second.credential().dailyQuota());
        assertTrue(services.authenticate(second.token()) != null);
        jdbc.update("update pm_a2a_credential set expires_at=? where id=?", LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC).minusSeconds(1),
                second.credential().id());
        assertEquals(401, assertThrows(Rejected.class, () -> services.authenticate(second.token())).http);
        assertEquals(401, assertThrows(Rejected.class, () -> services.authenticate("wh_a2a_" + "x".repeat(43))).http);
        assertEquals(401, assertThrows(Rejected.class, () -> services.authenticate(null)).http);
        assertEquals(401, assertThrows(Rejected.class, () -> services.authenticate("wh_pat_" + "y".repeat(43))).http);
    }

    @Test
    void credentialRulesAreCheckedBeforeAnythingIsIssued() {
        services.save(worker.id(), input("k1", null, "bob", test, true, false, List.of()), "alice", request, "10.0.0.8");
        String serviceId = a2a.serviceByAgent(worker.id(), false).id();
        assertEquals("可访问的服务至少选一个", assertThrows(RuntimeException.class, () -> services.createCredential(
                worker.id(), new CredentialInput("c1", "空", null, null, List.of()), "alice", "10.0.0.8")).getMessage());
        assertThrows(RuntimeException.class, () -> services.createCredential(
                worker.id(), new CredentialInput("c2", "太久", 366, null, List.of(serviceId)), "alice", "10.0.0.8"));
        assertThrows(RuntimeException.class, () -> services.createCredential(
                worker.id(), new CredentialInput("c3", "太多", null, 10001, List.of(serviceId)), "alice", "10.0.0.8"));
        assertThrows(CollaborationRules.Rejected.class, () -> services.createCredential(
                worker.id(), new CredentialInput("c4", "不存在", null, null, List.of("no-such-service")), "alice", "10.0.0.8"));
        // 别人员工的服务须持 agent:manage 才能授权。
        var stranger = agent("别人的员工", "bob", List.of());
        services.save(stranger.id(), input("k2", null, "bob", test, true, false, List.of()), "bob", request, "10.0.0.8");
        String strangerService = a2a.serviceByAgent(stranger.id(), false).id();
        assertThrows(AccessDeniedException.class, () -> services.createCredential(worker.id(),
                new CredentialInput("c5", "越权", null, null, List.of(serviceId, strangerService)), "alice", "10.0.0.8"));
        var shared = services.createCredential(worker.id(),
                new CredentialInput("c6", "两边的", null, null, List.of(serviceId, strangerService)), "admin", "10.0.0.8");
        assertEquals(2, shared.credential().serviceIds().size());
        assertEquals(1, a2a.count("select count(*) from pm_a2a_credential"));
        verify(audit, times(1)).operation(anyString(), anyString(), eq("A2A_CREDENTIAL_CREATE"), anyString(), anyString(), isNull(), anyString(), anyString(), isNull(), anyString());
    }

    @Test
    void skillsAcceptOnlyTheConventionSubsetAndWriteAnAuditLineEachTime() {
        services.save(worker.id(), input("k1", null, "bob", test, false, true, List.of()), "alice", request, "10.0.0.8");
        var valid = new SkillInput("s1", null, "alert-summary", "告警汇总", "按业务线汇总告警",
                schema("{\"type\":\"object\",\"required\":[\"days\"],\"additionalProperties\":false,\"properties\":{\"days\":{\"type\":\"integer\",\"minimum\":1}}}"),
                schema("{\"type\":\"object\"}"), 2048, null);
        var created = services.createSkill(worker.id(), valid, "alice", "10.0.0.8");
        assertEquals(1, created.size());
        assertEquals("alert-summary", created.getFirst().skillId());
        assertTrue(created.getFirst().enabled());
        assertEquals(2048, created.getFirst().maxInputBytes());
        assertEquals(1L, created.getFirst().version());
        assertEquals(Map.of("type", "object"), created.getFirst().outputSchema());

        var unsupported = new SkillInput("s2", null, "with-pattern", "x", "y", schema("{\"type\":\"object\",\"pattern\":\"^a\"}"), schema("{\"type\":\"object\"}"), null, null);
        assertTrue(assertThrows(RuntimeException.class, () -> services.createSkill(worker.id(), unsupported, "alice", "10.0.0.8"))
                .getMessage().contains("不支持的关键字 pattern"));
        var reserved = new SkillInput("s3", null, TASK_SKILL, "x", "y", schema("{\"type\":\"object\"}"), schema("{\"type\":\"object\"}"), null, null);
        assertTrue(assertThrows(RuntimeException.class, () -> services.createSkill(worker.id(), reserved, "alice", "10.0.0.8"))
                .getMessage().contains("保留的 task"));
        var root = new SkillInput("s4", null, "array-root", "x", "y", schema("{\"type\":\"array\"}"), schema("{\"type\":\"object\"}"), null, null);
        assertTrue(assertThrows(RuntimeException.class, () -> services.createSkill(worker.id(), root, "alice", "10.0.0.8"))
                .getMessage().contains("根节点须是 object"));
        var duplicate = new SkillInput("s5", null, "alert-summary", "重复", "y", schema("{\"type\":\"object\"}"), schema("{\"type\":\"object\"}"), null, null);
        assertEquals("技能已存在", assertThrows(CollaborationRules.Rejected.class,
                () -> services.createSkill(worker.id(), duplicate, "alice", "10.0.0.8")).getMessage());
        var updated = services.updateSkill(worker.id(), "alert-summary", new SkillInput("s6", 1L, null, "告警汇总", "改名了",
                schema("{\"type\":\"object\"}"), schema("{\"type\":\"object\"}"), null, false), "alice", "10.0.0.8");
        assertEquals("改名了", updated.getFirst().description());
        assertFalse(updated.getFirst().enabled());
        assertEquals(2L, updated.getFirst().version());
        assertEquals("数据已更新，请刷新后重新核对", assertThrows(CollaborationRules.Rejected.class, () -> services.updateSkill(
                worker.id(), "alert-summary", new SkillInput("s7", 1L, null, "x", "y", schema("{\"type\":\"object\"}"), schema("{\"type\":\"object\"}"), null, null),
                "alice", "10.0.0.8")).getMessage());
        assertEquals("技能标识不能修改", assertThrows(RuntimeException.class, () -> services.updateSkill(
                worker.id(), "alert-summary", new SkillInput("s8", 2L, "other", "x", "y", schema("{\"type\":\"object\"}"), schema("{\"type\":\"object\"}"), null, null),
                "alice", "10.0.0.8")).getMessage());
        assertTrue(services.deleteSkill(worker.id(), "alert-summary", new VersionInput("s9", 2L, null), "alice", "10.0.0.8").isEmpty());
        assertEquals(0, a2a.count("select count(*) from pm_a2a_skill"));
        for (String action : List.of("A2A_SKILL_CREATE", "A2A_SKILL_UPDATE", "A2A_SKILL_DELETE")) {
            verify(audit, times(1)).operation(eq("alice"), eq("agent:manage"), eq(action), eq("A2A_SKILL"), anyString(), isNull(), anyString(), eq("SUCCESS"), isNull(), anyString());
        }
        assertThrows(AccessDeniedException.class, () -> services.skills(worker.id(), "bob"));
    }

    @Test
    void serviceManagementRequiresCollaborationToBeEnabled() {
        var off = new A2aServices(a2a, new CollaborationCommands(new CollaborationStore(jdbc),
                new CollaborationSwitches(false, false, false, true, false), json, manager), mapper, access, properties);
        assertEquals("协作能力尚未启用", assertThrows(CollaborationRules.Rejected.class, () -> off.save(worker.id(),
                input("k1", null, "bob", test, true, false, List.of()), "alice", request, "10.0.0.8")).getMessage());
    }

    // ---- 造数 ----

    private static ServiceInput input(String key, Long version, String operator, AgentScope scope, boolean text, boolean data,
                                      List<String> tools) {
        return new ServiceInput(key, version, operator, scope, text, data, tools, 25, null);
    }

    private static Map<String, Object> schema(String text) {
        return new java.util.HashMap<>(new tools.jackson.databind.ObjectMapper().readValue(text, Map.class));
    }
}
