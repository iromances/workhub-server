package cn.aslight.workhub.service.ai;

import cn.aslight.workhub.config.AiProperties;
import cn.aslight.workhub.dao.ai.AiPersonalKeyMapper;
import cn.aslight.workhub.dao.ai.AiProviderConfigMapper;
import cn.aslight.workhub.model.agent.AgentConfiguration;
import cn.aslight.workhub.model.ai.AiPersonalKeyDeleteResponse;
import cn.aslight.workhub.model.ai.AiPersonalKeyEntity;
import cn.aslight.workhub.model.ai.AiPersonalKeyResponse;
import cn.aslight.workhub.model.ai.AiPersonalKeyTestResponse;
import cn.aslight.workhub.model.ai.AiProviderConfigEntity;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.system.SysConfigService;
import cn.aslight.workhub.service.system.SystemAuditService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * REQ-d3447596：个人 AI 密钥的读取、登记、替换、删除、验证与影响清单。表与审计用替身，加密用真实实现，
 * AIServer 用本地模拟上游（记下收到的鉴权头与请求体）。密钥全部是合成的。
 */
class AiPersonalKeyServiceTest {
    /** 合成的个人密钥，不是任何真实密钥。 */
    private static final String PLAIN = "sk-personal-synthetic-7Qb9";
    private static final String REPLACEMENT = "sk-replacement-synthetic-AbCd";
    private static final String DRAFT = "sk-draft-synthetic-Key1";
    private static final long USER_ID = 7L;

    private final ObjectMapper json = new ObjectMapper();
    private final AiPersonalKeyMapper mapper = mock(AiPersonalKeyMapper.class);
    private final AiProviderConfigMapper providerMapper = mock(AiProviderConfigMapper.class);
    private final PermissionContextService permissions = mock(PermissionContextService.class);
    private final SystemAuditService audit = mock(SystemAuditService.class);
    private final SysConfigService sysConfigs = mock(SysConfigService.class);
    private final AiProviderConfigService providers = mock(AiProviderConfigService.class);
    private final AiProperties properties = new AiProperties();
    private final AiCredentialCryptoService crypto = new AiCredentialCryptoService(properties);
    /** 内存里的 ai_personal_key 表：只有本人的一行。 */
    private final AtomicReference<AiPersonalKeyEntity> table = new AtomicReference<>();
    private AiPersonalKeyStore store;
    private AiKeyResolver resolver;
    private AiPersonalKeyService service;
    private HttpServer upstream;
    private String upstreamStatus;
    private String upstreamBody = "{\"status\":\"OK\"}";
    private String seenAuthorization;
    private String seenPath;
    private String seenBody;

