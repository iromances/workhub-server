package cn.aslight.workhub.service.ai;

import cn.aslight.workhub.config.AiProperties;
import cn.aslight.workhub.dao.ai.AiPersonalKeyMapper;
import cn.aslight.workhub.model.ai.AiPersonalKeyEntity;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.system.SysConfigService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.*;

/**
 * REQ-d3447596：解析器按 Design §2 的规则表逐格返回来源，覆盖归属人账号停用、公共 AI 密钥未填写、被停用与无法解密、密文损坏与开关关闭。
 * 密钥全部是合成的。
 */
class AiKeyResolverTest {
    private static final String OWNER_PLAIN = "sk-owner-synthetic-7Qb9";
    private static final String PUBLIC_PLAIN = "sk-public-synthetic-P2w9";

    private final AiPersonalKeyMapper mapper = mock(AiPersonalKeyMapper.class);
    private final PermissionContextService permissions = mock(PermissionContextService.class);
    private final SysConfigService sysConfigs = mock(SysConfigService.class);
    private final AiProperties properties = new AiProperties();
    private final AiCredentialCryptoService crypto = new AiCredentialCryptoService(properties);
    private AiKeyResolver resolver;
    private final cn.aslight.workhub.model.system.SysUserEntity user = new cn.aslight.workhub.model.system.SysUserEntity();

    @BeforeEach
    void setUp() {
        properties.setMasterKey("unit-test-master-key-not-real");
        properties.getPersonalKey().setEnabled(true);
        user.setId(7L);
        user.setUserName("shihao");
        when(permissions.requireActiveUser("shihao")).thenReturn(user);
        when(mapper.findByUserId(7L)).thenAnswer(call -> {
            var row = new AiPersonalKeyEntity();
            row.setId(3L);
            row.setSecretEncrypted(crypto.encrypt(OWNER_PLAIN));
            row.setSecretMask(crypto.mask(OWNER_PLAIN));
            row.setVersion(2);
            return row;
        });
        when(mapper.touchLastUsed(anyLong())).thenReturn(1);
        when(sysConfigs.findPlainValue("ai", "publicApiKey")).thenReturn(PUBLIC_PLAIN);
        resolver = new AiKeyResolver(new AiPersonalKeyStore(mapper, crypto, properties, permissions), sysConfigs, crypto);
    }

    @Test
    void privateEmployeeUsesTheOwnersKeyOnEveryChannelAndMarksItUsed() {
        var owner = resolver.resolve("PRIVATE", "shihao", "ZCODE");
        assertEquals(ResolvedAiKey.OWNER, owner.source());
        assertTrue(owner.overrides());
        assertEquals(OWNER_PLAIN, owner.key(), "解析结果是归属人的个人密钥");
        assertEquals("**********7Qb9", owner.mask());
        assertEquals(2, owner.version());
        assertEquals("个人 AI 密钥 **********7Qb9", owner.label());
        assertEquals(ResolvedAiKey.OWNER, resolver.resolve("PRIVATE", "shihao", "CODEX").overrides() ? ResolvedAiKey.OWNER : null);
        assertTrue(resolver.resolve("PRIVATE", "shihao", "API").overrides());
        verify(mapper, times(3)).touchLastUsed(3L);
        assertFalse(owner.toString().contains(OWNER_PLAIN), "toString 不带密钥");
        assertFalse(new ObjectMapper().writeValueAsString(owner).contains(OWNER_PLAIN), "序列化不带密钥");
    }

    @Test
    void platformEmployeeNeverUsesTheOwnersKey() {
        var zcode = resolver.resolve("PLATFORM", "shihao", "ZCODE");
        assertEquals(ResolvedAiKey.PUBLIC, zcode.source(), "平台数字员工在 ZCode 通道用公共 AI 密钥");
        assertEquals(PUBLIC_PLAIN, zcode.key());
        assertEquals("公共 AI 密钥 **********P2w9", zcode.label());
        for (String channel : new String[]{"CODEX", "API"}) {
            var provider = resolver.resolve("PLATFORM", "shihao", channel);
            assertEquals(ResolvedAiKey.PROVIDER, provider.source(), channel + " 通道用接入配置密钥");
            assertFalse(provider.overrides());
            assertNull(provider.key());
            assertEquals("接入配置密钥", provider.label());
        }
        verify(mapper, never()).touchLastUsed(anyLong());
    }

    @Test
    void fallsBackToThePublicKeyOrTheHostKeyWhenNoOwnerKeyIsUsable() {
        // 归属人账号已停用
        when(permissions.requireActiveUser("shihao")).thenThrow(new IllegalArgumentException("账号已停用"));
        assertEquals(ResolvedAiKey.PUBLIC, resolver.resolve("PRIVATE", "shihao", "ZCODE").source());
        verify(mapper, never()).touchLastUsed(anyLong());
        doReturn(user).when(permissions).requireActiveUser("shihao");

        // 未登记、已删除
        when(mapper.findByUserId(7L)).thenReturn(null);
        assertEquals(ResolvedAiKey.PUBLIC, resolver.resolve("PRIVATE", "shihao", "ZCODE").source());

        // 公共 AI 密钥未填写或条目被停用、删除：ZCode 通道回到服务器 ZCode 配置里的密钥
        when(sysConfigs.findPlainValue("ai", "publicApiKey")).thenReturn(null);
        var host = resolver.resolve("PRIVATE", "shihao", "ZCODE");
        assertEquals(ResolvedAiKey.HOST, host.source());
        assertFalse(host.overrides());
        assertEquals("服务器 ZCode 配置密钥", host.label());
        assertFalse(resolver.publicKeyConfigured());
        assertEquals(ResolvedAiKey.PROVIDER, resolver.resolve("PRIVATE", "shihao", "CODEX").source(), "Codex 与 API 通道不回落公共密钥");

        // 条目在但解密失败（主密钥换了）：按未填写处理
        when(sysConfigs.findPlainValue("ai", "publicApiKey")).thenThrow(new IllegalStateException("解密失败"));
        assertEquals(ResolvedAiKey.HOST, resolver.resolve("PRIVATE", "shihao", "ZCODE").source());

        // 登记过的密文损坏：按未登记处理
        when(mapper.findByUserId(7L)).thenAnswer(call -> {
            var row = new AiPersonalKeyEntity();
            row.setId(3L);
            row.setSecretEncrypted("ai:v1:not-a-valid-cipher");
            row.setVersion(1);
            return row;
        });
        assertEquals(ResolvedAiKey.HOST, resolver.resolve("PRIVATE", "shihao", "ZCODE").source());
    }

    @Test
    void featureSwitchOffNeverYieldsTheOwnerKey() {
        properties.getPersonalKey().setEnabled(false);
        assertEquals(ResolvedAiKey.PUBLIC, resolver.resolve("PRIVATE", "shihao", "ZCODE").source());
        assertEquals(ResolvedAiKey.PROVIDER, resolver.resolve("PRIVATE", "shihao", "API").source());
        verify(mapper, never()).findByUserId(anyLong());
    }
}
