package cn.aslight.workhub.service.im;

import cn.aslight.workhub.dao.im.AgentIntegrationLinkMapper;
import cn.aslight.workhub.model.im.AgentIntegrationLinkEntity;
import cn.aslight.workhub.model.im.ImAgentLinkRequest;
import cn.aslight.workhub.model.im.ImAgentLinkResult;
import cn.aslight.workhub.model.im.ImAgentLinkView;
import cn.aslight.workhub.model.im.ImOwner;
import cn.aslight.workhub.service.im.ImBindingService.BindingException;
import cn.aslight.workhub.service.im.ImBindingService.BindingException.Code;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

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
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * REQ-f28567e3 T-23a：关联服务。装配见 {@link ImServiceFixture}：关联表用真实迁移建在 H2（MODE=MySQL）上，
 * 账号是真实的 UserMapper 和账号对应服务，数字员工表和审计是替身（背后一个内存表、一个列表）。
 * 核对 Design 3.12 的每条约定：两把凭据都不以明文落库、不出现在清单和审计里；幂等与重新启用；认凭据；更新与重发；解除；清单；
 * 以及事务的边界（create、revokeByAgent 跟着调用方的事务走）。
 */
class AgentIntegrationLinkServiceTest {
    private static final String TOKEN = ImServiceFixture.TOKEN;
    private static final String TOKEN2 = ImServiceFixture.TOKEN2;
    private static final String ACTOR = ImBindingService.INTEGRATION_ACTOR;
    private static final String ENDPOINT = "http://10.10.8.21:18080/agent/peer";
    private static final ObjectMapper JSON = ImServiceFixture.JSON;
    private static final LocalDateTime NOW = ImServiceFixture.NOW;
    /** 关联凭据的样子：whp_ 加 32 个字节的 Base64URL（不带填充）。 */
    private static final String CREDENTIAL = "whp_[A-Za-z0-9_-]{43}";

    private ImServiceFixture f;
    private ImServiceTestDatabase db;
    private AgentIntegrationLinkService service;
    private AgentIntegrationLinkMapper links;
    private List<String> audits;

    @BeforeEach
    void setUp() {
        f = ImServiceFixture.start();
        db = f.db;
        service = f.linkService();
        links = f.links;
        audits = f.audits;
    }

    @AfterEach
    void tearDown() throws Exception {
        f.close();
    }

    // ================= 建立 =================

    @Test
    void createStoresOnlyThePeerTokenCipherAndTheCredentialDigestAndReturnsTheCredentialOnce() {
        String agentId = agent("石满分身", "shihao", true);

        ImAgentLinkResult result = service.link(agentId, request("peer-local-1", null), ACTOR);

        assertTrue(result.linkId() > 0);
        assertTrue(result.credential().matches(CREDENTIAL), "关联凭据共 47 个字符：" + result.credential());
        assertEquals(AgentIntegrationLinkService.CREDENTIAL_LENGTH, result.credential().length());
        assertFalse(result.toString().contains(result.credential()), "toString 不带凭据");

        AgentIntegrationLinkEntity row = links.findById(result.linkId());
        assertEquals(agentId, row.getAgentId());
        assertEquals("LOCAL", row.getPeerType(), "类型不分大小写，存大写");
        assertEquals("peer-local-1", row.getPeerAgentId());
        assertEquals("本地助手", row.getPeerAgentName());
        assertEquals(ENDPOINT, row.getPeerEndpoint());
        assertEquals("shihao", row.getPeerUsername(), "没传背后的人时取分身的归属人");
        assertEquals(STATUS_ACTIVE, row.getStatus());
        assertEquals(ACTOR, row.getCreatedBy());
        assertEquals(NOW, row.getCreatedAt());
        assertEquals(0L, row.getVersion());
        // 对方给的凭据：库里是密文，能解回原值
        assertTrue(row.getPeerTokenEncrypted().startsWith("mcp:v1:"), "库里是密文");
        assertFalse(row.getPeerTokenEncrypted().contains(TOKEN));
        assertEquals(TOKEN, f.crypto.decrypt(row.getPeerTokenEncrypted()));
        // WorkHub 发出的关联凭据：库里只有整个凭据的 SHA-256（小写十六进制），不是明文
        assertTrue(row.getCredentialHash().matches("[0-9a-f]{64}"), row.getCredentialHash());
        assertFalse(row.getCredentialHash().contains(result.credential()));
        assertEquals(AgentIntegrationLinkService.digest(result.credential()), row.getCredentialHash());

        assertEquals(result.linkId(), service.authenticate(result.credential()).getId(), "凭据认得出这条关联");
        assertEquals(1, db.count("pm_agent_integration_link"));
        assertEquals(1, audits.size());
    }

