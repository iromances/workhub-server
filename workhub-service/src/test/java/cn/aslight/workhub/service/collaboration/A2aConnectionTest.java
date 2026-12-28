package cn.aslight.workhub.service.collaboration;

import cn.aslight.workhub.model.collaboration.Collaboration.Subject;
import cn.aslight.workhub.service.collaboration.CollaborationRules.Rejected;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.net.ssl.SSLContext;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URI;
import java.net.http.HttpClient;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static cn.aslight.workhub.model.collaboration.A2a.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * 连接的生产化（REQ-79894896 T-09）：对外入口开关关闭时保持隔离试点的全部规则；打开后白名单内的对端可以登记，
 * 卡片的多个技能逐项记录，令牌可以来自配置；回执按技能与模式校验。
 */
class A2aConnectionTest extends A2aDelegationTestBase {
    static final String PILOT_SKILLS = "[{\"id\":\"check-evidence\",\"tags\":true}]";
    static final String TWO_SKILLS = "[{\"id\":\"task\",\"tags\":true},{\"id\":\"alert-summary\",\"tags\":true}]";
    private static final ObjectMapper JSON = new ObjectMapper();
    FakeA2aPeer peer;

    @BeforeEach
    void pilotPeer() throws Exception {
        peer = new FakeA2aPeer();
        peer.cardSkills = "check-evidence";
    }

    @AfterEach
    void stopPeer() { peer.close(); }

    /** 对外入口打开、委派打开的配置；allowedHosts 是出站目的地白名单。 */
    private static A2aProperties opened(String allowedHosts) { return new A2aProperties("", "", 20, 20, 1800, allowedHosts, true, true); }

    /** 对外入口关闭、委派打开的配置（隔离试点）。 */
    private static A2aProperties closed() { return new A2aProperties("", "", 20, 20, 1800, "", false, true); }

    private static String problem(String endpoint, String tenant, SSLContext tls, boolean open, A2aProperties properties) {
        return EvidenceProtocol.problem(java.net.URI.create(endpoint), tenant, tls, open, properties);
    }

    /** 一张 COMPLETED 的 Task，第一个成果的第一个 Part 是 parts。 */
    private static JsonNode task(String parts) {
        return JSON.readTree("{\"id\":\"t1\",\"contextId\":\"c1\",\"status\":{\"state\":\"TASK_STATE_COMPLETED\"},\"artifacts\":[{\"parts\":[" + parts + "]}]}");
    }

