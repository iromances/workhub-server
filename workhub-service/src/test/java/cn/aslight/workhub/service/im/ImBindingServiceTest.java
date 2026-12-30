package cn.aslight.workhub.service.im;

import cn.aslight.workhub.dao.im.AgentImBindingMapper;
import cn.aslight.workhub.dao.im.AgentImTaskMapper;
import cn.aslight.workhub.dao.im.ImIdentityMapper;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.agent.AgentDefinitionEntity;
import cn.aslight.workhub.model.im.AgentImBindingEntity;
import cn.aslight.workhub.model.im.ImAccess;
import cn.aslight.workhub.model.im.ImAgentBindRequest;
import cn.aslight.workhub.model.im.ImAgentBindingResult;
import cn.aslight.workhub.model.im.ImAgentCreateRequest;
import cn.aslight.workhub.model.im.ImAgentCreateResult;
import cn.aslight.workhub.model.im.ImAgentImView;
import cn.aslight.workhub.model.im.ImAgentRenameRequest;
import cn.aslight.workhub.model.im.ImAgentRenameResponse;
import cn.aslight.workhub.model.im.ImAgentStatusResponse;
import cn.aslight.workhub.model.im.ImAccessUpdateRequest;
import cn.aslight.workhub.model.im.ImBindingListItem;
import cn.aslight.workhub.model.im.ImEmployeeView;
import cn.aslight.workhub.model.im.ImEmployeesResponse;
import cn.aslight.workhub.model.im.ImGroupView;
import cn.aslight.workhub.model.im.ImOwner;
import cn.aslight.workhub.model.system.UserIdentity;
import cn.aslight.workhub.service.agent.AgentConfigurationModelService;
import cn.aslight.workhub.service.agent.AgentWorkbenchService;
import cn.aslight.workhub.service.im.ImAgentClientException;
import cn.aslight.workhub.service.im.ImAgentClientException.Category;
import cn.aslight.workhub.service.im.ImBindingService.BindingException;
import cn.aslight.workhub.service.im.ImBindingService.BindingException.Code;
import cn.aslight.workhub.service.im.ImFakePlatform.Reply;
import cn.aslight.workhub.service.notification.NotificationService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.mockito.ArgumentCaptor;
import org.springframework.security.access.AccessDeniedException;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static cn.aslight.workhub.model.im.AgentImBindingEntity.STATUS_ACTIVE;
import static cn.aslight.workhub.model.im.AgentImBindingEntity.STATUS_REMOVED;
import static cn.aslight.workhub.model.im.AgentImBindingEntity.STATUS_TOKEN_INVALID;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_ACCEPTED;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_FAILED;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_RECEIVED;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_REJECTED;
import static cn.aslight.workhub.model.im.AgentImTaskEntity.STATUS_REPORTED;
import static cn.aslight.workhub.model.im.ImIdentityEntity.SOURCE_CREATE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * REQ-f28567e3 T-05：绑定服务。装配见 {@link ImServiceFixture}：绑定表、任务表、账号对应表用真实迁移建在 H2（MODE=MySQL）上，
 * 账号和权限是替身，数字员工的建与启停是替身（背后一个内存表），平台是本地起的假接入平台（/me 按用例返回指定编号、401 或 500）。
 * 核对 Design 3.2、3.4 的每条规则，以及密钥只以密文入库、不出现在任何返回和审计里。
 */
class ImBindingServiceTest {
    private static final String TOKEN = ImServiceFixture.TOKEN;
    private static final String TOKEN2 = ImServiceFixture.TOKEN2;
    private static final String MODEL = ImServiceFixture.MODEL;
    private static final ObjectMapper JSON = ImServiceFixture.JSON;
    private static final LocalDateTime NOW = ImServiceFixture.NOW;
    private static final UserIdentity SHIHAO = new UserIdentity("shihao", "石浩", "shihao@example.com");

    private ImServiceFixture f;
    private ImFakePlatform platform;
    private ImServiceTestDatabase db;
    private Map<String, AgentDefinitionEntity> agentStore;
    private java.util.Set<String> sharedAgents;
    private List<String> audits;
    private Map<String, String> configValues;
    private AgentWorkbenchService workbench;
    private AgentConfigurationModelService models;
    private NotificationService notifications;
    private ImBindingService service;

    @BeforeEach
    void setUp() {
        f = ImServiceFixture.start();
        platform = f.platform;
        db = f.db;
        agentStore = f.agentStore;
        sharedAgents = f.sharedAgents;
        audits = f.audits;
        configValues = f.configValues;
        workbench = f.workbench;
        models = f.models;
        notifications = f.notifications;
        service = f.bindingService;
    }

    @AfterEach
    void tearDown() throws Exception {
        f.close();
    }

    // ================= 新建并绑定 =================