    @Test
    void createResolvesTheOwnerByTheSameThreeRulesAsCreatingAnAgent() {
        String agentId = agent("石满分身", "shihao", true);

        // 传邮箱：按邮箱对到 shihao
        long byEmail = service.link(agentId, request("peer-1", new ImOwner("plat-u-1", "石浩", "shihao@example.com")), ACTOR).linkId();
        assertEquals("shihao", links.findById(byEmail).getPeerUsername());
        // 传账号名：按账号名对到 wangwu。传了就以传的为准，不是分身的归属人
        long byName = service.link(agentId, request("peer-2", new ImOwner("wangwu", "王五", null)), ACTOR).linkId();
        assertEquals("wangwu", links.findById(byName).getPeerUsername());
        // 邮箱忽略大小写
        long byUpperEmail = service.link(agentId, request("peer-3", new ImOwner("plat-u-2", "石浩", "ShiHao@Example.com")), ACTOR).linkId();
        assertEquals("shihao", links.findById(byUpperEmail).getPeerUsername());

        assertEquals(3, db.count("pm_agent_integration_link"));
        assertEquals(3, audits.size());
    }

    @Test
    void createRejectsAPeerNobodyHasAUsableAccountForAndWritesNothing() {
        String agentId = agent("石满分身", "shihao", true);

        assertEquals(Code.OWNER_NOT_FOUND, code(() -> service.link(agentId, request("peer-1",
                new ImOwner("stranger", "陌生人", "nobody@example.com")), ACTOR)));
        assertEquals(Code.OWNER_NOT_FOUND, code(() -> service.link(agentId, request("peer-1",
                new ImOwner("lisi", "李四", null)), ACTOR)), "账号停用也算没有");

        assertEquals(0, db.count("pm_agent_integration_link"), "认不出背后的人时不写库");
        assertTrue(audits.isEmpty());
    }

    @Test
    void createRequiresAnExistingAgentAndNeedsNoAgentViewForThePeer() {
        assertEquals(Code.AGENT_NOT_FOUND, code(() -> service.link("no-such-agent", request("peer-1", null), ACTOR)));
        assertEquals("agentId 不能为空", reason(() -> service.link(" ", request("peer-1", null), ACTOR)));

        // 分身的归属人账号停用：没传背后的人时对不上；传了就用传的
        String orphan = agent("停用账号的分身", "lisi", true);
        assertEquals(Code.OWNER_NOT_FOUND, code(() -> service.link(orphan, request("peer-1", null), ACTOR)));
        long explicit = service.link(orphan, request("peer-1", new ImOwner("wangwu", "王五", null)), ACTOR).linkId();
        assertEquals("wangwu", links.findById(explicit).getPeerUsername());

        // 背后的人不要求 agent:view（noview 没有）：轮次以分身归属人的权限封顶
        String shared = agent("公共分身", "shihao", true);
        long weak = service.link(shared, request("peer-2", new ImOwner("noview", "无权", null)), ACTOR).linkId();
        assertEquals("noview", links.findById(weak).getPeerUsername());

        assertEquals(2, db.count("pm_agent_integration_link"));
    }