    @Test
    void switchOffKeepsTheLoopbackOnlyPilotRules() throws Exception {
        var properties = closed();
        assertNull(problem("http://127.0.0.1:18080", "", null, false, properties));
        assertNull(problem("https://127.0.0.1:18443", "tenant-a", SSLContext.getDefault(), false, properties));
        // 只有精确的回环地址：主机名、其余回环写法、低端口、带路径、非回环都不行；http 不能夹带租户或专用证书。
        for (String endpoint : List.of("http://localhost:18080", "http://127.0.0.1", "http://127.0.0.1:80", "http://127.0.0.1:18080/a2a",
                "http://10.20.30.4:18080", "http://[::1]:18080"))
            assertEquals("仅支持受信回环连接", problem(endpoint, "", null, false, properties), endpoint);
        assertEquals("仅支持受信回环连接", problem("http://127.0.0.1:18080", "tenant-a", null, false, properties));
        assertEquals("仅支持受信回环连接", problem("http://127.0.0.1:18080", "", SSLContext.getDefault(), false, properties));
        var admin = Subject.human(ADMIN);
        // 卡片必须恰好声明 check-evidence：多个技能或别的技能都被拒，并留下逐字段核验记录。
        peer.cardSkills = "check-evidence,alert-summary";
        var refused = assertThrows(Rejected.class, () -> registerPeer(peer, false));
        assertEquals("卡片与受信范围不符，请核对逐字段差异", refused.getMessage());
        assertEquals(1, a2a.count("select count(*) from pm_collab_peer_inspection where skill_ok=false"));
        String id = a2a.value("select id from pm_collab_peer");
        assertFalse(peers.peer(id).enabled());
        peer.cardSkills = "alert-summary";
        assertEquals("卡片与受信范围不符，请核对逐字段差异", assertThrows(Rejected.class,
                () -> peers.verify(admin, id, new PeerRegistry.Change(id(), 1L, team, ALIAS, false))).getMessage());
        assertEquals(2, a2a.count("select count(*) from pm_collab_peer_inspection where skill_ok=false"));
        // 对端改成试点技能后核验通过，技能清单写入连接表。
        peer.cardSkills = "check-evidence";
        var verified = peers.verify(admin, id, new PeerRegistry.Change(id(), 1L, team, ALIAS, false));
        assertEquals("VERIFIED", verified.status());
        assertEquals(PILOT_SKILLS, peers.peer(id).skillsJson());
        assertEquals(List.of("check-evidence"), EvidenceProtocol.skillIds(PILOT_SKILLS, json));
        assertEquals(List.of(), EvidenceProtocol.skillIds(null, json));
        clock.advance(1);
        peers.save(admin, id, new PeerRegistry.Change(id(), 2L, team, ALIAS, true, true));
        assertTrue(peers.peer(id).enabled());
        assertTrue(peers.peer(id).delegationEnabled());
        // 成果严格：check-evidence 始终是 {inputRef, missing}，引用须与发出去的输入一致。
        String good = "{\"inputRef\":\"demo-12345\",\"missing\":[\"B\"]}";
        assertEquals(good, EvidenceProtocol.artifact(json, DATA, "check-evidence", task("{\"data\":" + good + "}"), "demo-12345"));
        assertEquals(good, EvidenceProtocol.artifact(json, DATA, "check-evidence", task("{\"data\":" + good + "}"), null));
        // 保存的是对端成果的紧凑 JSON，键序随对端。
        assertEquals("{\"missing\":[],\"inputRef\":\"demo-12345\"}", EvidenceProtocol.artifact(json, DATA, "check-evidence",
                task("{\"data\":{\"missing\":[],\"inputRef\":\"demo-12345\"}}"), "demo-12345"));
        for (String part : List.of("{\"data\":{\"inputRef\":\"demo-12345\",\"missing\":[\"B\"],\"extra\":1}}",
                "{\"data\":{\"inputRef\":\"x-1\",\"missing\":[]}}", "{\"data\":" + good + ",\"kind\":\"file\"}", "{\"text\":\"done\"}"))
            assertEquals("成果结构无效", reason(() -> EvidenceProtocol.artifact(json, DATA, "check-evidence", task(part), null)), part);
        // 检查项不是大写下划线：沿用隔离试点的原因。
        assertEquals("非法检查项", reason(() -> EvidenceProtocol.artifact(json, DATA, "check-evidence",
                task("{\"data\":{\"inputRef\":\"demo-12345\",\"missing\":[\"lower\"]}}"), null)));
        assertEquals("成果结构无效", reason(() -> EvidenceProtocol.artifact(json, DATA, "check-evidence", JSON.readTree("{\"id\":\"t1\"}"), null)));
        assertEquals("成果引用不符", reason(() -> EvidenceProtocol.artifact(json, DATA, "check-evidence", task("{\"data\":" + good + "}"), "demo-999")));
        // 回执：任务号与上下文号须与期望一致，状态须在约定里。
        String working = "{\"id\":\"t1\",\"contextId\":\"c1\",\"status\":{\"state\":\"TASK_STATE_WORKING\"}}";
        assertEquals("WORKING", EvidenceProtocol.receipt(JSON.readTree(working), "t1", "c1").state());
        assertEquals("任务回执无效", reason(() -> EvidenceProtocol.receipt(JSON.readTree(working), "t2", null)));
        assertEquals("任务回执无效", reason(() -> EvidenceProtocol.receipt(JSON.readTree(working), null, "c2")));
        assertEquals("任务回执无效", reason(() -> EvidenceProtocol.receipt(JSON.readTree("{\"id\":\"t1\",\"contextId\":\"c1\",\"status\":{\"state\":\"TASK_STATE_DONE\"}}"), null, null)));
        assertEquals("任务回执无效", reason(() -> EvidenceProtocol.receipt(JSON.readTree("{\"id\":\"bad id\",\"contextId\":\"c1\",\"status\":{\"state\":\"TASK_STATE_WORKING\"}}"), null, null)));
        assertEquals("任务回执无效", reason(() -> EvidenceProtocol.receipt(JSON.readTree("{\"error\":{\"code\":404}}"), null, null)));
    }

