package cn.aslight.workhub.service.im;

import cn.aslight.workhub.dao.im.AgentIntegrationLinkMapper;
import cn.aslight.workhub.model.im.AgentImBindingEntity;
import cn.aslight.workhub.model.im.AgentIntegrationLinkEntity;
import cn.aslight.workhub.model.im.ImAccess;
import cn.aslight.workhub.model.im.ImAgentCreateRequest;
import cn.aslight.workhub.model.im.ImAgentCreateResult;
import cn.aslight.workhub.model.im.ImAgentLinkRequest;
import cn.aslight.workhub.model.im.ImAgentLinkResult;
import cn.aslight.workhub.model.im.ImAgentLinkView;
import cn.aslight.workhub.model.im.ImIdentityEntity;
import cn.aslight.workhub.model.im.ImLinkRemovedResponse;
import cn.aslight.workhub.model.im.ImLinkRequest;
import cn.aslight.workhub.model.im.ImLinkUpdateRequest;
import cn.aslight.workhub.model.im.ImOwner;
import cn.aslight.workhub.service.agent.AgentWorkbenchService;
import cn.aslight.workhub.service.im.ImBindingService.BindingException;
import cn.aslight.workhub.service.im.ImBindingService.BindingException.Code;
import cn.aslight.workhub.service.im.ImIdentityService.Sender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.mockito.ArgumentCaptor;
import org.springframework.security.access.AccessDeniedException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static cn.aslight.workhub.model.im.AgentIntegrationLinkEntity.STATUS_ACTIVE;
import static cn.aslight.workhub.model.im.AgentIntegrationLinkEntity.STATUS_REVOKED;
import static cn.aslight.workhub.service.im.AgentIntegrationLinkService.ACTION_CREATE;
import static cn.aslight.workhub.service.im.AgentIntegrationLinkService.ACTION_REENABLE;
import static cn.aslight.workhub.service.im.AgentIntegrationLinkService.ACTION_REVOKE;
import static cn.aslight.workhub.service.im.AgentIntegrationLinkService.ACTION_ROTATE;
import static cn.aslight.workhub.service.im.AgentIntegrationLinkService.ACTION_UPDATE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * REQ-f28567e3 T-23a：绑定服务里与关联有关的接线（Design 3.12）。装配见 {@link ImServiceFixture}；关联自己的规则在
 * {@link AgentIntegrationLinkServiceTest} 里核对，这里看的是接线：创建的两种模式（校验都在写库和调平台之前、同一个事务、重复调用）、
 * 平台侧四个接口怎么从平台 Agent 编号找到数字员工、删除同步时一并解除、三个页面接口的归属与操作人，以及审计里不出现任何凭据。
 */
class ImBindingServiceLinkTest {
    private static final String TOKEN = ImServiceFixture.TOKEN;
    /** 对方 Agent 给 WorkHub 的凭据（和分身接入密钥不是一把）。 */
    private static final String PEER_TOKEN = "peer-secret-9c1d2e";
    private static final String PEER_TOKEN2 = "peer-secret-renewed";
    private static final String ENDPOINT = "http://10.10.8.21:18080/agent/peer";
    private static final String ACTOR = ImBindingService.INTEGRATION_ACTOR;
    private static final ObjectMapper JSON = ImServiceFixture.JSON;
    private static final LocalDateTime NOW = ImServiceFixture.NOW;
    /** 假平台的 /me 认的平台 Agent（见 {@link ImServiceFixture}）。 */
    private static final String AGENT = "agt_shihao_001";
    /** 关联凭据的样子：whp_ 加 32 个字节的 Base64URL（不带填充）。 */
    private static final String CREDENTIAL = "whp_[A-Za-z0-9_-]{43}";

    private ImServiceFixture f;
    private ImFakePlatform platform;
    private ImServiceTestDatabase db;
    private AgentWorkbenchService workbench;
    private ImBindingService service;
    private AgentIntegrationLinkMapper links;
    private List<String> audits;

    @BeforeEach
    void setUp() {
        f = ImServiceFixture.start();
        platform = f.platform;
        db = f.db;
        workbench = f.workbench;
        service = f.bindingService;
        links = f.links;
        audits = f.audits;
    }

    @AfterEach
    void tearDown() throws Exception {
        f.close();
    }

    // ================= 创建的两种模式 =================