    @Test
    void invalidRequestsAreRejectedBeforeAnythingIsWritten() {
        String agentId = agent("石满分身", "shihao", true);

        assertEquals("请求体不能为空", reason(() -> service.link(agentId, null, ACTOR)));
        assertEquals("对方 Agent 编号不能为空", reason(() -> service.link(agentId, request(" ", null), ACTOR)));
        assertEquals("对方 Agent 编号不能超过 64 个字符", reason(() -> service.link(agentId, request("x".repeat(65), null), ACTOR)));
        assertEquals("对方 Agent 名称不能为空", reason(() -> service.link(agentId, with(null, "LOCAL", ENDPOINT, TOKEN, null), ACTOR)));
        assertEquals("对方 Agent 名称不能超过 128 个字符",
                reason(() -> service.link(agentId, with("名".repeat(129), "LOCAL", ENDPOINT, TOKEN, null), ACTOR)));
        assertEquals("对方 Agent 类型不能为空", reason(() -> service.link(agentId, with("本地助手", " ", ENDPOINT, TOKEN, null), ACTOR)));
        assertEquals("对方 Agent 类型只能是 LOCAL、PLATFORM 或 EXTERNAL",
                reason(() -> service.link(agentId, with("本地助手", "REMOTE", ENDPOINT, TOKEN, null), ACTOR)));
        assertEquals("对方 Agent 的地址不能为空", reason(() -> service.link(agentId, with("本地助手", "LOCAL", null, TOKEN, null), ACTOR)));
        assertEquals("对方 Agent 的地址必须以 http:// 或 https:// 开头",
                reason(() -> service.link(agentId, with("本地助手", "LOCAL", "10.10.8.21:18080", TOKEN, null), ACTOR)));
        assertEquals("对方 Agent 的地址必须以 http:// 或 https:// 开头",
                reason(() -> service.link(agentId, with("本地助手", "LOCAL", "ftp://10.10.8.21/peer", TOKEN, null), ACTOR)));
        assertEquals("对方 Agent 的地址不能超过 255 个字符",
                reason(() -> service.link(agentId, with("本地助手", "LOCAL", "http://10.10.8.21/" + "x".repeat(300), TOKEN, null), ACTOR)));
        assertEquals("对方 Agent 给的凭据不能为空", reason(() -> service.link(agentId, with("本地助手", "LOCAL", ENDPOINT, "  ", null), ACTOR)));
        assertEquals("对方 Agent 给的凭据不能超过 512 个字符",
                reason(() -> service.link(agentId, with("本地助手", "LOCAL", ENDPOINT, "x".repeat(513), null), ACTOR)));
        assertEquals("对方 Agent 给的凭据含有空白或非 ASCII 字符",
                reason(() -> service.link(agentId, with("本地助手", "LOCAL", ENDPOINT, "abc def", null), ACTOR)));
        assertEquals("对方 Agent 给的凭据含有空白或非 ASCII 字符",
                reason(() -> service.link(agentId, with("本地助手", "LOCAL", ENDPOINT, "abc\ndef", null), ACTOR)));
        assertEquals("对方 Agent 给的凭据含有空白或非 ASCII 字符",
                reason(() -> service.link(agentId, with("本地助手", "LOCAL", ENDPOINT, "密钥", null), ACTOR)), "非 ASCII");
        assertEquals("操作人不能为空", reason(() -> service.link(agentId, request("peer-1", null), " ")));

        assertEquals(0, db.count("pm_agent_integration_link"), "参数不合法时库里没有写入");
        assertTrue(audits.isEmpty());
    }

    // ================= 幂等、重新启用 =================

    @Test
    void createIsIdempotentWhileTheLinkIsActive() {
        String agentId = agent("石满分身", "shihao", true);
        ImAgentLinkResult first = service.link(agentId, request("peer-local-1", null), ACTOR);
        AgentIntegrationLinkEntity created = links.findById(first.linkId());

        // 同一个对方 Agent 再建一次，哪怕地址、凭据、名字、背后的人都换了：返回同一条，不重发凭据，库里的不变
        ImAgentLinkResult second = service.link(agentId, new ImAgentLinkRequest("peer-local-1", "改过的名字", "LOCAL", ENDPOINT + "/v2",
                TOKEN2, new ImOwner("wangwu", "王五", null)), ACTOR);

        assertEquals(first.linkId(), second.linkId());
        assertNull(second.credential(), "幂等返回时不重发凭据");
        AgentIntegrationLinkEntity row = links.findById(first.linkId());
        assertEquals("本地助手", row.getPeerAgentName());
        assertEquals(created.getPeerEndpoint(), row.getPeerEndpoint());
        assertEquals(created.getPeerTokenEncrypted(), row.getPeerTokenEncrypted());
        assertEquals(created.getCredentialHash(), row.getCredentialHash());
        assertEquals("shihao", row.getPeerUsername());
        assertEquals(0L, row.getVersion());
        assertEquals(1, db.count("pm_agent_integration_link"), "表里还是一行");
        assertEquals(first.linkId(), service.authenticate(first.credential()).getId(), "第一次的凭据仍然有效");
        assertEquals(1, audits.size(), "不重复写审计");

        // 加锁读也拿得到这一行（并发下插入撞唯一键之后靠它重读）
        assertEquals(first.linkId(), links.lockByAgentAndPeer(agentId, "LOCAL", "peer-local-1").getId());
        assertNull(links.lockByAgentAndPeer(agentId, "LOCAL", "nobody"));
    }

    @Test
    void createTreatsALinkThatAParallelRequestJustCreatedAsTheIdempotentCase() {
        String agentId = agent("石满分身", "shihao", true);
        long existing = service.link(agentId, request("peer-1", null), ACTOR).linkId();
        int auditCount = audits.size();
        // 让「有没有这一条」的检查像事务里过期的快照一样看不到它：插入会撞唯一键
        AgentIntegrationLinkService stale = new AgentIntegrationLinkService(staleReads(), f.agents, f.users, f.identities, f.crypto,
                db.transactions, JSON, f.clock);

        ImAgentLinkResult result = stale.create(agentId, request("peer-1", null), ACTOR);

        assertEquals(existing, result.linkId(), "按幂等返回先建好的那一条");
        assertNull(result.credential(), "凭据只由先建好的那个请求带回");
        assertEquals(1, db.count("pm_agent_integration_link"));
        assertEquals(auditCount, audits.size(), "没有新建，也不写审计");
    }