    @Test
    void receiptsFollowTheModeForTextAndStructuredSkills() {
        // 文本任务：第一个成果的第一个 Part 是非空 text，保存文本本身。
        assertEquals("对端已完成", EvidenceProtocol.artifact(json, TEXT, null, task("{\"text\":\"对端已完成\"}"), null));
        for (String part : List.of("{\"data\":{\"a\":1}}", "{\"text\":\" \"}", "{\"text\":\"x\",\"kind\":\"file\"}"))
            assertEquals("文本任务的成果须是文本 Part", reason(() -> EvidenceProtocol.artifact(json, TEXT, null, task(part), null)), part);
        // 其他结构化技能：是单个 data，保存紧凑 JSON，不超过 256 KiB。
        assertEquals("{\"a\":1,\"b\":[1,2]}", EvidenceProtocol.artifact(json, DATA, "alert-summary", task("{\"data\":{\"a\":1,\"b\":[1,2]}}"), null));
        assertEquals("\"done\"", EvidenceProtocol.artifact(json, DATA, "report_gen", task("{\"data\":\"done\"}"), null));
        for (String part : List.of("{\"text\":\"x\"}", "{\"data\":null}", "{\"data\":{\"a\":1},\"kind\":\"file\"}"))
            assertEquals("结构化任务的成果须是数据 Part", reason(() -> EvidenceProtocol.artifact(json, DATA, "alert-summary", task(part), null)), part);
        assertEquals("成果结构无效", reason(() -> EvidenceProtocol.artifact(json, DATA, "alert-summary", JSON.readTree("{\"id\":\"t1\",\"artifacts\":[]}"), null)));
        String huge = "x".repeat(A2aSupport.RESULT_MAX);
        assertEquals("成果超过 256 KiB", reason(() -> EvidenceProtocol.artifact(json, DATA, "alert-summary", task("{\"data\":\"" + huge + "\"}"), null)));
        assertEquals("结构化任务的成果须是数据 Part", reason(() -> EvidenceProtocol.artifact(json, DATA, "alert-summary", task("{\"text\":\"" + huge + "\"}"), null)));
    }