    @Test
    void createAndBindBuildsAnEnabledAgentForTheOwnerAndStoresOnlyTheEncryptedToken() {
        ImAgentCreateResult result = service.createAndBind(create("agt_shihao_001", "shihao"));

        assertEquals("石浩分身", result.name());
        assertEquals(MODEL, result.model());
        assertEquals("SERVER", result.runMode());
        assertEquals(STATUS_ACTIVE, result.status());

        AgentDefinitionEntity agent = agentStore.get(result.workhubAgentId());
        assertNotNull(agent);
        assertTrue(agent.enabled(), "创建后启用");
        assertEquals("shihao", agent.ownerName(), "归属人是接入平台报文里的 owner");
        AgentConfiguration configuration = JSON.readValue(agent.configurationJson(), AgentConfiguration.class);
        assertEquals(ImBindingService.description(SHIHAO), configuration.description(), "岗位说明用代答默认文案");
        assertEquals(MODEL, configuration.model());
        assertEquals("high", configuration.reasoningLevel());
        assertNull(configuration.providerConfigId(), "接入由现有的 create 按默认模型解析");
        assertTrue(configuration.scopes().isEmpty());

        AgentImBindingEntity binding = bindings().findByImAgentId("agt_shihao_001");
        assertEquals(agent.id(), binding.getAgentId());
        assertEquals("石浩分身", binding.getImAgentName());
        assertEquals(platform.base, binding.getImGateway());
        assertTrue(binding.getImTokenEncrypted().startsWith("mcp:v1:"), "库里是密文");
        assertFalse(binding.getImTokenEncrypted().contains(TOKEN));
        assertEquals(TOKEN, service.access(binding).token(), "能解回原密钥");

        // 用传来的密钥调了平台 /me，编号一致；默认模型解析了一次
        assertEquals("Bearer " + TOKEN, platform.last("GET", "/agent/v1/me").header("Authorization"));
        assertEquals(1, platform.count("GET", "/agent/v1/me"));
        verify(models).resolve(MODEL, "high", null);

        // owner 的平台标识对应到他的账号，来源 CREATE
        assertEquals(SOURCE_CREATE, db.mapper(ImIdentityMapper.class).findByUsername("shihao").getSource());
        assertEquals("shihao", db.mapper(ImIdentityMapper.class).findByImUserId("shihao").getUsername());

        // 密钥不出现在返回和审计里
        assertFalse(JSON.writeValueAsString(result).contains(TOKEN));
        assertNoTokenLeak();
    }

    @Test
    void createAndBindIsIdempotentOnTheImAgentId() {
        ImAgentCreateResult first = service.createAndBind(create("agt_shihao_001", "shihao"));
        ImAgentCreateResult second = service.createAndBind(create("agt_shihao_001", "shihao"));

        assertEquals(first, second, "重复调用返回第一次的结果");
        assertEquals(1, agentStore.size(), "不产生第二个员工");
        assertEquals(1, db.count("pm_agent_integration_binding"));
        assertEquals(1, platform.count("GET", "/agent/v1/me"), "重复调用不再调平台");
        verify(workbench, times(1)).create(any(), anyString());
    }

    @Test
    void createAndBindRejectsAnOwnerWithoutAUsableAccountAndCreatesNothing() {
        assertEquals(Code.OWNER_NOT_FOUND, code(() -> service.createAndBind(create("agt-1", "stranger"))));
        assertEquals(Code.OWNER_NOT_FOUND, code(() -> service.createAndBind(create("agt-1", "lisi"))), "账号停用也算没有");

        assertTrue(agentStore.isEmpty());
        assertEquals(0, db.count("pm_agent_integration_binding"));
        assertTrue(platform.requests.isEmpty(), "没认出归属人之前不调平台");
    }

    @Test
    void createAndBindRejectsAnOwnerWithoutAgentView() {
        assertEquals(Code.OWNER_FORBIDDEN, code(() -> service.createAndBind(create("agt-1", "noview"))));

        assertTrue(agentStore.isEmpty());
        assertEquals(0, db.count("pm_agent_integration_binding"));
        assertTrue(platform.requests.isEmpty());
    }

    @Test
    void createAndBindReportsAnUnresolvableDefaultModelClearlyAndCreatesNothing() {
        when(models.resolve(MODEL, "high", null))
                .thenThrow(new IllegalArgumentException("所选模型或推理强度不可用，请刷新模型列表后重新选择"));

        IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> service.createAndBind(create("agt-1", "shihao")));

        assertTrue(failure.getMessage().contains("agent.integration.defaultModel=" + MODEL), failure.getMessage());
        assertTrue(failure.getMessage().contains("agent.integration.defaultReasoningLevel=high"), failure.getMessage());
        assertTrue(failure.getMessage().contains("所选模型或推理强度不可用"), failure.getMessage());
        assertTrue(agentStore.isEmpty());
        assertEquals(0, db.count("pm_agent_integration_binding"));
        assertTrue(platform.requests.isEmpty());