    @Test
    void createReactivatesARevokedLinkOnTheSameRowWithANewCredential() {
        String agentId = agent("石满分身", "shihao", true);
        ImAgentLinkResult first = service.link(agentId, request("peer-local-1", null), ACTOR);
        assertTrue(service.revoke(first.linkId(), "先解除", ACTOR));
        String revokedHash = links.findById(first.linkId()).getCredentialHash();
        f.clock.advance(Duration.ofMinutes(5));

        ImAgentLinkResult again = service.link(agentId, new ImAgentLinkRequest("peer-local-1", "新名字", "local", ENDPOINT + "/v2", TOKEN2,
                new ImOwner("wangwu", "王五", null)), ACTOR);

        assertEquals(first.linkId(), again.linkId(), "还是同一行");
        assertNotNull(again.credential(), "拿到新凭据");
        assertNotEquals(first.credential(), again.credential());
        AgentIntegrationLinkEntity row = links.findById(again.linkId());
        assertEquals(STATUS_ACTIVE, row.getStatus());
        assertEquals("新名字", row.getPeerAgentName());
        assertEquals(ENDPOINT + "/v2", row.getPeerEndpoint());
        assertEquals("wangwu", row.getPeerUsername(), "背后的人换成了这次传的");
        assertEquals(TOKEN2, f.crypto.decrypt(row.getPeerTokenEncrypted()), "对方给的凭据也换成了这次的");
        assertEquals(AgentIntegrationLinkService.digest(again.credential()), row.getCredentialHash());
        assertNotEquals(revokedHash, row.getCredentialHash());
        assertEquals(ACTOR, row.getCreatedBy(), "建立时的记录保留");
        assertEquals(NOW, row.getCreatedAt(), "建立时间不变");
        assertEquals(NOW.plusMinutes(5), row.getUpdatedAt());
        assertEquals(2L, row.getVersion(), "解除一次、重新启用一次");
        assertEquals(1, db.count("pm_agent_integration_link"));

        // 旧凭据认不出，新凭据认得出
        assertNull(service.authenticate(first.credential()));
        assertEquals(again.linkId(), service.authenticate(again.credential()).getId());
        assertEquals(List.of(ACTION_CREATE, ACTION_REVOKE, ACTION_REENABLE), actions());
        f.assertNoLeak(TOKEN, TOKEN2, first.credential(), again.credential());
    }

    // ================= 认凭据 =================

    @Test
    void authenticateAcceptsOnlyTheCurrentCredentialOfAnActiveLink() {
        assertNull(service.authenticate(null));
        assertNull(service.authenticate(" "));
        assertNull(service.authenticate("whp_" + "A".repeat(43)), "还没有任何关联");

        String agentId = agent("石满分身", "shihao", true);
        String credential = service.link(agentId, request("peer-1", null), ACTOR).credential();
        AgentIntegrationLinkEntity link = service.authenticate(credential);
        assertEquals("peer-1", link.getPeerAgentId());
        assertEquals("shihao", link.getPeerUsername(), "对方 Agent 以这条关联背后的人的身份行事");

        // 错的：差一个字符、大小写不同、缺前缀、多一个字符、带了 Bearer
        String flipped = credential.substring(0, credential.length() - 1) + (credential.endsWith("A") ? "B" : "A");
        assertNull(service.authenticate(flipped));
        assertNull(service.authenticate(credential.toUpperCase(Locale.ROOT)));
        assertNull(service.authenticate(credential.substring(AgentIntegrationLinkService.CREDENTIAL_PREFIX.length())));
        assertNull(service.authenticate(credential + "A"));
        assertNull(service.authenticate("Bearer " + credential), "传的是凭据本身");

        // 重发之后旧的认不出；解除之后新的也认不出
        String rotated = service.update(link.getId(), null, null, true, ACTOR).credential();
        assertNull(service.authenticate(credential));
        assertEquals(link.getId(), service.authenticate(rotated).getId());
        assertTrue(service.revoke(link.getId(), "不再往来", ACTOR));
        assertNull(service.authenticate(rotated));
    }

    // ================= 更新与重发 =================