    @Test
    void switchOnAcceptsAllowlistedHostsAndRejectsTheRestWithAClearReason() throws Exception {
        var allow = opened("10.20.30.0/24,a2a.partner.example");
        for (String endpoint : List.of("http://10.20.30.4:8080", "https://a2a.partner.example", "https://A2A.Partner.Example:443",
                "http://127.0.0.1:18080", "http://localhost:18080", "http://[::1]:18080"))
            assertNull(problem(endpoint, "", null, true, allow), endpoint);
        assertNull(problem("https://10.20.30.4:8443", "tenant-a", SSLContext.getDefault(), true, allow));
        assertEquals("对端地址不在白名单内", problem("http://10.20.31.4:8080", "", null, true, allow));
        assertEquals("对端地址不在白名单内", problem("http://other.example", "", null, true, allow));
        assertEquals("对端地址不在白名单内", problem("http://10.20.30.4:8080", "", null, true, opened("")));
        assertEquals("对端地址不在白名单内", problem("http://a2a.partner.example", "", null, true, opened("10.20.30.0/24")));
        assertEquals("对端地址不在白名单内", problem("http://[2001:db8::1]:8080", "", null, true, allow));
        assertEquals("对端地址须以 http:// 或 https:// 开头", problem("ftp://10.20.30.4:8080", "", null, true, allow));
        assertEquals("对端地址须以 http:// 或 https:// 开头", problem("file:///etc/passwd", "", null, true, allow));
        for (String endpoint : List.of("http://10.20.30.4:8080/a2a", "http://10.20.30.4:8080?x=1", "http://10.20.30.4:8080#f",
                "http://user:pass@10.20.30.4:8080", "http://10.20.30.4:0"))
            assertEquals("对端地址须是不带路径的主机地址", problem(endpoint, "", null, true, allow), endpoint);
        assertEquals("http 对端不能带租户标识或专用证书", problem("http://10.20.30.4:8080", "tenant-a", null, true, allow));
        assertEquals("http 对端不能带租户标识或专用证书", problem("http://10.20.30.4:8080", "", SSLContext.getDefault(), true, allow));
        // 白名单在开关关闭时不起作用。
        assertEquals("仅支持受信回环连接", problem("http://10.20.30.4:8080", "", null, false, opened("10.20.30.4")));
        // 已登记的对端能否作为出站目的地，原因同样明确。
        jdbc.update("""
                insert into pm_collab_peer(id,team_id,endpoint,principal,credential_ref,card_hash,enabled,version,created_at,tenant_code,flow_mode,skills_json,delegation_enabled)
                values(?,?,?, ?,?, ?,true,1,?,'','BOTH',?,true)
                """, id(), team, "http://10.20.41.4:8080", PRINCIPAL, ALIAS, "card", utc(), TWO_SKILLS);
        var registered = peers.peers(ALIAS).getFirst();
        open(false, true, true, "10.20.30.0/24");
        configToken(ALIAS, TOKEN);
        assertEquals("对端地址不在白名单内", peers.outboundProblem(registered));
        assertNull(peers.destination(registered));
        open(false, true, true, "10.20.41.4");
        configToken(ALIAS, TOKEN);
        assertNull(peers.outboundProblem(registered));
        assertNotNull(peers.destination(registered));
        // 入口打开后卡片至少声明一个技能即可，不要求 check-evidence。
        peers.bindings = List.of();
        peer.cardSkills = "alert-summary";
        String single = registerPeer(peer.base, true);
        assertEquals("[{\"id\":\"alert-summary\",\"tags\":true}]", peers.peer(single).skillsJson());
    }

    @Test
    void aHostNameEndpointIsRefusedWhileTheSwitchIsOffAndVerifiedOnceItIsOn() throws Exception {
        // localhost 不是试点要求的精确回环地址：开关关闭时拒绝，不发请求；打开后回环主机名始终在白名单内。
        peer.close();
        peer = new FakeA2aPeer("127.0.0.1", 0, "http://localhost:{port}");
        String endpoint = "http://localhost:" + peer.port();
        var refused = assertThrows(Rejected.class, () -> registerPeer(endpoint, false));
        assertEquals("仅支持受信回环连接", refused.getMessage());
        assertEquals(0, a2a.count("select count(*) from pm_collab_peer"));
        assertEquals(List.of(), peer.requests);
        peer.cardSkills = "task,alert-summary";
        open(false, true, true, "");
        String id = registerPeer(endpoint, true);
        assertEquals(endpoint, peers.peer(id).endpoint());
        assertEquals(TWO_SKILLS, peers.peer(id).skillsJson());
        assertTrue(peers.peer(id).enabled());
        assertEquals(1, peer.requests.size());
    }

    @Test
    void anAllowlistedNonLoopbackAddressIsVerifiedEndToEnd() throws Exception {
        // 绑定本机一块非回环网卡地址：真正的非回环目的地，不依赖外网。
        InetAddress address = siteLocalAddress();
        Assumptions.assumeTrue(address != null, "本机没有可绑定的非回环地址");
        peer.close();
        String ip = address.getHostAddress();
        peer = new FakeA2aPeer(ip, 0, "http://" + ip + ":{port}");
        String endpoint = peer.base;
        peer.cardSkills = "task,alert-summary";
        // 不在白名单：登记时即被拒绝，不发出请求。
        open(false, true, true, "");
        var refused = assertThrows(Rejected.class, () -> registerPeer(endpoint, false));
        assertEquals("对端地址不在白名单内", refused.getMessage());
        assertEquals(List.of(), peer.requests);
        // 列入白名单：新建、核验、启用都通过，技能记入连接表。
        open(false, true, true, ip);
        String id = registerPeer(endpoint, true);
        assertTrue(peers.peer(id).enabled());
        assertEquals(endpoint, peers.peer(id).endpoint());
        assertEquals(TWO_SKILLS, peers.peer(id).skillsJson());
        assertEquals("Bearer " + TOKEN, peer.authorizations.getLast());
        assertNull(peers.outboundProblem(peers.peer(id)));
        assertEquals(1, peer.requests.size());
    }