    @Test
    void createAndLinkBuildsTheEmployeeTheBindingAndTheLinkTogether() {
        ImAgentCreateResult result = service.createAndBind(createAndLink(link("peer-local-1", null)));

        String agentId = result.workhubAgentId();
        assertNotNull(agentId);
        assertEquals("石浩分身", result.name());
        assertEquals("SERVER", result.runMode());
        assertEquals(AgentImBindingEntity.STATUS_ACTIVE, result.status());
        assertNotNull(result.link());
        assertTrue(result.link().credential().matches(CREDENTIAL), "关联凭据只在这时返回：" + result.link().credential());

        // 员工启用了、绑定在、关联挂在同一个员工上；没传 link.owner 时对方 Agent 背后的人就是分身的归属人
        assertTrue(f.agentStore.get(agentId).enabled());
        AgentImBindingEntity binding = f.bindings.findByImAgentId(AGENT);
        assertEquals(agentId, binding.getAgentId());
        AgentIntegrationLinkEntity row = links.findById(result.link().linkId());
        assertEquals(agentId, row.getAgentId());
        assertEquals("LOCAL", row.getPeerType(), "类型不分大小写，存大写");
        assertEquals("peer-local-1", row.getPeerAgentId());
        assertEquals("本地助手", row.getPeerAgentName());
        assertEquals(ENDPOINT, row.getPeerEndpoint());
        assertEquals("shihao", row.getPeerUsername());
        assertEquals(ACTOR, row.getCreatedBy(), "接入平台发起的，操作人是系统主体");
        // 两把凭据都不以明文落库：对方给的是密文，能解回原值；WorkHub 发出的只有摘要
        assertFalse(row.getPeerTokenEncrypted().contains(PEER_TOKEN));
        assertEquals(PEER_TOKEN, f.crypto.decrypt(row.getPeerTokenEncrypted()));
        assertEquals(AgentIntegrationLinkService.digest(result.link().credential()), row.getCredentialHash());
        assertEquals(result.link().linkId(), f.linkService().authenticate(result.link().credential()).getId(), "凭据认得出这条关联");

        // 平台只核对了一次密钥，员工只建了一个
        assertEquals(1, platform.count("GET", "/agent/v1/me"));
        verify(workbench, times(1)).create(any(), eq("shihao"));
        f.assertNoLeak(TOKEN, PEER_TOKEN, result.link().credential());
    }

    @Test
    void createAndLinkResolvesThePersonBehindThePeerByTheSameThreeRulesAsTheOwner() {
        // 规则一：这个平台用户已经对应过账号
        f.identities.bind(new Sender("plat-u-9", "王五", null), "wangwu", ImIdentityEntity.SOURCE_ADMIN, "tester", null);
        long mapped = service.createAndBind(createAndLink(link("peer-1", new ImOwner("plat-u-9", "王五", null))))
                .link().linkId();
        assertEquals("wangwu", links.findById(mapped).getPeerUsername());

        // 规则二：按邮箱；规则三：按账号名。传了就以传的为准，不是分身的归属人
        long byEmail = service.createAndBind(as("agt_2", createAndLink(link("peer-1",
                new ImOwner("someone", "石浩", "shihao@example.com"))))).link().linkId();
        assertEquals("shihao", links.findById(byEmail).getPeerUsername());
        long byName = service.createAndBind(as("agt_3", createAndLink(link("peer-1", new ImOwner("wangwu", "王五", null)))))
                .link().linkId();
        assertEquals("wangwu", links.findById(byName).getPeerUsername());

        assertEquals(3, f.agentStore.size(), "三个平台 Agent 各建一个分身");
        assertEquals(3, db.count("pm_agent_integration_link"));
        assertEquals(3, db.count("pm_agent_integration_binding"));
    }

    @Test
    void createAndLinkLeavesNoBindingLinkOrAuditWhenTheLinkCannotBeWritten() {
        // 员工表在内存里（替身），不受事务管，所以这里只断言库里的三张表。正式代码里建员工是 @Transactional，会跟着回滚。
        // 关联和它的审计都写进去了才出错：同一个事务里，前面的绑定、关联和两条审计都要跟着回滚
        f.auditsToTheDatabase(ACTION_CREATE::equals);

        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> service.createAndBind(createAndLink(link("peer-1", null))));

