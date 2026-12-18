package cn.aslight.workhub.service.auth;

import cn.aslight.workhub.dao.system.SysUserMapper;
import cn.aslight.workhub.integration.wecom.WecomContactClient;
import cn.aslight.workhub.model.auth.LoginResponse;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.system.SysConfigService;
import cn.aslight.workhub.service.system.SystemAuditService;
import cn.aslight.workhub.service.system.WecomUserLinkService;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** REQ-1c3cc2f0：企业微信扫码登录的开关、登录链接、state 校验和各类拒绝文案。 */
class WecomLoginServiceTest {

    private static final String REDIRECT = "https://workhub.example.com/login/wecom";
    private static final String STATE_EXPIRED = "登录状态已失效，请重新发起企业微信登录";

    private final SysConfigService settings = mock(SysConfigService.class);
    private final WecomUserLinkService credentialSource = mock(WecomUserLinkService.class);
    private final WecomContactClient client = mock(WecomContactClient.class);
    private final SysUserMapper userMapper = mock(SysUserMapper.class);
    private final AuthService authService = mock(AuthService.class);
    private final SystemAuditService auditService = mock(SystemAuditService.class);
    private final WecomLoginService service = new WecomLoginService(
            settings, credentialSource, client, userMapper, authService, auditService);

    @Test
    void loginStaysDisabledUntilAgentAndRedirectAreConfigured() {
        assertFalse(service.enabled());
        assertTrue(assertThrows(IllegalArgumentException.class, service::authorizeUrl).getMessage().contains("未配置企业微信登录"));
        verifyNoInteractions(client);

        configured("1000005", "workhub.example.com/login/wecom", "corp", "secret");
        assertFalse(service.enabled(), "回调地址不带 http(s) 协议时视为未配置");
    }

    @Test
    void authorizeUrlUsesTheConfiguredAppRedirectAndOneTimeState() {
        configured("1000005", REDIRECT, "corp", "secret");

        String url = service.authorizeUrl();
        String state = url.substring(url.indexOf("&state=") + "&state=".length());

        assertTrue(url.startsWith("https://login.work.weixin.qq.com/wwlogin/sso/login?login_type=CorpApp&appid=corp&agentid=1000005"
                + "&redirect_uri=" + "https%3A%2F%2Fworkhub.example.com%2Flogin%2Fwecom" + "&state="));
        assertTrue(state.matches("[0-9a-f]{64}"), "state 是 32 字节随机数的十六进制");
        assertNotEquals(state, service.authorizeUrl().substring(service.authorizeUrl().indexOf("&state=") + 7));

        when(client.useridByLoginCode("corp", "secret", "code")).thenReturn("zhangsan");
        SysUserEntity user = user("zhangsan", "ACTIVE");
        when(userMapper.findByWecomUserid("zhangsan")).thenReturn(user);
        service.login("code", state, "10.0.0.8", "UA");
        var reused = assertThrows(IllegalArgumentException.class, () -> service.login("code", state, "10.0.0.8", "UA"));

        assertEquals(STATE_EXPIRED, reused.getMessage());
    }