    /** 第一块已启用网卡上的 IPv4 站点本地地址。 */
    private static InetAddress siteLocalAddress() throws Exception {
        for (var nics = NetworkInterface.getNetworkInterfaces(); nics.hasMoreElements(); ) {
            var network = nics.nextElement();
            if (!network.isUp() || network.isLoopback()) continue;
            for (var addresses = network.getInetAddresses(); addresses.hasMoreElements(); ) {
                InetAddress candidate = addresses.nextElement();
                if (candidate instanceof Inet4Address && candidate.isSiteLocalAddress()) return candidate;
            }
        }
        return null;
    }

    @Test
    void multiSkillCardsAreRecordedWithTheirTagFlags() {
        peer.cardSkills = "task,alert-summary!,report_gen";
        open(false, true, true, "");
        String id = registerPeer(peer, true);
        String skills = peers.peer(id).skillsJson();
        assertEquals("[{\"id\":\"task\",\"tags\":true},{\"id\":\"alert-summary\",\"tags\":false},{\"id\":\"report_gen\",\"tags\":true}]", skills);
        assertEquals(List.of("task", "alert-summary", "report_gen"), EvidenceProtocol.skillIds(skills, json));
        // 清单输出带上技能标识与“允许数字员工委派”；逐字段差异的七项不变。
        var listed = peers.list(Subject.human(ADMIN));
        assertEquals(1, listed.size());
        assertEquals(List.of("task", "alert-summary", "report_gen"), listed.getFirst().get("skills"));
        assertEquals(true, listed.getFirst().get("delegationEnabled"));
        var differences = (List<?>) listed.getFirst().get("differences");
        assertEquals(List.of("卡片版本", "协议", "受信地址", "租户", "方向", "技能", "身份"),
                differences.stream().map(item -> ((Map<?, ?>) item).get("label")).toList());
        // 没有技能、标识重复、标识不是文本或标识空白的卡片不予登记；绑定协议不符同样不予登记。
        for (String declared : List.of("[]", "[{\"id\":\"task\"},{\"id\":\"task\"}]", "[{\"id\":5}]", "[{\"id\":\" \"}]"))
            assertEquals("卡片与受信范围不符，请核对逐字段差异", assertThrows(Rejected.class, () -> {
                peer.cardOverride = card(declared);
                registerPeer(peer, false);
            }, "卡片技能：" + declared).getMessage());
        peer.cardOverride = card("[{\"id\":\"task\"}]").replace("HTTP+JSON", "GRPC");
        assertEquals("卡片与受信范围不符，请核对逐字段差异", assertThrows(Rejected.class, () -> registerPeer(peer, false)).getMessage());
        peer.cardOverride = null;
    }

    /** 一张测试卡片的 JSON 文本，技能清单由参数给出。 */
    private String card(String skills) {
        return "{\"name\":\"x\",\"version\":\"1\",\"skills\":" + skills + ",\"supportedInterfaces\":[{\"url\":\"" + peer.base
                + "\",\"protocolBinding\":\"HTTP+JSON\",\"protocolVersion\":\"1.0\"}],\"securitySchemes\":{\"auth\":{\"httpAuthSecurityScheme\":{\"scheme\":\"bearer\"}}}}";
    }