    @Test
    void updateChangesTheEndpointOrThePeerTokenAndRotationInvalidatesTheOldCredential() {
        String agentId = agent("石满分身", "shihao", true);
        ImAgentLinkResult created = service.link(agentId, request("peer-1", null), ACTOR);
        long linkId = created.linkId();
        AgentIntegrationLinkEntity original = links.findById(linkId);

        // 只改地址：对方给的凭据的密文原样不动，不重发凭据
        f.clock.advance(Duration.ofMinutes(1));
        assertNull(service.update(linkId, ENDPOINT + "/v2", null, false, ACTOR).credential());
        AgentIntegrationLinkEntity moved = links.findById(linkId);
        assertEquals(ENDPOINT + "/v2", moved.getPeerEndpoint());
        assertEquals(original.getPeerTokenEncrypted(), moved.getPeerTokenEncrypted(), "没传就保持原值");
        assertEquals(TOKEN, f.crypto.decrypt(moved.getPeerTokenEncrypted()));
        assertEquals(original.getCredentialHash(), moved.getCredentialHash());
        assertEquals(NOW.plusMinutes(1), moved.getUpdatedAt());
        assertEquals(STATUS_ACTIVE, moved.getStatus());

        // 只改对方给的凭据（空白同样表示保持原值）：地址不变，密文换了，库里不是明文
        f.clock.advance(Duration.ofMinutes(1));
        assertNull(service.update(linkId, "  ", TOKEN2, false, ACTOR).credential());
        AgentIntegrationLinkEntity rekeyed = links.findById(linkId);
        assertEquals(ENDPOINT + "/v2", rekeyed.getPeerEndpoint());
        assertNotEquals(original.getPeerTokenEncrypted(), rekeyed.getPeerTokenEncrypted());
        assertEquals(TOKEN2, f.crypto.decrypt(rekeyed.getPeerTokenEncrypted()));
        assertFalse(rekeyed.getPeerTokenEncrypted().contains(TOKEN2));
        assertEquals(original.getCredentialHash(), rekeyed.getCredentialHash(), "没重发就不换凭据");
        assertEquals(linkId, service.authenticate(created.credential()).getId());

        // 重发凭据：拿到新凭据，旧的立即作废；地址和对方给的凭据不变
        String rotated = service.update(linkId, null, null, true, ACTOR).credential();
        assertTrue(rotated.matches(CREDENTIAL));
        assertNotEquals(created.credential(), rotated);
        assertNull(service.authenticate(created.credential()), "旧凭据失效");
        assertEquals(linkId, service.authenticate(rotated).getId());
        AgentIntegrationLinkEntity after = links.findById(linkId);
        assertEquals(ENDPOINT + "/v2", after.getPeerEndpoint());
        assertEquals(rekeyed.getPeerTokenEncrypted(), after.getPeerTokenEncrypted());
        assertEquals(AgentIntegrationLinkService.digest(rotated), after.getCredentialHash());
        assertEquals(1, db.count("pm_agent_integration_link"));

        // 同一次调用里既改地址又重发：两件事各记一条审计
        String rotatedAgain = service.update(linkId, ENDPOINT + "/v3", null, true, ACTOR).credential();
        assertEquals(ENDPOINT + "/v3", links.findById(linkId).getPeerEndpoint());
        assertNull(service.authenticate(rotated));
        assertEquals(linkId, service.authenticate(rotatedAgain).getId());

        assertEquals(List.of(ACTION_CREATE, ACTION_UPDATE, ACTION_UPDATE, ACTION_ROTATE, ACTION_UPDATE, ACTION_ROTATE), actions());
        f.assertNoLeak(TOKEN, TOKEN2, created.credential(), rotated, rotatedAgain);
    }

    @Test
    void updateValidatesItsInputAndRefusesLinksThatAreMissingOrRevoked() {
        String agentId = agent("石满分身", "shihao", true);
        long linkId = service.link(agentId, request("peer-1", null), ACTOR).linkId();
        audits.clear();

        assertEquals("endpoint 与 token 至少要提供一个", reason(() -> service.update(linkId, null, "  ", false, ACTOR)));
        assertEquals("对方 Agent 的地址必须以 http:// 或 https:// 开头",
                reason(() -> service.update(linkId, "ftp://10.10.8.21", null, false, ACTOR)));
        assertEquals("对方 Agent 的地址不能超过 255 个字符",
                reason(() -> service.update(linkId, "http://10.10.8.21/" + "x".repeat(300), null, true, ACTOR)));
        assertEquals("对方 Agent 给的凭据含有空白或非 ASCII 字符",
                reason(() -> service.update(linkId, null, "abc def", false, ACTOR)));
        assertEquals("对方 Agent 给的凭据不能超过 512 个字符",
                reason(() -> service.update(linkId, null, "x".repeat(513), false, ACTOR)));
        assertEquals("操作人不能为空", reason(() -> service.update(linkId, ENDPOINT, null, false, " ")));
        assertEquals(0L, links.findById(linkId).getVersion(), "参数不合法时什么都没改");
        assertTrue(audits.isEmpty());

        // 从来没有这条关联
        assertEquals(Code.AGENT_NOT_FOUND, code(() -> service.update(999999L, ENDPOINT, null, false, ACTOR)));
        assertEquals(Code.AGENT_NOT_FOUND, code(() -> service.update(999999L, null, null, true, ACTOR)));
        assertEquals(Code.AGENT_NOT_FOUND, code(() -> service.requireActive(999999L)));

        // 已解除的关联不能更新，也不能重发凭据
        service.revoke(linkId, "不再往来", ACTOR);
        AgentIntegrationLinkEntity revoked = links.findById(linkId);
        assertEquals(Code.AGENT_NOT_FOUND, code(() -> service.update(linkId, ENDPOINT, null, false, ACTOR)));
        assertEquals(Code.AGENT_NOT_FOUND, code(() -> service.update(linkId, null, TOKEN2, false, ACTOR)));
        assertEquals(Code.AGENT_NOT_FOUND, code(() -> service.update(linkId, null, null, true, ACTOR)));
        assertEquals(Code.AGENT_NOT_FOUND, code(() -> service.requireActive(linkId)));
        AgentIntegrationLinkEntity unchanged = links.findById(linkId);
        assertEquals(revoked.getPeerEndpoint(), unchanged.getPeerEndpoint());
        assertEquals(revoked.getPeerTokenEncrypted(), unchanged.getPeerTokenEncrypted());
        assertEquals(revoked.getCredentialHash(), unchanged.getCredentialHash(), "摘要没有被换掉");
        assertEquals(revoked.getVersion(), unchanged.getVersion());
        assertEquals(1, audits.size(), "只有解除那一条");
    }