    @Test
    void stateExpiresAfterTenMinutes() {
        configured("1000005", REDIRECT, "corp", "secret");
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-18T08:00:00Z"));
        service.useClock(new Clock() {
            @Override
            public ZoneId getZone() {
                return ZoneOffset.UTC;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        });
        String url = service.authorizeUrl();
        String state = url.substring(url.indexOf("&state=") + 7);

        now.set(Instant.parse("2026-12-18T08:11:00Z"));

        assertEquals(STATE_EXPIRED, assertThrows(IllegalArgumentException.class,
                () -> service.login("code", state, "10.0.0.8", "UA")).getMessage());
        verifyNoInteractions(client, authService);
    }

    @Test
    void unknownStateOrBlankStateIsRejectedWithoutCallingWecom() {
        configured("1000005", REDIRECT, "corp", "secret");

        assertEquals(STATE_EXPIRED, assertThrows(IllegalArgumentException.class,
                () -> service.login("code", "forged", "10.0.0.8", "UA")).getMessage());
        assertThrows(IllegalArgumentException.class, () -> service.login("code", " ", "10.0.0.8", "UA"));

        verifyNoInteractions(client, authService, auditService);
    }

    @Test
    void outOfScopeUnprovisionedDisabledLockedAndAdminAreRejectedWithDistinctMessages() {
        configured("1000005", REDIRECT, "corp", "secret");
        when(client.useridByLoginCode(anyString(), anyString(), anyString())).thenReturn("20001");
        when(client.useridByLoginCode(anyString(), anyString(), eq("openid"))).thenReturn(null);

        assertRejected("openid", null, "当前企业微信账号不在应用范围，尚未开通 WorkHub，请联系运维", "wecom:unknown");
        assertRejected("missing", null, "企业微信账号尚未开通 WorkHub，请联系运维", "20001");
        SysUserEntity deleted = user("20001", "ACTIVE");
        deleted.setDeleted(true);
        assertRejected("deleted", deleted, "企业微信账号尚未开通 WorkHub，请联系运维", "20001");
        assertRejected("disabled", user("20001", "DISABLED"), "账号已停用，请联系运维", "user-20001");
        SysUserEntity locked = user("20001", "ACTIVE");
        locked.setLockedUntil(LocalDateTime.now().plusMinutes(5));
        assertRejected("locked", locked, "账号已锁定，请稍后再试", "user-20001");
        assertRejected("admin", user("20001", "ACTIVE", "admin"), "内置管理员不支持企业微信登录", "admin");
        verifyNoInteractions(authService);
    }

    @Test
    void successfulLoginDelegatesToTheSharedLoginCompletion() {
        configured("1000005", REDIRECT, "corp", "secret");
        when(client.useridByLoginCode("corp", "secret", "code")).thenReturn("20001");
        SysUserEntity user = user("20001", "ACTIVE");
        when(userMapper.findByWecomUserid("20001")).thenReturn(user);
        LoginResponse expected = new LoginResponse("token", "yinjun", "尹军", null, false, List.of("NORMAL_USER"), List.of(), List.of());
        when(authService.completeLogin(user, "10.0.0.8", "UA", "企业微信扫码登录成功")).thenReturn(expected);

        assertEquals(expected, service.login("code", freshState(), "10.0.0.8", "UA"));
    }

    @Test
    void loginGroupCanCarryItsOwnCredentialOtherwiseTheDirectoryOneIsUsed() {
        when(settings.findPlainValue("wecom.login", "agentId")).thenReturn("1000005");
        when(settings.findPlainValue("wecom.login", "redirectUrl")).thenReturn(REDIRECT);
        when(settings.findPlainValue("wecom.login", "corpId")).thenReturn("login-corp");
        when(settings.requireSecretValue("wecom.login", "secret")).thenReturn("login-secret");
        when(client.useridByLoginCode("login-corp", "login-secret", "code")).thenReturn("20001");
        SysUserEntity user = user("20001", "ACTIVE");
        when(userMapper.findByWecomUserid("20001")).thenReturn(user);

        service.login("code", freshState(), "10.0.0.8", "UA");

        verify(credentialSource, never()).findCredential();
        verify(authService).completeLogin(user, "10.0.0.8", "UA", "企业微信扫码登录成功");
    }

    private void assertRejected(String code, SysUserEntity user, String message, String loggedUserName) {
        when(userMapper.findByWecomUserid("20001")).thenReturn(user);

        assertEquals(message, assertThrows(IllegalArgumentException.class,
                () -> service.login(code, freshState(), "10.0.0.8", "UA")).getMessage());

        verify(auditService, atLeast(1)).login(loggedUserName, "FAILED", message, "10.0.0.8", "UA");
    }

    private String freshState() {
        String url = service.authorizeUrl();
        return url.substring(url.indexOf("&state=") + 7);
    }

    private void configured(String agentId, String redirectUrl, String corpId, String secret) {
        when(settings.findPlainValue("wecom.login", "agentId")).thenReturn(agentId);
        when(settings.findPlainValue("wecom.login", "redirectUrl")).thenReturn(redirectUrl);
        when(credentialSource.findCredential()).thenReturn(new WecomUserLinkService.Credential(corpId, secret));
    }

    private static SysUserEntity user(String userid, String status) {
        return user(userid, status, "user-" + userid);
    }

    private static SysUserEntity user(String userid, String status, String userName) {
        SysUserEntity user = new SysUserEntity();
        user.setId(7L);
        user.setUserName(userName);
        user.setDisplayName("尹军");
        user.setWecomUserid(userid);
        user.setStatus(status);
        user.setDeleted(false);
        return user;
    }
}