    @Test
    void tokensComeFromConfigurationAndTheTableKeepsOnlyTheReference() throws Exception {
        open(false, true, true, "");
        String id = registerPeer(peer, true);
        String token = "config-token-for-peer-a-9f3a";
        // 宿主注入的连接撤走后：没有配置令牌时不可用，不回落为空令牌。
        peers.bindings = List.of();
        assertEquals("未配置引用 " + ALIAS + " 的令牌", peers.outboundProblem(peers.peer(id)));
        assertNull(peers.destination(peers.peer(id)));
        // 令牌放进配置后连接可用：端点、身份、方向取自连接表，令牌取自配置。
        configToken(ALIAS, token);
        assertNull(peers.outboundProblem(peers.peer(id)));
        var destination = peers.destination(peers.peer(id));
        assertEquals(token, destination.binding().token());
        assertEquals(peer.base, destination.binding().endpoint().toString());
        assertEquals(PRINCIPAL, destination.binding().principal());
        assertEquals("BOTH", destination.binding().direction());
        assertEquals(team, destination.binding().teamId());
        var sent = destination.protocol().dispatch(json.readTree("{\"messageId\":\"m1\",\"role\":\"ROLE_USER\",\"parts\":[{\"text\":\"你好\"}]}"),
                destination.binding().token());
        assertEquals("WORKING", sent.path("status").path("state").asText().substring(11));
        assertEquals("Bearer " + token, peer.authorizations.getLast());
        assertEquals(ALIAS, peers.peer(id).credentialRef());
        assertFalse(String.valueOf(jdbc.queryForList("select * from pm_collab_peer where id=?", id).getFirst()).contains(token));
        assertEquals(0, a2a.count("select count(*) from pm_collab_audit where actor_ref like ?", "%" + token + "%"));
        // 空白令牌等同未配置；别的引用名的令牌互不相干。
        configToken(ALIAS, " ");
        assertEquals("未配置引用 " + ALIAS + " 的令牌", peers.outboundProblem(peers.peer(id)));
        configToken("peer-b", "another");
        assertEquals("未配置引用 " + ALIAS + " 的令牌", peers.outboundProblem(peers.peer(id)));
        // 团队到期后这条连接随之不可用。
        configToken(ALIAS, token);
        jdbc.update("update pm_collab_team set valid_until=? where id=?", utc().minusSeconds(1), team);
        assertEquals("所属团队未启用或已到期", peers.outboundProblem(peers.peer(id)));
        assertEquals(Optional.empty(), new A2aPeerCredentials(new org.springframework.mock.env.MockEnvironment()).token(ALIAS));
    }

    @Test
    void pilotModeUsesOnlyHostInjectedConnections() {
        String id = registerPeer(peer, true);
        assertNull(peers.outboundProblem(peers.peer(id)));
        assertEquals(TOKEN, peers.destination(peers.peer(id)).binding().token());
        // 开关关闭时配置里的令牌不参与：仍只认宿主注入的连接。
        configToken(ALIAS, "config-token");
        peers.bindings = List.of();
        assertEquals("受信连接未配置", peers.outboundProblem(peers.peer(id)));
        assertNull(peers.destination(peers.peer(id)));
    }

    @Test
    void peerSettingsKeepTheDelegationFlagWhenTheFieldIsAbsent() {
        String id = registerPeer(peer, false);
        var admin = Subject.human(ADMIN);
        assertFalse(peers.peer(id).delegationEnabled());
        // 旧请求体不带 delegationEnabled：字段反序列化为空，保存时保持原值。
        var legacy = json.readValue("{\"requestKey\":\"k1\",\"expectedVersion\":3,\"teamId\":\"" + team + "\",\"alias\":\"" + ALIAS
                + "\",\"enabled\":true}", PeerRegistry.Change.class);
        assertNull(legacy.delegationEnabled());
        clock.advance(1);
        peers.save(admin, id, legacy);
        assertTrue(peers.peer(id).enabled());
        assertFalse(peers.peer(id).delegationEnabled());
        clock.advance(1);
        peers.save(admin, id, new PeerRegistry.Change(id(), 4L, team, ALIAS, true, true));
        assertTrue(peers.peer(id).delegationEnabled());
        clock.advance(1);
        peers.save(admin, id, new PeerRegistry.Change(id(), 5L, team, ALIAS, true));
        assertTrue(peers.peer(id).delegationEnabled());
        clock.advance(1);
        peers.save(admin, id, new PeerRegistry.Change(id(), 6L, team, ALIAS, true, false));
        assertFalse(peers.peer(id).delegationEnabled());
    }