        assertEquals("审计写入之后出错：" + ACTION_CREATE, failure.getMessage());
        assertEquals(0, db.count("pm_agent_integration_binding"), "绑定没有留下");
        assertEquals(0, db.count("pm_agent_integration_link"), "写进去的关联也回滚了");
        assertEquals(0, db.count("pm_agent_audit"), "审计一条都没有");
    }

    @Test
    void createAndLinkValidatesTheModeTheLinkAndItsOwnerBeforeWritingOrCallingThePlatform() {
        // mode 非法
        assertEquals("mode 只能是 CREATE 或 CREATE_AND_LINK",
                reason(() -> service.createAndBind(withMode("REMOTE", link("peer-1", null)))));
        // CREATE_AND_LINK 缺 link
        assertEquals("mode 是 CREATE_AND_LINK 时必须带 link",
                reason(() -> service.createAndBind(withMode("CREATE_AND_LINK", null))));
        // 带了 link 但 mode 不是 CREATE_AND_LINK：没传 mode、传了 CREATE，都不悄悄忽略
        assertEquals("带了 link 时 mode 必须是 CREATE_AND_LINK",
                reason(() -> service.createAndBind(withMode(null, link("peer-1", null)))));
        assertEquals("带了 link 时 mode 必须是 CREATE_AND_LINK",
                reason(() -> service.createAndBind(withMode("create", link("peer-1", null)))));

        // link 的字段：复用关联服务的规则和文案
        assertEquals("对方 Agent 编号不能为空",
                reason(() -> service.createAndBind(createAndLink(with(" ", "本地助手", "LOCAL", ENDPOINT, PEER_TOKEN, null)))));
        assertEquals("对方 Agent 名称不能超过 128 个字符",
                reason(() -> service.createAndBind(createAndLink(with("peer-1", "名".repeat(129), "LOCAL", ENDPOINT, PEER_TOKEN, null)))));
        assertEquals("对方 Agent 类型只能是 LOCAL、PLATFORM 或 EXTERNAL",
                reason(() -> service.createAndBind(createAndLink(with("peer-1", "本地助手", "REMOTE", ENDPOINT, PEER_TOKEN, null)))));
        assertEquals("对方 Agent 的地址必须以 http:// 或 https:// 开头",
                reason(() -> service.createAndBind(createAndLink(with("peer-1", "本地助手", "LOCAL", "10.10.8.21:18080", PEER_TOKEN, null)))));
        assertEquals("对方 Agent 给的凭据不能超过 512 个字符",
                reason(() -> service.createAndBind(createAndLink(with("peer-1", "本地助手", "LOCAL", ENDPOINT, "x".repeat(513), null)))));
        assertEquals("对方 Agent 给的凭据含有空白或非 ASCII 字符",
                reason(() -> service.createAndBind(createAndLink(with("peer-1", "本地助手", "LOCAL", ENDPOINT, "abc def", null)))));

        // 对方 Agent 背后的人对不上启用的账号：404 AGENT_OWNER_NOT_FOUND，同样发生在建员工之前
        assertEquals(Code.OWNER_NOT_FOUND, code(() -> service.createAndBind(createAndLink(link("peer-1",
                new ImOwner("stranger", "陌生人", "nobody@example.com"))))));
        assertEquals(Code.OWNER_NOT_FOUND, code(() -> service.createAndBind(createAndLink(link("peer-1", new ImOwner("lisi", "李四", null))))),
                "账号停用也算没有");

        assertTrue(f.agentStore.isEmpty(), "员工替身没有被调用");
        verify(workbench, never()).create(any(), anyString());
        assertEquals(0, db.count("pm_agent_integration_binding"));
        assertEquals(0, db.count("pm_agent_integration_link"));
        assertTrue(platform.requests.isEmpty(), "平台 /me 没有被调");
        assertTrue(audits.isEmpty());
    }

    @Test
    void replayingCreateAndLinkReturnsTheExistingResultAndMakesSureTheLinkExists() {
        ImAgentCreateResult first = service.createAndBind(createAndLink(link("peer-local-1", null)));
        platform.forgetRequests();
        audits.clear();

        // 同一个对方 Agent 重放：已有结果 + 已有那条关联，凭据为 null；不新建员工、不调平台、不写审计
        ImAgentCreateResult replay = service.createAndBind(createAndLink(link("peer-local-1", null)));
        assertEquals(first.workhubAgentId(), replay.workhubAgentId());
        assertEquals(first.link().linkId(), replay.link().linkId());
        assertNull(replay.link().credential(), "凭据只在建立的那一次给");
        assertEquals(1, f.agentStore.size());
        assertEquals(1, db.count("pm_agent_integration_link"));
        assertEquals(1, db.count("pm_agent_integration_binding"));
        assertTrue(platform.requests.isEmpty(), "重复调用不再调平台");
        verify(workbench, times(1)).create(any(), anyString());
        assertTrue(audits.isEmpty());

        // 关联已解除时重放：在原行上重新启用，拿到新凭据，旧凭据作废
        assertTrue(service.revokeLink(AGENT, first.link().linkId()).removed());
        audits.clear();
        ImAgentCreateResult revived = service.createAndBind(createAndLink(link("peer-local-1", null)));
        assertEquals(first.workhubAgentId(), revived.workhubAgentId());
        assertEquals(first.link().linkId(), revived.link().linkId(), "还是同一行");
        assertNotNull(revived.link().credential(), "拿到新凭据");
        assertNotEquals(first.link().credential(), revived.link().credential());
        assertEquals(STATUS_ACTIVE, links.findById(first.link().linkId()).getStatus());
        assertEquals(List.of(ACTION_REENABLE), actions());
        assertNull(f.linkService().authenticate(first.link().credential()));
        assertEquals(first.link().linkId(), f.linkService().authenticate(revived.link().credential()).getId());

        // 重放时带的是另一个对方 Agent：给这个分身再建一条
        audits.clear();
        ImAgentCreateResult another = service.createAndBind(createAndLink(link("peer-local-2", null)));
        assertEquals(first.workhubAgentId(), another.workhubAgentId());
        assertNotEquals(first.link().linkId(), another.link().linkId());
        assertNotNull(another.link().credential());
        assertEquals(2, db.count("pm_agent_integration_link"));
        assertEquals(List.of(ACTION_CREATE), actions());
        assertEquals(1, f.agentStore.size());
        assertTrue(platform.requests.isEmpty(), "三种重放都没有调平台");

        f.assertNoLeak(TOKEN, PEER_TOKEN, first.link().credential(), revived.link().credential(), another.link().credential());
    }

    @Test
    void createWithoutALinkBehavesAsBeforeAndADeletedAvatarStillCannotBeRecreated() {
        ImAgentCreateResult plain = service.createAndBind(create());
        assertNull(plain.link(), "不传 mode 就是单纯创建");
        assertEquals(0, db.count("pm_agent_integration_link"));
        String json = JSON.writeValueAsString(plain);
        assertTrue(json.contains("\"link\":null"), "CREATE 时 link 序列化成 null：" + json);
        assertFalse(json.contains("credential"));

        // mode 写 CREATE（不分大小写）也一样
        assertNull(service.createAndBind(as("agt_2", withMode("create", null))).link());
        assertEquals(0, db.count("pm_agent_integration_link"));

        // 平台 Agent 已删除同步：照旧 409，不做关联
        service.remove(AGENT);
        audits.clear();
        assertEquals(Code.AGENT_ALREADY_BOUND, code(() -> service.createAndBind(createAndLink(link("peer-1", null)))));
        assertEquals(0, db.count("pm_agent_integration_link"));
        assertEquals(2, f.agentStore.size());
        assertTrue(audits.isEmpty());
    }

    // ================= 平台侧的四个接口 =================

    @Test
    void linkAddsALinkToTheEmployeeBehindThePlatformAgent() {
        String agentId = service.createAndBind(create()).workhubAgentId();
        audits.clear();

        ImAgentLinkResult result = service.link(AGENT, link("peer-local-1", null));
        assertTrue(result.credential().matches(CREDENTIAL));
        AgentIntegrationLinkEntity row = links.findById(result.linkId());
        assertEquals(agentId, row.getAgentId(), "路径里是平台 Agent 编号，关联挂在它绑的数字员工上");
        assertEquals("shihao", row.getPeerUsername(), "没传背后的人时默认是分身的归属人");
        assertEquals(ACTOR, row.getCreatedBy());
        assertEquals(PEER_TOKEN, f.crypto.decrypt(row.getPeerTokenEncrypted()));
        assertEquals(List.of(ACTION_CREATE), actions());

        // 幂等：同一个对方 Agent 再来一次，返回同一条，凭据为 null
        ImAgentLinkResult again = service.link(AGENT, link("peer-local-1", null));
        assertEquals(result.linkId(), again.linkId());
        assertNull(again.credential());
        assertEquals(1, db.count("pm_agent_integration_link"));
        assertEquals(List.of(ACTION_CREATE), actions(), "不重复写审计");

        assertEquals("link 不能为空", reason(() -> service.link(AGENT, null)));
        assertEquals("agentId 不能为空", reason(() -> service.link(" ", link("peer-1", null))));
        assertEquals("对方 Agent 的地址必须以 http:// 或 https:// 开头",
                reason(() -> service.link("agt-unknown", with("peer-1", "本地助手", "LOCAL", "ftp://10.10.8.21", PEER_TOKEN, null))),
                "参数不合法时不查库，先于 404");
        // 背后的人对不上启用的账号：404 AGENT_OWNER_NOT_FOUND，不写库
        assertEquals(Code.OWNER_NOT_FOUND, code(() -> service.link(AGENT,
                link("peer-3", new ImOwner("stranger", "陌生人", "nobody@example.com")))));
        assertEquals(1, db.count("pm_agent_integration_link"));
        assertEquals(List.of(ACTION_CREATE), actions());
        f.assertNoLeak(TOKEN, PEER_TOKEN, result.credential());

        // 平台 Agent 从来没有、已随删除同步作废：404 AGENT_NOT_FOUND
        assertEquals(Code.AGENT_NOT_FOUND, code(() -> service.link("agt-unknown", link("peer-2", null))));
        f.bindings.markRemoved(f.bindings.findByImAgentId(AGENT).getId(), NOW);
        assertEquals(Code.AGENT_NOT_FOUND, code(() -> service.link(AGENT, link("peer-2", null))));
        assertEquals(1, db.count("pm_agent_integration_link"));
    }

    @Test
    void linksListsTheEmployeesLinksIncludingRevokedOnesNewestFirst() {
        String agentId = service.createAndBind(create()).workhubAgentId();
        assertEquals(List.of(), service.links(AGENT), "没有时是空列表");

        long first = service.link(AGENT, link("peer-1", null)).linkId();
        f.clock.advance(Duration.ofMinutes(1));
        long second = service.link(AGENT, link("peer-2", null)).linkId();
        service.revokeLink(AGENT, second);

        List<ImAgentLinkView> views = service.links(AGENT);
        assertEquals(List.of(second, first), views.stream().map(ImAgentLinkView::linkId).toList(), "建立时间新的在前");
        assertEquals(new ImAgentLinkView(first, agentId, "LOCAL", "peer-1", "本地助手", ENDPOINT, "shihao", STATUS_ACTIVE, ACTOR, NOW, NOW),
                views.get(1));
        assertEquals(STATUS_REVOKED, views.get(0).status(), "已解除的也列出来，状态标明");
        String json = JSON.writeValueAsString(views);
        for (String secret : List.of(TOKEN, PEER_TOKEN, "credentialHash", "peerTokenEncrypted")) {
            assertFalse(json.contains(secret), "清单里不能有凭据：" + secret);
        }

        assertEquals(Code.AGENT_NOT_FOUND, code(() -> service.links("agt-unknown")));
        assertEquals("agentId 不能为空", reason(() -> service.links(" ")));
    }

    @Test
    void updateLinkChangesTheEndpointOrThePeerTokenAndRotationInvalidatesTheOldCredential() {
        service.createAndBind(create());
        ImAgentLinkResult created = service.link(AGENT, link("peer-1", null));
        long linkId = created.linkId();
        audits.clear();

        // 只改地址：对方给的凭据不动，不重发凭据
        assertNull(service.updateLink(AGENT, linkId, new ImLinkUpdateRequest(ENDPOINT + "/v2", null, null)).credential());
        assertEquals(ENDPOINT + "/v2", links.findById(linkId).getPeerEndpoint());
        assertEquals(PEER_TOKEN, f.crypto.decrypt(links.findById(linkId).getPeerTokenEncrypted()));
        assertEquals(linkId, f.linkService().authenticate(created.credential()).getId(), "没重发，原凭据仍有效");

        // 只改对方给的凭据：地址保持原值，库里不是明文
        assertNull(service.updateLink(AGENT, linkId, new ImLinkUpdateRequest(null, PEER_TOKEN2, false)).credential());
        assertEquals(ENDPOINT + "/v2", links.findById(linkId).getPeerEndpoint());
        assertFalse(links.findById(linkId).getPeerTokenEncrypted().contains(PEER_TOKEN2));
        assertEquals(PEER_TOKEN2, f.crypto.decrypt(links.findById(linkId).getPeerTokenEncrypted()));

        // 重发凭据：拿到新的，旧的立即作废
        String rotated = service.updateLink(AGENT, linkId, new ImLinkUpdateRequest(null, null, true)).credential();
        assertTrue(rotated.matches(CREDENTIAL));
        assertNotEquals(created.credential(), rotated);
        assertNull(f.linkService().authenticate(created.credential()), "旧凭据认不出");
        assertEquals(linkId, f.linkService().authenticate(rotated).getId(), "新凭据认得出");
        assertEquals(List.of(ACTION_UPDATE, ACTION_UPDATE, ACTION_ROTATE), actions());

        // 三样都不传：400；不合法的值：400。都不写审计
        assertEquals("endpoint 与 token 至少要提供一个",
                reason(() -> service.updateLink(AGENT, linkId, new ImLinkUpdateRequest(null, null, null))));
        assertEquals("endpoint 与 token 至少要提供一个",
                reason(() -> service.updateLink(AGENT, linkId, new ImLinkUpdateRequest(" ", "  ", false))));
        assertEquals("请求体不能为空", reason(() -> service.updateLink(AGENT, linkId, null)));
        assertEquals("对方 Agent 的地址必须以 http:// 或 https:// 开头",
                reason(() -> service.updateLink(AGENT, linkId, new ImLinkUpdateRequest("ftp://10.10.8.21", null, null))));
        assertEquals("对方 Agent 给的凭据不能超过 512 个字符",
                reason(() -> service.updateLink(AGENT, linkId, new ImLinkUpdateRequest(null, "x".repeat(513), true))));
        assertEquals(3, audits.size());
        f.assertNoLeak(TOKEN, PEER_TOKEN, PEER_TOKEN2, created.credential(), rotated);
    }

    @Test
    void updateLinkAndRevokeLinkTreatAnotherAgentsLinkAsNonExistent() {
        // 先建 AGENT（假平台的 /me 默认认它），再把 /me 切到 agt_wangwu 建另一个分身
        String mine = service.createAndBind(create()).workhubAgentId();
        String otherAvatar = service.createAndBind(as("agt_wangwu", create())).workhubAgentId();
        long otherLink = service.link("agt_wangwu", link("peer-1", null)).linkId();
        long mineLink = service.link(AGENT, link("peer-1", null)).linkId();
        audits.clear();

        // 更新：linkId 是别的分身的、从来没有这条、平台 Agent 没有启用中的绑定——都是 404。前两种是同一句话，
        // 不从措辞上透露别的分身有没有这条关联；别的分身的关联原样不动
        BindingException foreign = assertThrows(BindingException.class,
                () -> service.updateLink(AGENT, otherLink, new ImLinkUpdateRequest(ENDPOINT + "/v9", null, true)));
        assertEquals(Code.AGENT_NOT_FOUND, foreign.code());
        assertEquals("关联不存在：" + otherLink, foreign.getMessage());
        assertEquals("关联不存在：999999",
                notFound(() -> service.updateLink(AGENT, 999999L, new ImLinkUpdateRequest(ENDPOINT, null, true))));
        assertEquals(Code.AGENT_NOT_FOUND, code(() -> service.updateLink("agt-unknown", mineLink, new ImLinkUpdateRequest(ENDPOINT, null, true))));
        AgentIntegrationLinkEntity untouched = links.findById(otherLink);
        assertEquals(otherAvatar, untouched.getAgentId());
        assertEquals(STATUS_ACTIVE, untouched.getStatus());
        assertEquals(ENDPOINT, untouched.getPeerEndpoint());
        assertEquals(0L, untouched.getVersion());

        // 解除：别的分身的、从来没有的 404；自己的成功，再解除一次 removed=false
        assertEquals("关联不存在：" + otherLink, notFound(() -> service.revokeLink(AGENT, otherLink)));
        assertEquals("关联不存在：999999", notFound(() -> service.revokeLink(AGENT, 999999L)));
        assertEquals(Code.AGENT_NOT_FOUND, code(() -> service.revokeLink("agt-unknown", mineLink)));
        assertEquals(STATUS_ACTIVE, links.findById(mineLink).getStatus());
        assertEquals(new ImLinkRemovedResponse(mineLink, true), service.revokeLink(AGENT, mineLink));
        assertEquals(STATUS_REVOKED, links.findById(mineLink).getStatus());
        assertEquals(new ImLinkRemovedResponse(mineLink, false), service.revokeLink(AGENT, mineLink), "幂等：已经解除过");
        assertEquals(List.of(ACTION_REVOKE), actions(), "解除只记一条审计");
        assertEquals("接入平台解除了关联", payloadOf(audits.getFirst()).get("reason"));

        // 已解除的关联不能更新，也按同一句话回；重复解除、失败的更新都不改它
        assertEquals("关联不存在：" + mineLink,
                notFound(() -> service.updateLink(AGENT, mineLink, new ImLinkUpdateRequest(ENDPOINT, null, true))));
        assertEquals(1L, links.findById(mineLink).getVersion());
    }

    // ================= 删除同步 =================

    @Test
    void removeRevokesEveryActiveLinkOfTheAvatarAndRecordsHowMany() {
        String agentId = service.createAndBind(create()).workhubAgentId();
        String otherAvatar = service.createAndBind(as("agt_wangwu", create())).workhubAgentId();
        String credential = service.link(AGENT, link("peer-1", null)).credential();
        long second = service.link(AGENT, link("peer-2", null)).linkId();
        long foreign = service.link("agt_wangwu", link("peer-1", null)).linkId();
        audits.clear();

        assertTrue(service.remove(AGENT).removed());

        assertEquals(List.of(STATUS_REVOKED, STATUS_REVOKED), links.listByAgent(agentId).stream()
                .map(AgentIntegrationLinkEntity::getStatus).toList(), "两条启用中的关联都解除了");
        assertEquals(STATUS_REVOKED, links.findById(second).getStatus());
        assertEquals(STATUS_ACTIVE, links.findById(foreign).getStatus(), "别的分身的关联不动");
        assertNull(f.linkService().authenticate(credential), "凭据跟着作废");
        // 审计：每条关联各有一条解除审计，原因「分身已删除」；删除同步那条的 payload 里 revokedLinks=2
        List<String> revokes = audits.stream().filter(audit -> audit.startsWith(ACTION_REVOKE + " ")).toList();
        assertEquals(2, revokes.size());
        revokes.forEach(audit -> assertEquals("分身已删除", payloadOf(audit).get("reason"), audit));
        String removal = audits.stream().filter(audit -> audit.startsWith("AGENT_INTEGRATION_REMOVE ")).findFirst().orElseThrow();
        assertEquals("2", payloadOf(removal).get("revokedLinks"));
        assertEquals("0", payloadOf(removal).get("abandonedTasks"));
        assertEquals(3, audits.size());
        f.assertNoLeak(TOKEN, PEER_TOKEN, credential);

        // 重复调用：不再重复写解除审计，也不重复写删除同步的审计
        audits.clear();
        assertTrue(service.remove(AGENT).removed());
        assertTrue(audits.isEmpty());
        assertEquals(STATUS_ACTIVE, links.findById(foreign).getStatus());
        assertEquals(otherAvatar, links.findById(foreign).getAgentId());
    }

    @Test
    void removeWithoutLinksRecordsZeroAndCatchesUpOnARemovedBindingThatStillHasLinks() {
        service.createAndBind(create());
        audits.clear();

        assertTrue(service.remove(AGENT).removed());
        assertEquals(1, audits.size(), "没有关联时只写删除同步那一条，不多写解除审计");
        assertEquals("0", payloadOf(audits.getFirst()).get("revokedLinks"));
        audits.clear();
        assertTrue(service.remove(AGENT).removed());
        assertTrue(audits.isEmpty(), "重复调用不再写审计");

        // 绑定已经是已删除状态（例如在关联功能上线之前删的）、却还有启用中的关联：重复调用补做一次解除
        String oldAvatar = f.agent("老分身", "shihao", true, "说明");
        f.bound(oldAvatar, "agt_old", NOW);
        long leftover = f.linkService().link(oldAvatar, new ImAgentLinkRequest("peer-1", "本地助手", "LOCAL", ENDPOINT, PEER_TOKEN, null),
                "tester").linkId();
        f.bindings.markRemoved(f.bindings.findByImAgentId("agt_old").getId(), NOW);
        audits.clear();

        assertTrue(service.remove("agt_old").removed());
        assertEquals(STATUS_REVOKED, links.findById(leftover).getStatus());
        assertEquals(List.of(ACTION_REVOKE), actions());

        audits.clear();
        assertTrue(service.remove("agt_old").removed());
        assertTrue(audits.isEmpty(), "没有启用中的了，什么都不写");
    }

    // ================= 页面接口 =================

    @Test
    void agentLinksAreForTheOwnerOrAgentManageAndTheManagementListOnlyHasActiveLinks() {
        String mine = f.agent("周报助手", "shihao", true, "说明");
        String theirs = f.agent("巡检助手", "wangwu", true, "说明");
        f.bound(mine, AGENT, NOW);
        f.bound(theirs, "agt_wangwu", NOW);
        long first = service.link(AGENT, link("peer-1", null)).linkId();
        f.clock.advance(Duration.ofMinutes(1));
        long second = service.link(AGENT, link("peer-2", null)).linkId();
        long foreign = service.link("agt_wangwu", link("peer-1", null)).linkId();
        service.revokeLink(AGENT, second);

        // 归属人能看（含已解除的）；别人不行；持 agent:manage 的能看。与按数字员工访问的其余接口一致
        assertEquals(List.of(second, first), service.agentLinks(mine, "shihao").stream().map(ImAgentLinkView::linkId).toList());
        assertThrows(AccessDeniedException.class, () -> service.agentLinks(mine, "wangwu"));
        assertEquals(2, service.agentLinks(mine, "admin").size(), "admin 持 agent:manage");
        assertEquals(List.of(foreign), service.agentLinks(theirs, "wangwu").stream().map(ImAgentLinkView::linkId).toList());
        assertTrue(reason(() -> service.agentLinks("no-such-agent", "shihao")).startsWith("数字员工不存在"));

        // 接入管理页的清单：只列启用中的，跨分身，新的在前
        assertEquals(List.of(foreign, first), service.activeLinks().stream().map(ImAgentLinkView::linkId).toList());
    }

    @Test
    void revokeLinkByAdminNeedsTheLinkToBelongToTheAgentAndRecordsTheOperator() {
        String mine = service.createAndBind(create()).workhubAgentId();
        String other = f.agent("巡检助手", "wangwu", true, "说明");
        long linkId = service.link(AGENT, link("peer-1", null)).linkId();
        audits.clear();

        assertEquals("关联不存在：" + linkId, notFound(() -> service.revokeLinkByAdmin(other, linkId, "admin")), "不是这个员工的关联");
        assertEquals("关联不存在：999999", notFound(() -> service.revokeLinkByAdmin(mine, 999999L, "admin")));
        assertTrue(audits.isEmpty());
        assertEquals(STATUS_ACTIVE, links.findById(linkId).getStatus());

        assertEquals(new ImLinkRemovedResponse(linkId, true), service.revokeLinkByAdmin(mine, linkId, "admin"));
        assertEquals(STATUS_REVOKED, links.findById(linkId).getStatus());
        assertEquals(new ImLinkRemovedResponse(linkId, false), service.revokeLinkByAdmin(mine, linkId, "admin"), "幂等");
        assertEquals(List.of(ACTION_REVOKE), actions());
        assertEquals("在 Agent 接入管理页解除", payloadOf(audits.getFirst()).get("reason"));
        // 操作人是登录的用户，不是系统主体
        ArgumentCaptor<String> actors = ArgumentCaptor.forClass(String.class);
        verify(f.agents).insertAudit(anyString(), eq("AGENT"), eq(mine), eq(ACTION_REVOKE), actors.capture(), anyString(), any());
        assertEquals("admin", actors.getValue());
        assertEquals("操作人不能为空", reason(() -> service.revokeLinkByAdmin(mine, linkId, " ")));
        assertEquals("数字员工编号不能为空", reason(() -> service.revokeLinkByAdmin(" ", linkId, "admin")));
    }

    // ================= 工具 =================

    /** 对方是本地的助手，类型故意写成小写。 */
    private static ImLinkRequest link(String peerAgentId, ImOwner owner) {
        return new ImLinkRequest(peerAgentId, "本地助手", "local", ENDPOINT, PEER_TOKEN, owner);
    }

    private static ImLinkRequest with(String peerAgentId, String name, String type, String endpoint, String token, ImOwner owner) {
        return new ImLinkRequest(peerAgentId, name, type, endpoint, token, owner);
    }

    /** 单纯创建的请求：平台 Agent 是 AGENT（假平台的 /me 认它），归属人 shihao，不带 mode 和 link。 */
    private ImAgentCreateRequest create() {
        return withMode(null, null);
    }

    /** 「创建并关联」的请求：mode 不分大小写，写成小写。 */
    private ImAgentCreateRequest createAndLink(ImLinkRequest link) {
        return withMode("create_and_link", link);
    }

    private ImAgentCreateRequest withMode(String mode, ImLinkRequest link) {
        return new ImAgentCreateRequest(AGENT, "石浩分身", null, new ImOwner("shihao", "石浩", null),
                new ImAccess(platform.base, TOKEN), mode, link);
    }

    /** 换一个平台 Agent 编号（让假平台的 /me 认它）。 */
    private ImAgentCreateRequest as(String imAgentId, ImAgentCreateRequest request) {
        platform.me(imAgentId, "分身");
        return new ImAgentCreateRequest(imAgentId, request.agentName(), request.runMode(), request.owner(), request.access(),
                request.mode(), request.link());
    }

    /** 审计里记下的动作，按先后。 */
    private List<String> actions() {
        return audits.stream().map(audit -> audit.substring(0, audit.indexOf(' '))).toList();
    }

    /** 审计里记下的 payload（动作之后的那段 JSON），值都按字符串取。 */
    private static Map<String, String> payloadOf(String audit) {
        JsonNode node = JSON.readTree(audit.substring(audit.indexOf(' ') + 1));
        Map<String, String> payload = new LinkedHashMap<>();
        for (String field : node.propertyNames()) payload.put(field, node.get(field).asText());
        return payload;
    }

    private static Code code(Executable call) {
        return assertThrows(BindingException.class, call).code();
    }

    /** 这一句必须是 AGENT_NOT_FOUND，返回它的文案。 */
    private static String notFound(Executable call) {
        BindingException failure = assertThrows(BindingException.class, call);
        assertEquals(Code.AGENT_NOT_FOUND, failure.code(), failure.getMessage());
        return failure.getMessage();
    }

    private static String reason(Executable call) {
        return assertThrows(IllegalArgumentException.class, call).getMessage();
    }
}