    // ================= 解除 =================

    @Test
    void revokeIsIdempotentAndKeepsTheRowForHistory() {
        String agentId = agent("石满分身", "shihao", true);
        ImAgentLinkResult created = service.link(agentId, request("peer-1", null), ACTOR);
        long linkId = created.linkId();
        AgentIntegrationLinkEntity active = links.findById(linkId);

        assertTrue(service.revoke(linkId, "不再往来", ACTOR));

        AgentIntegrationLinkEntity revoked = links.findById(linkId);
        assertEquals(STATUS_REVOKED, revoked.getStatus());
        assertEquals(active.getCredentialHash(), revoked.getCredentialHash(), "摘要保留：认凭据只看启用中的，不会撞唯一键");
        assertEquals(active.getPeerTokenEncrypted(), revoked.getPeerTokenEncrypted());
        assertEquals(NOW, revoked.getUpdatedAt());
        assertEquals(1L, revoked.getVersion());
        assertEquals(List.of(ACTION_CREATE, ACTION_REVOKE), actions());
        assertEquals("不再往来", payloadOf(audits.get(1)).get("reason"));
        assertNull(service.authenticate(created.credential()));

        // 幂等：再解除不报错、不再写审计；从来没有的也一样
        assertFalse(service.revoke(linkId, "又一次", ACTOR));
        assertFalse(service.revoke(999999L, null, ACTOR));
        assertEquals(1L, links.findById(linkId).getVersion());
        assertEquals(2, audits.size());
        assertEquals("操作人不能为空", reason(() -> service.revoke(linkId, null, " ")));

        // 清单里还看得到它（标明已解除），启用中的清单里没有；行保留给重新关联
        assertEquals(List.of(STATUS_REVOKED), service.listByAgent(agentId).stream().map(ImAgentLinkView::status).toList());
        assertTrue(service.listActive().isEmpty());
        assertEquals(1, db.count("pm_agent_integration_link"));
    }

    @Test
    void revokeByAgentOnlyRevokesTheActiveLinksOfThatAgentAndJoinsTheCallersTransaction() {
        String mine = agent("石满分身", "shihao", true);
        String other = agent("别的分身", "wangwu", true);
        long first = service.link(mine, request("peer-1", null), ACTOR).linkId();
        long alreadyRevoked = service.link(mine, request("peer-2", null), ACTOR).linkId();
        service.revoke(alreadyRevoked, null, ACTOR);
        long second = service.link(mine, request("peer-3", null), ACTOR).linkId();
        long foreign = service.link(other, request("peer-1", null), ACTOR).linkId();
        audits.clear();

        assertEquals(2, service.revokeByAgent(mine, "分身已删除", ACTOR), "只算这个分身启用中的两条");

        assertEquals(STATUS_REVOKED, links.findById(first).getStatus());
        assertEquals(STATUS_REVOKED, links.findById(second).getStatus());
        assertEquals(STATUS_ACTIVE, links.findById(foreign).getStatus(), "别的分身的关联不动");
        AgentIntegrationLinkEntity untouched = links.findById(alreadyRevoked);
        assertEquals(STATUS_REVOKED, untouched.getStatus());
        assertEquals(1L, untouched.getVersion(), "已经解除过的不重复生效");
        // 审计按条写，各带原因
        assertEquals(Set.of(String.valueOf(first), String.valueOf(second)),
                audits.stream().map(audit -> payloadOf(audit).get("linkId")).collect(java.util.stream.Collectors.toSet()));
        audits.forEach(audit -> assertEquals("分身已删除", payloadOf(audit).get("reason"), audit));

        // 再来一次：没有启用中的了，不写审计；没有关联的分身也一样
        assertEquals(0, service.revokeByAgent(mine, "分身已删除", ACTOR));
        assertEquals(0, service.revokeByAgent("no-such-agent", null, ACTOR));
        assertEquals(2, audits.size());
        assertEquals("agentId 不能为空", reason(() -> service.revokeByAgent(" ", null, ACTOR)));
        assertEquals("操作人不能为空", reason(() -> service.revokeByAgent(other, null, " ")));

        // 自己不开事务：调用方回滚时，解除和审计一起回滚
        auditsToTheDatabase();
        new TransactionTemplate(db.transactions).executeWithoutResult(status -> {
            service.revokeByAgent(other, "回滚", ACTOR);
            assertEquals(STATUS_REVOKED, links.findById(foreign).getStatus(), "和调用方在同一个事务里");
            assertEquals(1, db.count("pm_agent_audit"));
            status.setRollbackOnly();
        });
        assertEquals(STATUS_ACTIVE, links.findById(foreign).getStatus());
        assertEquals(0, db.count("pm_agent_audit"), "审计跟着回滚");
    }