    @Test
    void outboundClientNeverFollowsRedirectsAndUsesNoProxy() throws Exception {
        String id = registerPeer(peer, true);
        var protocol = peers.destination(peers.peer(id)).protocol();
        assertEquals(HttpClient.Redirect.NEVER, protocol.client().followRedirects());
        // 不走代理：用的是常量的直连选择器，不是系统默认的代理设置；对任何地址都只解析出直连。
        var proxy = protocol.client().proxy().orElseThrow();
        assertNotSame(java.net.ProxySelector.getDefault(), proxy);
        assertEquals(List.of(java.net.Proxy.NO_PROXY), proxy.select(URI.create("http://10.20.30.4:8080")));
        // https 对端可以带租户标识或专用证书，http 对端不能。
        assertNull(problem("https://10.20.30.4:8443", "tenant-a", SSLContext.getDefault(), true, opened("10.20.30.4")));
        assertEquals("http 对端不能带租户标识或专用证书", problem("http://10.20.30.4:8080", "", SSLContext.getDefault(), true, opened("10.20.30.4")));
    }

    @Test
    void pilotCheckEvidenceDelegationKeepsTheFlatInputAndTheStrictReceipt() {
        String id = registerPeer(peer, true);
        assertEquals(PILOT_SKILLS, peers.peer(id).skillsJson());
        var worker = agent("材料核对员", OWNER, List.of(test));
        useToken(startTurn(worker, OWNER));
        grant(worker, false, true, List.of("check-evidence"), 20);
        // 扁平输入沿用隔离试点的结构；结构不对在落库前就说清楚。
        assertEquals("check-evidence 的输入须是隔离试点的结构：skill、inputRef（demo-加数字）、checkKeys 与 observedKeys",
                reason(() -> delegate("peer", ALIAS, "skill", "check-evidence", "input", Map.of("inputRef", "demo-1", "checkKeys", List.of("A"), "observedKeys", List.of("C")))));
        assertEquals(0, delegations());
        assertEquals(0, peer.requests.size() - 1);
        String first = (String) delegate("peer", ALIAS, "skill", "check-evidence", "input", CollaborationRules.fields(
                "skill", "check-evidence", "inputRef", "demo-12345", "checkKeys", List.of("A", "B"), "observedKeys", List.of("A"))).get("taskId");
        assertEquals(SENT, status(first));
        var part = peer.messages.getFirst().path("parts").path(0);
        assertEquals(1, part.size());
        assertEquals("check-evidence", part.path("data").path("skill").asText());
        assertEquals("demo-12345", part.path("data").path("inputRef").asText());
        assertEquals(List.of("A", "B"), json.convertValue(part.path("data").path("checkKeys"), List.class));
        assertFalse(part.path("data").has("input"));
        // 成果按 {inputRef, missing} 校验：引用不符即转人工并保留原数据。
        peer.artifacts = json.readTree("[{\"artifactId\":\"a1\",\"parts\":[{\"data\":{\"inputRef\":\"demo-999\",\"missing\":[\"B\"]}}]}]");
        peer.polls(FakeA2aPeer.COMPLETED);
        clock.advance(15);
        delegations.sweep();
        assertEquals(MANUAL, status(first));
        assertEquals("对端回执不符合契约，已转人工核对", row(first).errorText());
        assertTrue(row(first).result().contains("demo-999"));
        // 引用相符：保存为紧凑 JSON。
        peer.artifacts = json.readTree("[{\"artifactId\":\"a1\",\"parts\":[{\"data\":{\"inputRef\":\"demo-777\",\"missing\":[\"A\",\"B\"]}}]}]");
        String second = (String) delegate("peer", ALIAS, "skill", "check-evidence", "input", CollaborationRules.fields(
                "skill", "check-evidence", "inputRef", "demo-777", "checkKeys", List.of("A", "B"), "observedKeys", List.of())).get("taskId");
        peer.polls(FakeA2aPeer.COMPLETED);
        clock.advance(15);
        delegations.sweep();
        assertEquals(COMPLETED, status(second));
        assertEquals("{\"inputRef\":\"demo-777\",\"missing\":[\"A\",\"B\"]}", row(second).result());
    }
}
