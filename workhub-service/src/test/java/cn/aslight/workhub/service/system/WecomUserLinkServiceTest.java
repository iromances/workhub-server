package cn.aslight.workhub.service.system;

import cn.aslight.workhub.dao.system.SysUserMapper;
import cn.aslight.workhub.integration.wecom.WecomContactClient;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.model.system.WecomLinkResponse;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class WecomUserLinkServiceTest {

    private static final String GROUP = "wecom.contact";
    private static final String APPROVAL_GROUP = "wecom.approval";
    private static final String MOBILE = "13800138000";

    private final SysConfigService settings = mock(SysConfigService.class);
    private final WecomContactClient client = mock(WecomContactClient.class);
    private final SysUserMapper userMapper = mock(SysUserMapper.class);
    private final WecomUserLinkService service = new WecomUserLinkService(settings, client, userMapper);

    @Test
    void mobileMatchStopsAfterOneCall() {
        configured();
        when(client.useridByMobile("corp", "secret", MOBILE)).thenReturn("zhangsan");

        WecomLinkResponse result = service.resolve(null, " 13800138000 ", "zhangsan@corp.com");

        assertEquals("LINKED", result.status());
        assertEquals("zhangsan", result.userid());
        assertNull(result.message());
        verify(client, never()).useridByEmail(anyString(), anyString(), anyString(), anyInt());
    }

    @Test
    void emailFallsBackFromEnterpriseToPersonalMailbox() {
        configured();
        when(client.useridByEmail("corp", "secret", "a@b.com", 1)).thenReturn(null);
        when(client.useridByEmail("corp", "secret", "a@b.com", 2)).thenReturn("lisi");

        WecomLinkResponse result = service.resolve(null, null, " a@b.com ");

        assertEquals("LINKED", result.status());
        assertEquals("lisi", result.userid());
        verify(client, never()).useridByMobile(anyString(), anyString(), anyString());
    }

    @Test
    void unmatchedIsReportedAsNotFoundNotAnError() {
        configured();
        when(client.useridByMobile("corp", "secret", MOBILE)).thenReturn(null);
        when(client.useridByEmail("corp", "secret", "a@b.com", 1)).thenReturn(null);
        when(client.useridByEmail("corp", "secret", "a@b.com", 2)).thenReturn(null);

        WecomLinkResponse result = service.resolve(null, MOBILE, "a@b.com");

        assertEquals("NOT_FOUND", result.status());
        assertNull(result.userid());
        assertTrue(result.message().contains("未找到"));
        verify(userMapper, never()).findByWecomUserid(any());
    }

    @Test
    void blankInputsAreSkippedWithoutReadingConfiguration() {
        WecomLinkResponse result = service.resolve(null, "  ", "");

        assertEquals("SKIPPED", result.status());
        verifyNoInteractions(settings, client);
    }

    @Test
    void malformedInputsAreRejectedBeforeAnyWecomCall() {
        var mobile = assertThrows(IllegalArgumentException.class, () -> service.resolve(null, "138-0013-8000", null));
        assertEquals("手机号格式不正确，无法匹配企业微信用户", mobile.getMessage());
        var email = assertThrows(IllegalArgumentException.class, () -> service.resolve(null, null, "a@b"));
        assertEquals("邮箱格式不正确，无法匹配企业微信用户", email.getMessage());
        verifyNoInteractions(settings, client);
    }

    @Test
    void missingOrPlainTextCredentialIsReportedAsNotConfigured() {
        assertNotConfigured();

        when(settings.findPlainValue(GROUP, "corpId")).thenReturn("corp");
        when(settings.requireSecretValue(GROUP, "secret"))
                .thenThrow(new IllegalArgumentException("密钥配置不存在、未启用或不是加密类型：wecom.contact.secret"));
        when(settings.findPlainValue(APPROVAL_GROUP, "corpId")).thenReturn("acorp");
        when(settings.requireSecretValue(APPROVAL_GROUP, "secret"))
                .thenThrow(new IllegalArgumentException("密钥配置不存在、未启用或不是加密类型：wecom.approval.secret"));

        assertNotConfigured();
        verifyNoInteractions(client);
    }

    @Test
    void approvalCredentialIsReusedWhenTheContactGroupIsNotConfigured() {
        when(settings.findPlainValue(APPROVAL_GROUP, "corpId")).thenReturn(" acorp ");
        when(settings.requireSecretValue(APPROVAL_GROUP, "secret")).thenReturn("asecret");
        when(client.useridByMobile("acorp", "asecret", MOBILE)).thenReturn("wangwu");

        WecomLinkResponse result = service.resolve(null, MOBILE, null);

        assertEquals("LINKED", result.status());
        assertEquals("wangwu", result.userid());
    }

    @Test
    void contactGroupTakesPrecedenceAndTheApprovalGroupIsNotRead() {
        configured();

        service.resolve(null, MOBILE, null);

        verify(client).useridByMobile("corp", "secret", MOBILE);
        verify(settings, never()).findPlainValue(APPROVAL_GROUP, "corpId");
        verify(settings, never()).requireSecretValue(APPROVAL_GROUP, "secret");
    }

    @Test
    void useridTakenByAnotherAccountIsRejectedButOwnUseridPasses() {
        configured();
        when(client.useridByMobile("corp", "secret", MOBILE)).thenReturn("zhangsan");
        when(userMapper.findByWecomUserid("zhangsan")).thenReturn(owner(9L, "other"));

        var error = assertThrows(IllegalArgumentException.class, () -> service.resolve(7L, MOBILE, null));
        assertEquals("企业微信用户 zhangsan 已关联账号 other", error.getMessage());
        var anonymous = assertThrows(IllegalArgumentException.class, () -> service.resolve(null, MOBILE, null));
        assertEquals("企业微信用户 zhangsan 已关联账号 other", anonymous.getMessage());

        when(userMapper.findByWecomUserid("zhangsan")).thenReturn(owner(7L, "zhangsan"));
        assertEquals("LINKED", service.resolve(7L, MOBILE, null).status());
    }

    @Test
    void occupancyCheckIgnoresBlankUserid() {
        configured();

        assertDoesNotThrow(() -> service.requireAvailable(null, 7L));
        assertDoesNotThrow(() -> service.requireAvailable("free", 7L));
        verify(userMapper, never()).findByWecomUserid(null);
    }

    @Test
    void readOnlyProfilesRecheckLocalBindingsAndOnlyReturnRequestedEmployedMembers() {
        configured();
        when(userMapper.findLinkedUseridsWithoutMirror(List.of(1L, 2L))).thenReturn(List.of("u1", "u2"));
        when(userMapper.findLinkedUseridsWithoutMirror(List.of(1L))).thenReturn(List.of("u1"), List.of());
        when(client.departments("corp", "secret")).thenReturn(List.of(
                new WecomContactClient.Department(1L, "研发", null, 20),
                new WecomContactClient.Department(2L, "平台组", 1L, 10)));
        when(client.members("corp", "secret")).thenReturn(List.of(
                new WecomContactClient.Member("u1", "张三", "工程师", 1, 1L, List.of(2L, 2L)),
                new WecomContactClient.Member("u2", "李四", null, 5, 2L, List.of(2L)),
                new WecomContactClient.Member("other", "其他成员", null, 1, 1L, List.of(1L))));

        var result = service.linkedProfiles(List.of(1L, 2L));
        assertEquals(1, result.size());
        assertEquals("u1", result.getFirst().userid());
        assertEquals("工程师", result.getFirst().position());
        assertEquals(List.of("平台组", "研发"), result.getFirst().departmentNames());
        assertEquals(result, service.linkedProfiles(List.of(1L)));
        assertTrue(service.linkedProfiles(List.of(1L)).isEmpty(), "解绑后不复用原人员资料");
        verify(client).members("corp", "secret");
        verify(client).departments("corp", "secret");

        when(settings.requireSecretValue(GROUP, "secret")).thenReturn("new");
        assertTrue(service.linkedProfiles(List.of(1L, 2L)).isEmpty(), "凭据变化后不沿用原应用可见范围");
        verify(client).members("corp", "new");
    }

    @Test
    void noUnrestrictedDirectoryLookupWhenPageIsInvalidOrHasNoBindings() {
        assertThrows(IllegalArgumentException.class, () -> service.linkedProfiles(Collections.nCopies(101, 1L)));
        assertThrows(IllegalArgumentException.class, () -> service.linkedProfiles(List.of(0L)));
        assertTrue(service.linkedProfiles(List.of()).isEmpty());
        assertTrue(service.linkedProfiles(List.of(8L)).isEmpty());
        verifyNoInteractions(client, settings);
        when(userMapper.findLinkedUseridsWithoutMirror(List.of(8L))).thenReturn(List.of("u8"));
        assertTrue(service.linkedProfiles(List.of(8L)).isEmpty(), "无可用凭据时只展示绑定");
        verifyNoInteractions(client);
    }

    private void assertNotConfigured() {
        var error = assertThrows(IllegalArgumentException.class, () -> service.resolve(null, MOBILE, null));
        assertTrue(error.getMessage().contains("未配置企微通讯录凭据"));
        assertTrue(error.getMessage().contains("wecom.contact"));
        assertTrue(error.getMessage().contains("wecom.approval"));
        assertNull(error.getCause());
    }

    private void configured() {
        when(settings.findPlainValue(GROUP, "corpId")).thenReturn("corp");
        when(settings.requireSecretValue(GROUP, "secret")).thenReturn("secret");
    }

    private static SysUserEntity owner(Long id, String userName) {
        SysUserEntity owner = new SysUserEntity();
        owner.setId(id);
        owner.setUserName(userName);
        return owner;
    }
}