    // ================= 清单 =================

    @Test
    void listsCarryNoCredentialsAndPutTheNewestFirst() {
        String mine = agent("石满分身", "shihao", true);
        String other = agent("别的分身", "wangwu", true);
        ImAgentLinkResult created = service.link(mine, request("peer-1", null), ACTOR);
        long first = created.linkId();
        String credential = created.credential();
        f.clock.advance(Duration.ofMinutes(1));
        long second = service.link(mine, new ImAgentLinkRequest("peer-2", "平台内助手", "Platform", ENDPOINT, TOKEN2, null), ACTOR).linkId();
        f.clock.advance(Duration.ofMinutes(1));
        long foreign = service.link(other, request("peer-1", null), ACTOR).linkId();
        service.revoke(second, null, ACTOR);

        List<ImAgentLinkView> byAgent = service.listByAgent(mine);
        assertEquals(List.of(second, first), byAgent.stream().map(ImAgentLinkView::linkId).toList(), "建立时间新的在前");
        assertEquals(new ImAgentLinkView(first, mine, "LOCAL", "peer-1", "本地助手", ENDPOINT, "shihao", STATUS_ACTIVE, ACTOR, NOW, NOW),
                byAgent.get(1));
        assertEquals("PLATFORM", byAgent.get(0).peerType(), "类型存大写");
        assertEquals(STATUS_REVOKED, byAgent.get(0).status(), "已解除的也列出来，状态标明");
        assertEquals(List.of(foreign, first), service.listActive().stream().map(ImAgentLinkView::linkId).toList(), "全部启用中的，新的在前");
        assertEquals(List.of(), service.listByAgent("no-such-agent"));
        assertEquals("agentId 不能为空", reason(() -> service.listByAgent(" ")));

        String views = JSON.writeValueAsString(byAgent) + JSON.writeValueAsString(service.listActive());
        for (String secret : List.of(TOKEN, TOKEN2, credential, "credentialHash", "peerTokenEncrypted")) {
            assertFalse(views.contains(secret), "清单里不能有凭据：" + secret);
        }
    }

    // ================= 审计、事务 =================