        // 根本没有配置默认模型
        configValues.put("defaultModel", "");
        assertTrue(reason(() -> service.createAndBind(create("agt-1", "shihao"))).contains("agent.integration.defaultModel"));
        assertTrue(agentStore.isEmpty());
    }

    @Test
    void createAndBindRejectsATokenThePlatformRefusesOrThatBelongsToAnotherAgent() {
        platform.route("GET", "/agent/v1/me",
                recorded -> Reply.json(401, "{\"error\":{\"code\":\"UNAUTHORIZED\",\"message\":\"bad token\"}}"));
        BindingException refused = assertThrows(BindingException.class,
                () -> service.createAndBind(create("agt_shihao_001", "shihao")));

        assertEquals(Code.TOKEN_INVALID, refused.code());
        assertFalse(refused.getMessage().contains(TOKEN));
        assertFalse(refused.getMessage().contains("bad token"), "平台返回的原文不进异常消息");

        // 密钥能用，但它是别的分身的
        platform.me("agt_someone_else", "别人的分身");
        BindingException mismatched = assertThrows(BindingException.class,
                () -> service.createAndBind(create("agt_shihao_001", "shihao")));

        assertEquals(Code.TOKEN_INVALID, mismatched.code());
        assertTrue(mismatched.getMessage().contains("agt_someone_else") && mismatched.getMessage().contains("agt_shihao_001"));

        assertTrue(agentStore.isEmpty(), "核对不通过时不留半截的员工");
        assertEquals(0, db.count("pm_agent_integration_binding"));
        assertNull(db.mapper(ImIdentityMapper.class).findByUsername("shihao"), "也没有留下账号对应");
    }

    @Test
    void createAndBindLetsPlatformOutagesThroughWithoutCreatingAnything() {
        platform.route("GET", "/agent/v1/me",
                recorded -> Reply.json(500, "{\"error\":{\"code\":\"INTERNAL\",\"message\":\"boom\"}}"));
        assertEquals(Category.REMOTE_ERROR, assertThrows(ImAgentClientException.class,
                () -> service.createAndBind(create("agt-1", "shihao"))).category());

        ImAgentCreateRequest unreachable = new ImAgentCreateRequest("agt-2", "石浩分身", null,
                new ImOwner("shihao", "石浩", null), new ImAccess("http://127.0.0.1:9", TOKEN), null, null);
        assertEquals(Category.UNREACHABLE, assertThrows(ImAgentClientException.class,
                () -> service.createAndBind(unreachable)).category(), "连不上平台");

        assertTrue(agentStore.isEmpty());
        assertEquals(0, db.count("pm_agent_integration_binding"));
    }

    @Test
    void createAndBindRunsOnlyOnTheServerWhetherOrNotARunModeIsGiven() {
        // 配置里还留着 LOCAL（迁移之前的值）：回落成 SERVER，不传 runMode 时新建的绑定就是 SERVER
        configValues.put("defaultRunMode", "LOCAL");
        platform.me("agt-default", "默认分身");
        assertEquals("SERVER", service.createAndBind(create("agt-default", "shihao")).runMode(), "不传时取配置的默认值，本地运行已不再提供");

        // 传了：只接受 SERVER，不分大小写
        platform.me("agt-server", "服务器分身");
        assertEquals("SERVER", service.createAndBind(new ImAgentCreateRequest("agt-server", "石浩分身", "server",
                new ImOwner("shihao", "石浩", null), new ImAccess(platform.base, TOKEN), null, null)).runMode());

        // LOCAL 和别的值都拒绝，文案点明只能 SERVER；参数不合法时不调平台、不留数据
        platform.forgetRequests();
        assertEquals("runMode 只能是 SERVER", reason(() -> service.createAndBind(
                new ImAgentCreateRequest("agt-local", "本地分身", "LOCAL",
                        new ImOwner("shihao", "石浩", null), new ImAccess(platform.base, TOKEN), null, null))));
        assertEquals("runMode 只能是 SERVER", reason(() -> service.createAndBind(
                new ImAgentCreateRequest("agt-bad", "石浩分身", "REMOTE",
                        new ImOwner("shihao", "石浩", null), new ImAccess(platform.base, TOKEN), null, null))));
        assertEquals(2, db.count("pm_agent_integration_binding"));
        assertEquals(2, agentStore.size());
        assertTrue(platform.requests.isEmpty(), "参数不合法时不调平台");
    }

    @Test
    void invalidRequestsAreRejectedBeforeAnythingIsWritten() {
        assertEquals("agentId 不能为空", reason(() -> service.createAndBind(
                new ImAgentCreateRequest(" ", "石浩分身", null, new ImOwner("shihao", "石浩", null),
                        new ImAccess(platform.base, TOKEN), null, null))));
        assertEquals("owner 不能为空", reason(() -> service.createAndBind(
                new ImAgentCreateRequest("agt-1", "石浩分身", null, null, new ImAccess(platform.base, TOKEN), null, null))));
        assertEquals("平台网关地址必须以 http:// 或 https:// 开头", reason(() -> service.createAndBind(
                new ImAgentCreateRequest("agt-1", "石浩分身", null, new ImOwner("shihao", "石浩", null),
                        new ImAccess("10.0.0.1:11010", TOKEN), null, null))));
        IllegalArgumentException leaked = assertThrows(IllegalArgumentException.class, () -> service.createAndBind(
                new ImAgentCreateRequest("agt-1", "石浩分身", null, new ImOwner("shihao", "石浩", null),
                        new ImAccess(platform.base, "abc\ndef"), null, null)));
        assertEquals("分身接入密钥含有空白或非 ASCII 字符", leaked.getMessage());

        assertEquals(0, db.count("pm_agent_integration_binding"));
        assertTrue(platform.requests.isEmpty());
    }

    // ================= 绑定已有 =================

    @Test
    void bindExistingLetsTheOwnerBindAndLetsOthersBindOnlySharedEmployees() {
        String own = agent("周报助手", "shihao", true, "说明");
        String other = agent("巡检助手", "shihao", true, "说明");
        String publicOne = agent("公共助手", "shihao", true, "说明");
        sharedAgents.add(publicOne);
        String disabled = agent("停用助手", "shihao", false, "说明");
        String weak = agent("归属人没有权限", "noview", true, "说明");
        sharedAgents.add(weak);

        // 归属人绑定自己的非公共员工
        ImAgentBindingResult mine = service.bindExisting("agt-1", bind(own, "agt-1", "shihao"));
        assertEquals(own, mine.workhubAgentId());
        assertEquals("周报助手", mine.name());
        assertEquals("agt-1分身", bindings().findByAgentId(own).getImAgentName(), "接入平台里的显示名以平台 /me 为准");
        assertEquals(ImBindingService.INTEGRATION_ACTOR, bindings().findByAgentId(own).getCreatedBy());

        // 别人不能绑定非公共员工
        assertEquals(Code.OWNER_FORBIDDEN, code(() -> service.bindExisting("agt-2", bind(other, "agt-2", "wangwu"))));
        assertNull(bindings().findByAgentId(other));

        // 公共员工：任何已对应的平台用户都可以发起
        assertEquals(publicOne, service.bindExisting("agt-3", bind(publicOne, "agt-3", "wangwu")).workhubAgentId());
        assertEquals("wangwu", db.mapper(ImIdentityMapper.class).findByImUserId("wangwu").getUsername());

        // 停用的员工不能绑定
        assertEquals("数字员工已停用，启用后才能绑定到接入平台", reason(() -> service.bindExisting("agt-4", bind(disabled, "agt-4", "shihao"))));
        // 归属人没有 agent:view 的员工不能绑定，哪怕是公共员工
        assertEquals(Code.OWNER_FORBIDDEN, code(() -> service.bindExisting("agt-5", bind(weak, "agt-5", "wangwu"))));
        // 员工不存在；发起人没有账号
        assertTrue(reason(() -> service.bindExisting("agt-6", bind("no-such-agent", "agt-6", "shihao"))).startsWith("数字员工不存在"));
        assertEquals(Code.OWNER_NOT_FOUND, code(() -> service.bindExisting("agt-7", bind(other, "agt-7", "stranger"))));

        assertEquals(2, db.count("pm_agent_integration_binding"));
        assertNoTokenLeak();
    }

    @Test
    void bindExistingRefusesSecondBindingsOnEitherSide() {
        String own = agent("周报助手", "shihao", true, "说明");
        String another = agent("巡检助手", "shihao", true, "说明");
        service.bindExisting("agt-1", bind(own, "agt-1", "shihao"));
        AgentImBindingEntity binding = bindings().findByAgentId(own);

        // 同一个平台 Agent 再绑别的员工；同一个员工再绑别的平台 Agent
        assertEquals(Code.AGENT_ALREADY_BOUND, code(() -> service.bindExisting("agt-1", bind(another, "agt-1", "shihao"))));
        assertEquals(Code.AGENT_ALREADY_BOUND, code(() -> service.bindExisting("agt-2", bind(own, "agt-2", "shihao"))));
        // 密钥失效的绑定：平台侧不能覆盖，要由管理员重新绑定
        bindings().markTokenInvalid(binding.getId(), NOW);
        assertEquals(Code.AGENT_ALREADY_BOUND, code(() -> service.bindExisting("agt-2", bind(own, "agt-2", "shihao"))));
        assertEquals(1, db.count("pm_agent_integration_binding"));

        // 删除同步留下的旧绑定：平台侧重新绑定已有员工时在原行上重新启用
        bindings().markRemoved(binding.getId(), NOW);
        ImAgentBindingResult revived = service.bindExisting("agt-9", bind(own, "agt-9", "shihao"));
        assertEquals(own, revived.workhubAgentId());
        assertEquals(STATUS_ACTIVE, revived.status());
        assertEquals("agt-9", bindings().findByAgentId(own).getImAgentId());
        assertEquals(1, db.count("pm_agent_integration_binding"), "仍是同一行，任务记录还挂在它下面");
    }

    // ================= 改名、删除、状态 =================

    @Test
    void renameOnlyChangesTheImDisplayName() {
        String agentId = service.createAndBind(create("agt_shihao_001", "shihao")).workhubAgentId();

        assertEquals(new ImAgentRenameResponse("agt_shihao_001", "新名字"),
                service.rename("agt_shihao_001", new ImAgentRenameRequest("新名字")));

        assertEquals("新名字", bindings().findByImAgentId("agt_shihao_001").getImAgentName());
        assertEquals("石浩分身", JSON.readValue(agentStore.get(agentId).configurationJson(), AgentConfiguration.class).name(),
                "数字员工自己的名字不变");
        assertEquals(Code.AGENT_NOT_FOUND, code(() -> service.rename("agt-unknown", new ImAgentRenameRequest("新名字"))));
        bindings().markRemoved(bindings().findByImAgentId("agt_shihao_001").getId(), NOW);
        assertEquals(Code.AGENT_NOT_FOUND, code(() -> service.rename("agt_shihao_001", new ImAgentRenameRequest("新名字"))),
                "删除同步过的不再存在");
    }

    @Test
    void removeStopsTheBindingDisablesTheAgentAndFailsTasksStillInFlight() {
        String agentId = service.createAndBind(create("agt_shihao_001", "shihao")).workhubAgentId();
        AgentImBindingEntity binding = bindings().findByImAgentId("agt_shihao_001");
        long inFlight = task(binding, "tsk-in-flight", STATUS_ACCEPTED);
        long received = task(binding, "tsk-received", STATUS_RECEIVED);
        long rejected = task(binding, "tsk-rejected", STATUS_REJECTED);
        long reported = task(binding, "tsk-reported", STATUS_REPORTED);
        task(binding, "tsk-finished", STATUS_FAILED);
        platform.json("POST", "/agent/v1/tasks/tsk-in-flight/fail", "{\"status\":\"failed\"}");

        assertTrue(service.remove("agt_shihao_001").removed());

        AgentImBindingEntity removed = bindings().findByImAgentId("agt_shihao_001");
        assertEquals(STATUS_REMOVED, removed.getStatus());
        assertEquals(Boolean.FALSE, removed.getImOnline());
        assertTrue(bindings().listConnectorBindings().isEmpty(), "连接器不再为它发心跳和拉任务");
        assertFalse(agentStore.get(agentId).enabled(), "数字员工被停用");
        verify(workbench).setEnabled(eq(agentId), anyLong(), eq(false), eq("shihao"));

        assertEquals(STATUS_FAILED, tasks().findById(inFlight).getStatus(), "在途任务收口为失败");
        assertEquals("AGENT_REMOVED", tasks().findById(inFlight).getFailureCode());
        assertEquals(STATUS_RECEIVED, tasks().findById(received).getStatus(), "还没接单的不动，留给对账按接单窗口过期");
        assertEquals(STATUS_REJECTED, tasks().findById(rejected).getStatus());
        assertEquals(STATUS_REPORTED, tasks().findById(reported).getStatus(), "已交回的不动");

        // 在途任务向接入平台报了失败
        var report = platform.last("POST", "/agent/v1/tasks/tsk-in-flight/fail");
        assertNotNull(report);
        assertEquals("Bearer " + TOKEN, report.header("Authorization"));
        assertEquals("wh-fail-tsk-in-flight", report.header("Idempotency-key"));
        assertTrue(report.body().contains("\"reason\":\"internal_error\""));
        assertEquals(1, platform.count("POST", "/agent/v1/tasks/tsk-in-flight/fail"));

        // 幂等：重复删除不再报失败、不再停用
        assertTrue(service.remove("agt_shihao_001").removed());
        assertTrue(service.remove("agt-never-existed").removed(), "本来就没有绑定也返回 removed=true");
        assertEquals(1, platform.count("POST", "/agent/v1/tasks/tsk-in-flight/fail"));
        verify(workbench, times(1)).setEnabled(anyString(), anyLong(), eq(false), anyString());
        assertNoTokenLeak();
    }

    @Test
    void removeStillDisablesTheAgentWhenTheOwnerCanNoLongerDoIt() {
        String agentId = service.createAndBind(create("agt_shihao_001", "shihao")).workhubAgentId();
        // 归属人账号已不可用：以归属人身份停用会被现有的准入挡住
        doThrow(new AccessDeniedException("缺少权限: agent:view"))
                .when(workbench).setEnabled(anyString(), anyLong(), anyBoolean(), anyString());

        assertTrue(service.remove("agt_shihao_001").removed());

        assertFalse(agentStore.get(agentId).enabled(), "退回直接停用，删除同步不会卡在停用这一步");
        assertEquals(STATUS_REMOVED, bindings().findByImAgentId("agt_shihao_001").getStatus());
        assertTrue(audits.stream().anyMatch(audit -> audit.startsWith("AGENT_INTEGRATION_REMOVE_DISABLE")));
    }

    @Test
    void stateReturnsTheBindingFactsAndTheGroupsThePlatformReportsRightNow() {
        String agentId = service.createAndBind(create("agt_shihao_001", "shihao")).workhubAgentId();

        ImAgentStatusResponse state = service.state("agt_shihao_001");

        assertEquals(agentId, state.workhubAgentId());
        assertEquals("SERVER", state.runMode());
        assertEquals(STATUS_ACTIVE, state.status());
        assertNull(state.lastHeartbeatAt(), "还没发过心跳");
        assertEquals(List.of(new ImGroupView("grp_workhub", "WorkHub分身联调测试")), state.groups());

        // 平台调不通：照常返回库里的事实，只是不带群
        platform.route("GET", "/agent/v1/me", recorded -> Reply.json(500, "{\"error\":{\"code\":\"INTERNAL\",\"message\":\"boom\"}}"));
        assertEquals(List.of(), service.state("agt_shihao_001").groups());
        assertEquals(STATUS_ACTIVE, bindings().findByImAgentId("agt_shihao_001").getStatus());

        // 平台拒绝密钥：绑定置为密钥失效，这次照常返回
        platform.route("GET", "/agent/v1/me",
                recorded -> Reply.json(401, "{\"error\":{\"code\":\"UNAUTHORIZED\",\"message\":\"bad token\"}}"));
        assertEquals(STATUS_TOKEN_INVALID, service.state("agt_shihao_001").status());
        assertEquals(STATUS_TOKEN_INVALID, bindings().findByImAgentId("agt_shihao_001").getStatus());

        assertEquals(Code.AGENT_NOT_FOUND, code(() -> service.state("agt-unknown")));
    }

    // ================= 可用员工清单 =================

    @Test
    void employeesListsTheUsersOwnAgentsPlusEnabledSharedOnes() {
        String online = agent("在线助手", "shihao", true, "说明");
        String disabled = agent("停用助手", "shihao", false, "说明");
        String ownPublic = agent("自己的公共助手", "shihao", true, "说明");
        sharedAgents.add(ownPublic);
        String longDescription = agent("说明很长", "shihao", true, "长".repeat(400));
        String foreignPublic = agent("别人的公共助手", "wangwu", true, "说明");
        sharedAgents.add(foreignPublic);
        String foreignDisabled = agent("别人停用的公共助手", "wangwu", false, "说明");
        sharedAgents.add(foreignDisabled);
        String foreignPrivate = agent("别人的私有助手", "wangwu", true, "说明");
        bound(online, "agt-online", NOW.minusSeconds(10));
        bound(foreignPublic, "agt-foreign", NOW.minusSeconds(120));

        ImEmployeesResponse response = service.employees("shihao", null);

        assertEquals("shihao", response.user().username());
        assertEquals("石浩", response.user().displayName());
        Map<String, ImEmployeeView> byId = new LinkedHashMap<>();
        response.employees().forEach(employee -> byId.put(employee.workhubAgentId(), employee));
        assertEquals(Set.of(online, disabled, ownPublic, longDescription, foreignPublic), byId.keySet(),
                "名下的全部员工，加上开放给接入平台且启用的公共员工；别人停用的、没开放的不列");

        ImEmployeeView bound = byId.get(online);
        assertTrue(bound.enabled());
        assertTrue(bound.online(), "45 秒内有心跳");
        assertFalse(bound.shared());
        assertEquals("agt-online", bound.agentId());
        assertEquals("agt-online名", bound.agentName());
        assertEquals("SERVER", bound.runMode());
        assertFalse(bound.canBind(), "已绑定的不能再绑");
        assertEquals(MODEL, bound.model());
        assertEquals("石浩", bound.ownerDisplayName());

        assertFalse(byId.get(foreignPublic).online(), "最近一次心跳在 45 秒之外");
        assertTrue(byId.get(foreignPublic).shared());
        assertEquals("王五", byId.get(foreignPublic).ownerDisplayName());
        assertNull(byId.get(disabled).agentId(), "未绑定时为空");
        assertNull(byId.get(disabled).runMode());
        assertFalse(byId.get(disabled).canBind(), "未绑定但没启用");
        assertTrue(byId.get(ownPublic).canBind(), "未绑定且启用");
        assertEquals(300, byId.get(longDescription).description().length(), "说明截到 300 字");

        // 按邮箱也能认人（忽略大小写）；别人看到的是他自己的清单
        assertEquals("shihao", service.employees(null, "ShiHao@Example.com").user().username());
        ImEmployeesResponse wangwu = service.employees("wangwu", null);
        assertTrue(wangwu.employees().stream().map(ImEmployeeView::workhubAgentId).anyMatch(foreignPrivate::equals));
        assertFalse(wangwu.employees().stream().map(ImEmployeeView::workhubAgentId).anyMatch(disabled::equals));

        assertEquals(Code.OWNER_NOT_FOUND, code(() -> service.employees("stranger", null)));
        assertEquals(Code.OWNER_NOT_FOUND, code(() -> service.employees("lisi", null)), "账号停用");
        assertEquals("userId 与 email 至少要提供一个", reason(() -> service.employees(" ", " ")));
    }

    // ================= 登录态：开放给接入平台、绑定状态、绑定列表、手工绑定 =================

    @Test
    void sharedToggleAndBindingStatusRespectOwnership() {
        String agentId = agent("周报助手", "shihao", true, "说明");

        // 未绑定：照常返回 bound=false、binding=null，不是 404
        ImAgentImView unbound = service.agentIm(agentId, "shihao");
        assertEquals(agentId, unbound.agentId());
        assertEquals("周报助手", unbound.agentName());
        assertFalse(unbound.bound());
        assertNull(unbound.binding());
        assertFalse(unbound.shared());

        // 只有归属人或持 agent:integration:manage 的人能改
        assertEquals("只有归属人或持 agent:integration:manage 的人可以修改「开放给接入平台」",
                assertThrows(AccessDeniedException.class, () -> service.setShared(agentId, true, "wangwu")).getMessage());
        assertTrue(service.setShared(agentId, true, "shihao").shared());
        assertTrue(sharedAgents.contains(agentId));
        assertFalse(service.setShared(agentId, false, "admin").shared(), "持 agent:integration:manage 的管理员也能改");
        assertTrue(audits.stream().anyMatch(audit -> audit.startsWith("AGENT_INTEGRATION_SHARED_ON")));
        assertTrue(audits.stream().anyMatch(audit -> audit.startsWith("AGENT_INTEGRATION_SHARED_OFF")));

        // 持 agent:manage 的人能看别人的员工的接入状态；普通人不能
        assertEquals(agentId, service.agentIm(agentId, "admin").agentId());
        assertThrows(AccessDeniedException.class, () -> service.agentIm(agentId, "wangwu"));
        assertTrue(reason(() -> service.agentIm("no-such-agent", "shihao")).startsWith("数字员工不存在"));
    }

    @Test
    void bindingsListCarriesTheAgentFactsNextToTheBinding() {
        String agentId = service.createAndBind(create("agt_shihao_001", "shihao")).workhubAgentId();
        AgentImBindingEntity binding = bindings().findByImAgentId("agt_shihao_001");
        bindings().markOnline(binding.getId(), NOW.minusSeconds(5));

        List<ImBindingListItem> items = service.listBindings();

        assertEquals(1, items.size());
        ImBindingListItem item = items.getFirst();
        assertEquals(agentId, item.agentId());
        assertEquals("石浩分身", item.agentName());
        assertTrue(item.agentEnabled());
        assertEquals("shihao", item.ownerUserName());
        assertEquals("石浩", item.ownerDisplayName());
        assertEquals("agt_shihao_001", item.platformAgentId());
        assertEquals("石浩分身", item.platformAgentName());
        assertEquals("SERVER", item.runMode());
        assertEquals(STATUS_ACTIVE, item.status());
        assertTrue(item.online());
        assertEquals(NOW.minusSeconds(5), item.lastHeartbeatAt());
        assertFalse(item.shared());
        assertFalse(JSON.writeValueAsString(items).contains(TOKEN));
    }

    @Test
    void bindManualBindsRepairsAndRevivesButNeverDuplicates() {
        String agentId = agent("周报助手", "shihao", true, "说明");
        String another = agent("巡检助手", "shihao", true, "说明");

        platform.me("agt-1", "一分身");
        ImAgentImView view = service.bindManual(agentId, platform.base, TOKEN2, "admin");
        assertTrue(view.bound());
        assertEquals("agt-1", view.binding().platformAgentId());
        assertEquals(STATUS_ACTIVE, view.binding().status());
        assertEquals("admin", bindings().findByAgentId(agentId).getCreatedBy());
        assertEquals(TOKEN2, service.access(bindings().findByAgentId(agentId)).token());
        assertFalse(JSON.writeValueAsString(view).contains(TOKEN2), "返回里没有明文密钥");

        // 启用中地绑着：409
        assertEquals(Code.AGENT_ALREADY_BOUND, code(() -> service.bindManual(agentId, platform.base, TOKEN2, "admin")));

        // 密钥失效：换新密钥重新启用（分身编号一致）
        bindings().markTokenInvalid(bindings().findByAgentId(agentId).getId(), NOW);
        platform.me("agt-1", "一分身");
        assertEquals(STATUS_ACTIVE, service.bindManual(agentId, platform.base, TOKEN, "admin").binding().status());
        assertEquals(TOKEN, service.access(bindings().findByAgentId(agentId)).token(), "密钥换成了新的");

        // 密钥失效，但新密钥属于另一个分身：409
        bindings().markTokenInvalid(bindings().findByAgentId(agentId).getId(), NOW);
        platform.me("agt-other", "别的分身");
        assertEquals(Code.AGENT_ALREADY_BOUND, code(() -> service.bindManual(agentId, platform.base, TOKEN, "admin")));

        // 删除同步之后：原行重新启用到新的分身
        bindings().markRemoved(bindings().findByAgentId(agentId).getId(), NOW);
        platform.me("agt-9", "九号分身");
        assertEquals("agt-9", service.bindManual(agentId, platform.base, TOKEN, "admin").binding().platformAgentId());
        assertEquals(1, db.count("pm_agent_integration_binding"), "仍是同一行");

        // 平台拒绝密钥；员工停用
        platform.route("GET", "/agent/v1/me",
                recorded -> Reply.json(403, "{\"error\":{\"code\":\"FORBIDDEN\",\"message\":\"revoked\"}}"));
        assertEquals(Code.TOKEN_INVALID, code(() -> service.bindManual(another, platform.base, TOKEN, "admin")));
        String disabled = agent("停用助手", "shihao", false, "说明");
        assertEquals("数字员工已停用，启用后才能绑定到接入平台", reason(() -> service.bindManual(disabled, platform.base, TOKEN, "admin")));
        assertEquals(1, db.count("pm_agent_integration_binding"));
        assertNoTokenLeak();
    }

    @Test
    void revokeMarksTheBindingTokenInvalidOnceAndNotifiesManagersOnce() {
        service.createAndBind(create("agt_shihao_001", "shihao"));
        AgentImBindingEntity binding = bindings().findByImAgentId("agt_shihao_001");
        bindings().markOnline(binding.getId(), NOW);

        assertTrue(service.revoke(binding, "接入平台拒绝了分身密钥（HTTP 401）"));

        AgentImBindingEntity revoked = bindings().findById(binding.getId());
        assertEquals(STATUS_TOKEN_INVALID, revoked.getStatus());
        assertEquals(Boolean.FALSE, revoked.getImOnline());
        assertTrue(bindings().listConnectorBindings().isEmpty(), "连接器不再为它发心跳和拉任务");
        assertEquals(TOKEN, service.access(revoked).token(), "密钥本身还在，换新密钥重新绑定前原样保留");

        assertFalse(service.revoke(binding, "又一次"), "只生效一次");
        // 只通知 agent:integration:manage 的持有人；通知里写清是哪个分身、该怎么办，没有密钥
        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(notifications, times(1)).createSystemNotification(eq("admin"), eq("AGENT_INTEGRATION_AGENT"), contains("石浩分身"),
                content.capture(), isNull(), isNull(), startsWith("agent-integration-token-invalid-"));
        assertTrue(content.getValue().contains("agt_shihao_001"));
        assertTrue(content.getValue().contains("重新手工绑定"));
        assertFalse(content.getValue().contains(TOKEN));
        verify(notifications, never()).createSystemNotification(eq("shihao"), any(), any(), any(), any(), any(), any());
        assertTrue(audits.stream().anyMatch(audit -> audit.startsWith("AGENT_INTEGRATION_TOKEN_INVALID")));
        assertNoTokenLeak();
    }

    // ================= T-21：更新接入密钥 =================

    @Test
    void updateAccessReplacesTheKeyAndGatewayOnlyAfterThePlatformConfirmsThem() {
        service.createAndBind(create("agt_shihao_001", "shihao"));
        String newGateway = platform.base + "/agent/v1";

        ImAgentBindingResult result = service.updateAccess("agt_shihao_001", new ImAccessUpdateRequest(newGateway, TOKEN2));

        // 返回与新建相同的绑定结果
        assertEquals(bindings().findByImAgentId("agt_shihao_001").getAgentId(), result.workhubAgentId());
        assertEquals("石浩分身", result.name());
        assertEquals(MODEL, result.model());
        assertEquals("SERVER", result.runMode());
        assertEquals(STATUS_ACTIVE, result.status());
        // 换了密文和网关；平台 Agent 编号、显示名、运行方式不动
        AgentImBindingEntity binding = bindings().findByImAgentId("agt_shihao_001");
        assertEquals(newGateway, binding.getImGateway());
        assertTrue(binding.getImTokenEncrypted().startsWith("mcp:v1:"), "库里仍是密文");
        assertFalse(binding.getImTokenEncrypted().contains(TOKEN2));
        assertEquals(TOKEN2, service.access(binding).token(), "换成了新密钥");
        assertEquals("agt_shihao_001", binding.getImAgentId());
        assertEquals("石浩分身", binding.getImAgentName());
        assertEquals("SERVER", binding.getRunMode());
        // 核对用的是新密钥：请求头里是新密钥，不是旧的
        assertEquals("Bearer " + TOKEN2, platform.last("GET", "/agent/v1/me").header("Authorization"));
        assertEquals(2, platform.count("GET", "/agent/v1/me"), "新建时核对一次、更新时核对一次");
        assertTrue(audits.stream().anyMatch(audit -> audit.startsWith("AGENT_INTEGRATION_ACCESS_UPDATE ")
                && audit.contains("\"platformAgentId\":\"agt_shihao_001\"")), () -> "缺少更新接入密钥的审计：" + audits);
        assertFalse(JSON.writeValueAsString(result).contains(TOKEN2));
        assertNoTokenLeak();
    }

    @Test
    void updateAccessRevivesABindingWhoseKeyStoppedWorking() {
        service.createAndBind(create("agt_shihao_001", "shihao"));
        AgentImBindingEntity binding = bindings().findByImAgentId("agt_shihao_001");
        bindings().markTokenInvalid(binding.getId(), NOW);
        assertTrue(bindings().listConnectorBindings().isEmpty(), "失效后连接器不再管它");

        ImAgentBindingResult result = service.updateAccess("agt_shihao_001", new ImAccessUpdateRequest(null, TOKEN2));

        assertEquals(STATUS_ACTIVE, result.status());
        AgentImBindingEntity revived = bindings().findById(binding.getId());
        assertEquals(STATUS_ACTIVE, revived.getStatus(), "密钥失效的绑定回到启用");
        assertEquals(platform.base, revived.getImGateway(), "不传网关时保持原值");
        assertEquals(TOKEN2, service.access(revived).token());
        assertEquals(1, bindings().listConnectorBindings().size(), "连接器下一轮接着为它发心跳");
        assertEquals(1, db.count("pm_agent_integration_binding"), "仍是同一行");

        // 网关是空白同样保持原值
        bindings().markTokenInvalid(binding.getId(), NOW);
        assertEquals(STATUS_ACTIVE, service.updateAccess("agt_shihao_001", new ImAccessUpdateRequest("   ", TOKEN)).status());
        assertEquals(platform.base, bindings().findById(binding.getId()).getImGateway());
    }

    @Test
    void updateAccessSavesNothingWhenThePlatformRejectsTheKeyOrItBelongsToAnotherAgent() {
        service.createAndBind(create("agt_shihao_001", "shihao"));
        String cipherBefore = bindings().findByImAgentId("agt_shihao_001").getImTokenEncrypted();

        // 密钥能用，但 /me 返回的是别的平台 Agent：TOKEN_INVALID
        platform.me("agt_someone_else", "别人的分身");
        BindingException mismatched = assertThrows(BindingException.class,
                () -> service.updateAccess("agt_shihao_001", new ImAccessUpdateRequest(platform.base, TOKEN2)));
        assertEquals(Code.TOKEN_INVALID, mismatched.code());
        assertTrue(mismatched.getMessage().contains("agt_someone_else") && mismatched.getMessage().contains("agt_shihao_001"));

        // 平台拒绝密钥（403）：TOKEN_INVALID
        platform.route("GET", "/agent/v1/me",
                recorded -> Reply.json(403, "{\"error\":{\"code\":\"FORBIDDEN\",\"message\":\"revoked\"}}"));
        assertEquals(Code.TOKEN_INVALID, code(() -> service.updateAccess("agt_shihao_001", new ImAccessUpdateRequest(platform.base, TOKEN2))));

        // 调不通：按 502 那一类原样抛出
        assertEquals(Category.UNREACHABLE, assertThrows(ImAgentClientException.class,
                () -> service.updateAccess("agt_shihao_001", new ImAccessUpdateRequest("http://127.0.0.1:9", TOKEN2))).category());

        AgentImBindingEntity binding = bindings().findByImAgentId("agt_shihao_001");
        assertEquals(cipherBefore, binding.getImTokenEncrypted(), "核对不通过时密文不变");
        assertEquals(platform.base, binding.getImGateway());
        assertEquals(TOKEN, service.access(binding).token(), "仍是原来的密钥");
        assertFalse(audits.stream().anyMatch(audit -> audit.startsWith("AGENT_INTEGRATION_ACCESS_UPDATE")));
    }

    @Test
    void updateAccessIsIdempotentRefusesRemovedBindingsAndValidatesTheRequest() {
        // 传入与现有相同的值也照常成功，不多出绑定
        service.createAndBind(create("agt_shihao_001", "shihao"));
        assertEquals(STATUS_ACTIVE, service.updateAccess("agt_shihao_001", new ImAccessUpdateRequest(platform.base, TOKEN)).status());
        assertEquals(STATUS_ACTIVE, service.updateAccess("agt_shihao_001", new ImAccessUpdateRequest("  ", TOKEN)).status());
        AgentImBindingEntity binding = bindings().findByImAgentId("agt_shihao_001");
        assertEquals(STATUS_ACTIVE, binding.getStatus());
        assertEquals(TOKEN, service.access(binding).token());
        assertEquals(1, db.count("pm_agent_integration_binding"));

        // 从来没有绑定；删除同步之后
        assertEquals(Code.AGENT_NOT_FOUND, code(() -> service.updateAccess("agt_none", new ImAccessUpdateRequest(null, TOKEN2))));
        bindings().markRemoved(binding.getId(), NOW);
        assertEquals(Code.AGENT_NOT_FOUND, code(() -> service.updateAccess("agt_shihao_001", new ImAccessUpdateRequest(null, TOKEN2))));
        assertEquals(STATUS_REMOVED, bindings().findById(binding.getId()).getStatus());

        // 参数不合法
        assertEquals("agentId 不能为空", reason(() -> service.updateAccess(" ", new ImAccessUpdateRequest(null, TOKEN2))));
        assertEquals("请求体不能为空", reason(() -> service.updateAccess("agt_shihao_001", null)));
        assertEquals("token 不能为空", reason(() -> service.updateAccess("agt_shihao_001", new ImAccessUpdateRequest(null, " "))));
        assertEquals("token 不能超过 512 个字符",
                reason(() -> service.updateAccess("agt_shihao_001", new ImAccessUpdateRequest(null, "x".repeat(513)))));
        assertEquals("gateway 不能超过 255 个字符",
                reason(() -> service.updateAccess("agt_shihao_001", new ImAccessUpdateRequest("http://platform.test/" + "x".repeat(300), TOKEN2))));
        assertEquals("平台网关地址必须以 http:// 或 https:// 开头",
                reason(() -> service.updateAccess("agt_shihao_001", new ImAccessUpdateRequest("ftp://platform.test", TOKEN2))));
        assertEquals(0, platform.count("GET", "/agent/v1/me") - 3, "参数不合法时不调平台");
    }

    // ================= 工具 =================

    private AgentImBindingMapper bindings() {
        return f.bindings;
    }

    private AgentImTaskMapper tasks() {
        return f.tasks;
    }

    private ImAgentCreateRequest create(String imAgentId, String owner) {
        return new ImAgentCreateRequest(imAgentId, "石浩分身", null, new ImOwner(owner, "石浩", null),
                new ImAccess(platform.base, TOKEN), null, null);
    }

    /** 绑定已有的请求；同时让假平台用 imAgentId 应答 /me。 */
    private ImAgentBindRequest bind(String agentId, String imAgentId, String owner) {
        platform.me(imAgentId, imAgentId + "分身");
        return new ImAgentBindRequest(agentId, new ImOwner(owner, "石浩", null), new ImAccess(platform.base, TOKEN));
    }

    private String agent(String name, String owner, boolean enabled, String description) {
        return f.agent(name, owner, enabled, description);
    }

    private void bound(String agentId, String imAgentId, LocalDateTime lastHeartbeat) {
        f.bound(agentId, imAgentId, lastHeartbeat);
    }

    private long task(AgentImBindingEntity binding, String imTaskId, String status) {
        LocalDateTime acceptedAt = STATUS_RECEIVED.equals(status) ? null : NOW.minusMinutes(1);
        return f.task(binding.getId(), imTaskId, status, acceptedAt, NOW).getId();
    }

    private void assertNoTokenLeak() {
        f.assertNoTokenLeak();
    }

    private static Code code(Executable call) {
        return assertThrows(BindingException.class, call).code();
    }

    private static String reason(Executable call) {
        return assertThrows(IllegalArgumentException.class, call).getMessage();
    }
}