    @BeforeEach
    void setUp() throws Exception {
        properties.setMasterKey("unit-test-master-key-not-real");
        when(permissions.requireActiveUser("shihao")).thenReturn(user(USER_ID, "shihao"));
        when(mapper.findByUserId(USER_ID)).thenAnswer(call -> table.get());
        when(mapper.insert(any(AiPersonalKeyEntity.class))).thenAnswer(call -> {
            AiPersonalKeyEntity entity = call.getArgument(0);
            entity.setId(3L);
            entity.setModifyTime(LocalDateTime.of(2026, 12, 26, 9, 0));
            table.set(entity);
            return 1;
        });
        when(mapper.replaceSecret(anyLong(), anyString(), anyString(), anyString())).thenAnswer(call -> {
            AiPersonalKeyEntity row = table.get();
            row.setSecretEncrypted(call.getArgument(1));
            row.setSecretMask(call.getArgument(2));
            row.setVersion(row.getVersion() + 1);
            return 1;
        });
        when(mapper.clearSecret(anyLong(), anyString())).thenAnswer(call -> {
            AiPersonalKeyEntity row = table.get();
            boolean had = row.getSecretEncrypted() != null;
            row.setSecretEncrypted(null);
            row.setSecretMask(null);
            return had ? 1 : 0;
        });
        when(mapper.touchLastUsed(anyLong())).thenReturn(1);
        when(mapper.listPrivateAgents("shihao")).thenReturn(List.of());
        when(sysConfigs.findPlainValue("ai", "publicApiKey")).thenReturn("sk-public-synthetic-P2w9");

        store = new AiPersonalKeyStore(mapper, crypto, permissions);
        resolver = new AiKeyResolver(store, sysConfigs, crypto);
        upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        upstream.createContext("/", exchange -> {
            seenPath = exchange.getRequestURI().getPath();
            seenAuthorization = exchange.getRequestHeaders().getFirst("Authorization");
            seenBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            byte[] body = upstreamBody.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(Integer.parseInt(upstreamStatus), body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        upstream.start();
        service = new AiPersonalKeyService(store, crypto, resolver, new AiKeyVerifier(providerMapper, json),
                providers, permissions, audit, json);
    }

    @AfterEach
    void tearDown() {
        upstream.stop(0);
    }

    /** 登记后库里只有密文与掩码，响应只有掩码；替换使版本加一；删除后密文与掩码清空、行保留，重新登记复用同一行。 */
    @Test
    void registerReplaceAndDeleteKeepOnlyCipherTextAndMask() {
        when(mapper.listPrivateAgents("shihao")).thenReturn(List.of(agent("agent-1", "1"), agent("agent-2", "1")));
        when(providers.getEnabledById(1L)).thenReturn(provider(1L, "CLI", "ZCODE"));

        var registered = service.save("shihao", "  " + PLAIN + "  ", "10.0.0.9");
        assertTrue(registered.configured(), "登记后即为已登记");
        assertEquals("**********7Qb9", registered.mask());
        assertEquals(1, registered.version(), "首次登记版本为 1");
        assertEquals(List.of("OWNER", "OWNER"), registered.privateEmployees().stream()
                .map(AiPersonalKeyResponse.PrivateKeyEmployee::aiKeySource).toList(), "名下私有员工改用这把密钥");
        assertTrue(registered.publicKeyConfigured());
        assertEquals("**********P2w9", registered.publicKeyMask(), "已保存的公共密钥在页面上只回显掩码");
        String stored = table.get().getSecretEncrypted();
        assertTrue(stored != null && stored.startsWith("ai:v1:"), "库里是 ai:v1: 前缀的密文");
        assertFalse(stored.contains(PLAIN), "库里没有明文");
        assertFalse(json.writeValueAsString(registered).contains(PLAIN), "响应里没有明文");
        assertNull(registered.lastUsedAt(), "登记本身不算使用");

        var replaced = service.save("shihao", REPLACEMENT, "10.0.0.9");
        assertEquals(2, replaced.version(), "替换使版本加一");
        assertEquals("**********AbCd", replaced.mask());
        assertEquals(PLAIN, crypto.decrypt(stored), "旧密文仍是旧密钥的密文，替换写入的是新值");
        assertNotEquals(stored, table.get().getSecretEncrypted());

        AiPersonalKeyDeleteResponse deleted = service.delete("shihao", "10.0.0.9");
        assertEquals(2, deleted.affectedCount(), "名下两个私有员工将无法执行");
        assertNull(table.get().getSecretEncrypted(), "删除后密文清空");
        assertNull(table.get().getSecretMask(), "删除后掩码清空");
        assertEquals(3L, table.get().getId(), "行保留");
        var afterDelete = service.context("shihao");
        assertFalse(afterDelete.configured());
        assertNull(afterDelete.mask());
        assertEquals(List.of("NONE", "NONE"), afterDelete.privateEmployees().stream()
                .map(AiPersonalKeyResponse.PrivateKeyEmployee::aiKeySource).toList(), "已登记密钥清掉后，ZCode 通道无法执行");

        var again = service.save("shihao", PLAIN, "10.0.0.9");
        assertEquals(3L, table.get().getId(), "重新登记复用同一行");
        assertEquals(3, again.version());
        verify(mapper, times(1)).insert(any(AiPersonalKeyEntity.class));
        verify(mapper, times(2)).replaceSecret(eq(3L), anyString(), anyString(), eq("shihao"));
    }

    /** 读取接口只返回本人的私有员工清单，各自标出当前密钥来源；不含他人的员工，也不带任何密钥。 */
    @Test
    void contextListsOnlyOwnPrivateEmployeesWithTheirCurrentSources() {
        var zcode = provider(1L, "CLI", "ZCODE");
        var api = provider(2L, "API", null);
        var codex = provider(3L, "CLI", "CODEX");
        when(providers.getEnabledById(1L)).thenReturn(zcode);
        when(providers.getEnabledById(2L)).thenReturn(api);
        when(providers.getEnabledById(3L)).thenReturn(codex);
        when(mapper.listPrivateAgents("shihao")).thenReturn(List.of(
                agent("agent-zcode", "1"), agent("agent-api", "2"), agent("agent-codex", "3")));

        var before = service.context("shihao");
        assertFalse(before.configured());
        assertTrue(before.privateEmployees().isEmpty() == false, "名下的私有员工照常列出");
        assertEquals(List.of("NONE", "PROVIDER", "PROVIDER"), before.privateEmployees().stream()
                .map(AiPersonalKeyResponse.PrivateKeyEmployee::aiKeySource).toList(),
                "未登记：ZCode 通道无法执行，Codex 与 API 通道用接入配置密钥");

        service.save("shihao", PLAIN, "10.0.0.9");
        assertEquals(List.of("OWNER", "OWNER", "OWNER"), service.context("shihao").privateEmployees().stream()
                .map(AiPersonalKeyResponse.PrivateKeyEmployee::aiKeySource).toList(), "登记后三个通道都用个人密钥");

        when(sysConfigs.findPlainValue("ai", "publicApiKey")).thenReturn(null);
        table.get().setSecretEncrypted(null);
        assertEquals(List.of("NONE", "PROVIDER", "PROVIDER"), service.context("shihao").privateEmployees().stream()
                .map(AiPersonalKeyResponse.PrivateKeyEmployee::aiKeySource).toList(), "删除后：ZCode 通道无法执行，公共密钥填不填都不兜底");
        assertFalse(service.context("shihao").publicKeyConfigured());
        assertNull(service.context("shihao").publicKeyMask(), "未填写时没有掩码");

        verify(mapper, never()).listPrivateAgents(argThat(name -> !"shihao".equals(name)));
        assertFalse(json.writeValueAsString(service.context("shihao")).contains(PLAIN));
    }

    /** 验证接口向模拟上游发出一次 max_tokens=1 的请求并返回其状态码；不落库，审计有记录且不含密钥。 */
    @Test
    void testSendsOneMinimalRequestReturnsTheStatusCodeAndStoresNothing() throws Exception {
        when(providerMapper.findAll()).thenReturn(List.of(provider(9L, "API", null)));
        when(providerMapper.findById(9L)).thenReturn(provider(9L, "API", null));

        upstreamStatus = "200";
        AiPersonalKeyTestResponse ok = service.test("shihao", DRAFT, 9L, "10.0.0.9");
        assertTrue(ok.ok());
        assertEquals(200, ok.statusCode());
        assertEquals("test-model", ok.model());
        assertEquals("Bearer " + DRAFT, seenAuthorization);
        assertEquals("/chat/completions", seenPath);
        var body = json.readTree(seenBody);
        assertEquals(1, body.path("max_tokens").asInt(), "只发一个 token 的最小请求");
        assertEquals("test-model", body.path("model").asText());

        upstreamStatus = "401";
        AiPersonalKeyTestResponse rejected = service.test("shihao", DRAFT, null, "10.0.0.9");
        assertFalse(rejected.ok());
        assertEquals(401, rejected.statusCode());
        assertTrue(rejected.message().contains("密钥无效"), rejected.message());

        upstreamStatus = "503";
        AiPersonalKeyTestResponse unavailable = service.test("shihao", DRAFT, null, "10.0.0.9");
        assertEquals(503, unavailable.statusCode());
        assertTrue(unavailable.message().contains("暂时不可用"), unavailable.message());

        verify(mapper, never()).insert(any(AiPersonalKeyEntity.class));
        verify(mapper, never()).replaceSecret(anyLong(), anyString(), anyString(), anyString());
        verify(mapper, never()).clearSecret(anyLong(), anyString());
        var after = ArgumentCaptor.forClass(String.class);
        var error = ArgumentCaptor.forClass(String.class);
        verify(audit, times(3)).operation(eq("shihao"), eq("system:personal-config:view"), eq("TEST"), eq("AI_PERSONAL_KEY"),
                isNull(), isNull(), after.capture(), anyString(), error.capture(), eq("10.0.0.9"));
        after.getAllValues().forEach(text -> assertFalse(text.contains(DRAFT), "审计里只有掩码：" + text));
        error.getAllValues().forEach(text -> assertTrue(text == null || !text.contains(DRAFT), "失败原因里没有密钥"));
        assertTrue(after.getAllValues().getFirst().contains("**********Key1"), "审计带掩码");
        assertTrue(after.getAllValues().getFirst().contains("http=200"));
    }

    /** AIServer 用 200 包着错误时，验证按未通过算，并把返回内容里的错误码与说明告诉使用者；审计与响应里没有密钥。 */
    @Test
    void anErrorWrappedInHttp200FailsTheVerificationWithTheUpstreamReason() {
        when(providerMapper.findAll()).thenReturn(List.of(provider(9L, "API", null)));
        upstreamStatus = "200";
        upstreamBody = "{\"error\":{\"code\":\"1210\",\"message\":\"参数非法 " + DRAFT + "\"}}";

        var rejected = service.test("shihao", DRAFT, null, "10.0.0.9");
        assertFalse(rejected.ok());
        assertEquals(200, rejected.statusCode());
        assertTrue(rejected.message().contains("AIServer 拒绝了这条最小请求"), rejected.message());
        assertTrue(rejected.message().contains("错误码 1210"), rejected.message());
        assertFalse(rejected.message().contains(DRAFT), "说明里去掉了密钥");
        var error = ArgumentCaptor.forClass(String.class);
        verify(audit).operation(eq("shihao"), eq("system:personal-config:view"), eq("TEST"), eq("AI_PERSONAL_KEY"),
                isNull(), isNull(), anyString(), eq("FAILURE"), error.capture(), eq("10.0.0.9"));
        assertFalse(error.getValue().contains(DRAFT), "审计里没有密钥");

        upstreamBody = "{\"status\":\"OK\"}";
        assertTrue(service.test("shihao", DRAFT, null, "10.0.0.9").ok(), "正常的 200 仍是可用");
    }

    /** 没有可直达 AIServer 的接入配置时返回固定文案 AI_KEY_NOT_CONFIGURED，并记一条失败的审计。 */
    @Test
    void testWithoutAnyVerifiableProviderAnswersWithTheFixedReason() {
        when(providerMapper.findAll()).thenReturn(List.of());
        var rejected = assertThrows(IllegalArgumentException.class, () -> service.test("shihao", DRAFT, null, "10.0.0.9"));
        assertTrue(rejected.getMessage().startsWith("AI_KEY_NOT_CONFIGURED"), rejected.getMessage());
        assertNull(seenAuthorization, "没有发出请求");
        verify(audit).operation(eq("shihao"), eq("system:personal-config:view"), eq("TEST"), eq("AI_PERSONAL_KEY"),
                isNull(), isNull(), anyString(), eq("FAILURE"), eq("AI_KEY_NOT_CONFIGURED"), eq("10.0.0.9"));
    }

    /** 已保存的公共密钥不用重新粘贴就能验证：发出去的是库里那把，响应与审计里只有掩码；未填写时回固定原因码。 */
    @Test
    void testPublicKeyVerifiesTheStoredKeyWithoutBringingItBack() {
        when(providerMapper.findAll()).thenReturn(List.of(provider(9L, "API", null)));
        upstreamStatus = "200";
        AiPersonalKeyTestResponse ok = service.testPublicKey("shihao", "10.0.0.9");
        assertTrue(ok.ok());
        assertEquals("Bearer sk-public-synthetic-P2w9", seenAuthorization, "发出去的是库里保存的那把");
        assertFalse(json.writeValueAsString(ok).contains("sk-public"), "响应里没有密钥");

        upstreamStatus = "403";
        AiPersonalKeyTestResponse rejected = service.testPublicKey("shihao", "10.0.0.9");
        assertFalse(rejected.ok());
        assertTrue(rejected.message().contains("密钥无效"), rejected.message());
        verify(audit).operation(eq("shihao"), eq("system:personal-config:view"), eq("TEST"), eq("AI_PUBLIC_KEY"),
                isNull(), isNull(), argThat((String text) -> text.contains("**********P2w9") && text.contains("http=403")
                        && !text.contains("sk-public")), eq("FAILURE"), anyString(), eq("10.0.0.9"));

        when(sysConfigs.findPlainValue("ai", "publicApiKey")).thenReturn(null);
        var missing = assertThrows(IllegalArgumentException.class, () -> service.testPublicKey("shihao", "10.0.0.9"));
        assertTrue(missing.getMessage().startsWith("AI_KEY_NOT_CONFIGURED"), missing.getMessage());
        verify(mapper, never()).insert(any(AiPersonalKeyEntity.class));
        verify(mapper, never()).replaceSecret(anyLong(), anyString(), anyString(), anyString());
    }

    @Test
    void malformedKeysAreRejectedBeforeAnythingIsStored() {
        assertThrows(IllegalArgumentException.class, () -> service.save("shihao", "   ", "10.0.0.9"));
        assertThrows(IllegalArgumentException.class, () -> service.save("shihao", "sk-with space", "10.0.0.9"));
        assertThrows(IllegalArgumentException.class, () -> service.save("shihao", "x".repeat(513), "10.0.0.9"));
        verify(mapper, never()).insert(any(AiPersonalKeyEntity.class));
        verifyNoInteractions(audit);
    }

    private static SysUserEntity user(Long id, String name) {
        var user = new SysUserEntity();
        user.setId(id);
        user.setUserName(name);
        user.setStatus("ACTIVE");
        return user;
    }

    /** 名下的一个私有员工，providerId 写在配置里。 */
    private AiPersonalKeyMapper.OwnedAgent agent(String id, String providerId) {
        String configuration = json.writeValueAsString(new AgentConfiguration("员工" + id, "按职责回答",
                Long.parseLong(providerId), "first-model", List.of(), null));
        return new AiPersonalKeyMapper.OwnedAgent(id, "员工" + id, true, "PRIVATE", "shihao", configuration);
    }

    /** 本地模拟上游对应的接入配置：API 通道，兼容协议。 */
    private AiProviderConfigEntity provider(Long id, String channelType, String cliType) {
        var provider = new AiProviderConfigEntity();
        provider.setId(id);
        provider.setProviderCode("provider-" + id);
        provider.setProviderName("接入" + id);
        provider.setChannelType(channelType);
        provider.setCliType(cliType);
        provider.setApiProtocol("OPENAI_COMPATIBLE");
        provider.setApiBaseUrl("http://127.0.0.1:" + upstream.getAddress().getPort());
        provider.setDefaultModel("test-model");
        provider.setEnabled(true);
        return provider;
    }
}