    @Test
    void everyActionWritesOneAuditOnTheAgentWithOnlyTheLinkIdentityInIt() {
        String agentId = agent("石满分身", "shihao", true);
        ImAgentLinkResult created = service.link(agentId, request("peer-1", null), ACTOR);
        long linkId = created.linkId();
        service.update(linkId, ENDPOINT + "/v2", null, false, ACTOR);
        String rotated = service.update(linkId, null, null, true, ACTOR).credential();
        service.revoke(linkId, "不再往来", ACTOR);
        service.link(agentId, request("peer-1", null), ACTOR);

        assertEquals(List.of(ACTION_CREATE, ACTION_UPDATE, ACTION_ROTATE, ACTION_REVOKE, ACTION_REENABLE), actions());

        // 对象类型、审计对象（分身编号）、操作人与绑定服务一致；动作名放得进 pm_agent_audit.action 的 32 个字符
        ArgumentCaptor<String> types = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> objects = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> actions = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> actors = ArgumentCaptor.forClass(String.class);
        verify(f.agents, times(5)).insertAudit(anyString(), types.capture(), objects.capture(), actions.capture(), actors.capture(),
                anyString(), any());
        types.getAllValues().forEach(type -> assertEquals("AGENT", type));
        objects.getAllValues().forEach(object -> assertEquals(agentId, object));
        actions.getAllValues().forEach(action -> assertTrue(action.length() <= 32, "动作名超过 32 个字符：" + action));
        actors.getAllValues().forEach(actor -> assertEquals(ACTOR, actor));

        // payload 只有这条关联的身份和背后的人（解除时多一个原因），没有两把凭据，也没有地址
        Map<String, String> first = payloadOf(audits.getFirst());
        assertEquals(Map.of("linkId", String.valueOf(linkId), "peerType", "LOCAL", "peerAgentId", "peer-1",
                "peerAgentName", "本地助手", "peerUsername", "shihao"), first);
        Set<String> allowed = Set.of("linkId", "peerType", "peerAgentId", "peerAgentName", "peerUsername", "reason");
        audits.forEach(audit -> {
            Map<String, String> payload = payloadOf(audit);
            assertTrue(allowed.containsAll(payload.keySet()), "payload 里只有这几样：" + audit);
            assertEquals(String.valueOf(linkId), payload.get("linkId"), audit);
        });
        assertNull(payloadOf(audits.get(1)).get("reason"), "只有解除带原因");
        assertEquals("不再往来", payloadOf(audits.get(3)).get("reason"));
        f.assertNoLeak(TOKEN, created.credential(), rotated);
        // 摘要也不进审计：现在这个和换掉的那个都不在
        String joined = String.join("\n", audits);
        assertFalse(joined.contains(links.findById(linkId).getCredentialHash()));
        assertFalse(joined.contains(AgentIntegrationLinkService.digest(rotated)));
        assertFalse(joined.contains(AgentIntegrationLinkService.digest(created.credential())));

        // 解除原因太长时截到 300 个字符，不从代理对中间切开
        long another = service.link(agentId, request("peer-2", null), ACTOR).linkId();
        assertTrue(service.revoke(another, "长".repeat(400), ACTOR));
        assertEquals(300, payloadOf(audits.getLast()).get("reason").length());
    }

    @Test
    void createJoinsTheCallersTransactionSoARollbackLeavesNeitherTheRowNorTheAudit() {
        String agentId = agent("石满分身", "shihao", true);
        auditsToTheDatabase();

        new TransactionTemplate(db.transactions).executeWithoutResult(status -> {
            service.create(agentId, request("peer-1", null), ACTOR);
            assertEquals(1, db.count("pm_agent_integration_link"), "写进去了，和调用方在同一个事务里");
            assertEquals(1, db.count("pm_agent_audit"), "审计也在同一个事务里写进去了");
            status.setRollbackOnly();
        });

        assertEquals(0, db.count("pm_agent_integration_link"));
        assertEquals(0, db.count("pm_agent_audit"), "审计和写入在同一个事务里，一起回滚");

        // link() 自己开事务，提交
        service.link(agentId, request("peer-1", null), ACTOR);
        assertEquals(1, db.count("pm_agent_integration_link"));
        assertEquals(1, db.count("pm_agent_audit"), "提交之后审计留在库里，动作名放得进 action 的 32 个字符");
    }

    // ================= 工具 =================

    private String agent(String name, String owner, boolean enabled) {
        return f.agent(name, owner, enabled, "说明");
    }

    /** 让审计真的写进库：表照 V20261104_014200 的建表语句，写入走同一个数据源，才看得出它和关联在不在同一个事务里。 */
    private void auditsToTheDatabase() {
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
            return 1;
        }).when(f.agents).insertAudit(any(), any(), any(), any(), any(), any(), any());
    }

    /** 对方是本地的助手，类型故意写成小写。 */
    private static ImAgentLinkRequest request(String peerAgentId, ImOwner owner) {
        return new ImAgentLinkRequest(peerAgentId, "本地助手", "local", ENDPOINT, TOKEN, owner);
    }

    private static ImAgentLinkRequest with(String name, String type, String endpoint, String token, ImOwner owner) {
        return new ImAgentLinkRequest("peer-1", name, type, endpoint, token, owner);
    }

    /** 一个「有没有这一条」永远看不到行的 Mapper，其余查询和写入都落在真实的表上。 */
    private AgentIntegrationLinkMapper staleReads() {
        return (AgentIntegrationLinkMapper) Proxy.newProxyInstance(AgentIntegrationLinkMapper.class.getClassLoader(),
                new Class<?>[]{AgentIntegrationLinkMapper.class}, (proxy, method, args) -> {
                    if (method.getName().equals("findByAgentAndPeer")) return null;
                    try {
                        return method.invoke(links, args);
                    } catch (InvocationTargetException failure) {
                        throw failure.getCause();
                    }
                });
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

    private static String reason(Executable call) {
        return assertThrows(IllegalArgumentException.class, call).getMessage();
    }
}
