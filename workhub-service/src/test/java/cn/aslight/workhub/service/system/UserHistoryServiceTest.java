package cn.aslight.workhub.service.system;

import cn.aslight.workhub.dao.system.SysAuditMapper;
import cn.aslight.workhub.dao.system.SysUserMapper;
import cn.aslight.workhub.model.system.SysPageResponse;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.model.system.SysUserHistoryResponse;
import cn.aslight.workhub.model.system.SysUserHistoryRow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class UserHistoryServiceTest {

    private final SysUserMapper userMapper = mock(SysUserMapper.class);
    private final SysAuditMapper auditMapper = mock(SysAuditMapper.class);
    private final UserHistoryService service = new UserHistoryService(userMapper, auditMapper);

    @BeforeEach
    void existingAccount() {
        SysUserEntity user = new SysUserEntity();
        user.setId(7L);
        user.setUserName("zhangsan");
        when(userMapper.findById(7L)).thenReturn(user);
    }

    @Test
    void missingAccountAndUnknownCategoryAreRejected() {
        var missing = assertThrows(IllegalArgumentException.class, () -> service.history(8L, "ALL", 1, 20));
        assertEquals("账号不存在", missing.getMessage());
        var category = assertThrows(IllegalArgumentException.class, () -> service.history(7L, "ABC", 1, 20));
        assertEquals("账号历史类型无效", category.getMessage());
        verify(auditMapper, never()).countUserHistory(anyString(), anyString(), anyBoolean(), anyBoolean(), anyString());
    }

    @Test
    void categoryDecidesWhichLogsAreQueried() {
        service.history(7L, null, 1, 20);
        verify(auditMapper).countUserHistory("zhangsan", "7", true, true, "ALL");
        service.history(7L, "login", 1, 20);
        verify(auditMapper).countUserHistory("zhangsan", "7", true, false, "LOGIN");
        service.history(7L, "status", 1, 20);
        verify(auditMapper).countUserHistory("zhangsan", "7", false, true, "STATUS");
        service.history(7L, "password", 1, 20);
        verify(auditMapper).countUserHistory("zhangsan", "7", false, true, "PASSWORD");
    }

    @Test
    void pageBeyondLastRowSkipsTheListQuery() {
        when(auditMapper.countUserHistory("zhangsan", "7", true, true, "ALL")).thenReturn(5L);

        SysPageResponse<SysUserHistoryResponse> page = service.history(7L, "ALL", 2, 10);

        assertEquals(5L, page.total());
        assertTrue(page.items().isEmpty());
        verify(auditMapper, never()).findUserHistory(anyString(), anyString(), anyBoolean(), anyBoolean(), anyString(),
                anyInt(), anyInt());

        when(auditMapper.findUserHistory("zhangsan", "7", true, true, "ALL", 2, 2)).thenReturn(List.of());
        service.history(7L, "ALL", 2, 2);
        verify(auditMapper).findUserHistory("zhangsan", "7", true, true, "ALL", 2, 2);
    }

    @Test
    void snapshotsArePairedIntoFieldChanges() {
        SysUserHistoryRow status = row("OPERATION", "STATUS", null, "状态=启用", "状态=停用");
        SysUserHistoryRow roles = row("OPERATION", "ASSIGN_ROLE", null, "角色=SUPER_ADMIN", "角色=SUPER_ADMIN, DEV");
        SysUserHistoryRow email = row("OPERATION", "UPDATE", null, "昵称=Monkey\n邮箱=old@corp.com", "昵称=Monkey\n邮箱=new@corp.com");
        SysUserHistoryRow created = row("OPERATION", "CREATE", null, null, "昵称=张三\n状态=启用");
        when(auditMapper.countUserHistory("zhangsan", "7", true, true, "ALL")).thenReturn(4L);
        when(auditMapper.findUserHistory("zhangsan", "7", true, true, "ALL", 0, 20))
                .thenReturn(List.of(status, roles, email, created));

        List<SysUserHistoryResponse> items = service.history(7L, "ALL", 1, 20).items();

        assertEquals("账号启停", items.get(0).title());
        assertEquals(List.of(new SysUserHistoryResponse.Change("状态", "启用", "停用")), items.get(0).changes());
        assertNull(items.get(0).description());
        assertEquals("ROLE", items.get(1).category());
        assertEquals(new SysUserHistoryResponse.Change("角色", "SUPER_ADMIN", "SUPER_ADMIN, DEV"), items.get(1).changes().getFirst());
        assertEquals(2, items.get(2).changes().size());
        assertEquals("张三", items.get(3).changes().getFirst().after());
        assertNull(items.get(3).changes().getFirst().before());
    }

    @Test
    void legacyDescriptionsAndLoginFailuresFallBackToDescription() {
        SysUserHistoryRow legacy = row("OPERATION", "UPDATE", null, null, "更新账号 zhangsan");
        SysUserHistoryRow failed = row("LOGIN", "LOGIN_FAILED", "密码错误", null, null);
        SysUserHistoryRow success = row("LOGIN", "LOGIN_SUCCESS", null, null, null);
        SysUserHistoryRow avatar = row("OPERATION", "UPLOAD_AVATAR", null, null, "上传个人头像");
        when(auditMapper.countUserHistory("zhangsan", "7", true, true, "ALL")).thenReturn(4L);
        when(auditMapper.findUserHistory("zhangsan", "7", true, true, "ALL", 0, 20))
                .thenReturn(List.of(legacy, failed, success, avatar));

        List<SysUserHistoryResponse> items = service.history(7L, "ALL", 1, 20).items();

        assertEquals("修改账号信息", items.get(0).title());
        assertTrue(items.get(0).changes().isEmpty());
        assertEquals("更新账号 zhangsan", items.get(0).description());
        assertEquals("LOGIN", items.get(1).category());
        assertEquals("登录失败", items.get(1).title());
        assertEquals("密码错误", items.get(1).description());
        assertEquals("登录成功", items.get(2).title());
        assertNull(items.get(2).description());
        assertEquals("上传头像（本人）", items.get(3).title());
        assertEquals("上传个人头像", items.get(3).description());
    }

    @Test
    void passwordRecordsRelyOnTitleBecauseAuditMasksTheDescription() {
        when(auditMapper.countUserHistory("zhangsan", "7", false, true, "PASSWORD")).thenReturn(2L);
        when(auditMapper.findUserHistory("zhangsan", "7", false, true, "PASSWORD", 0, 20)).thenReturn(List.of(
                row("OPERATION", "RESET_PASSWORD", null, null, "重置账号密码***"),
                row("OPERATION", "UPDATE_PASSWORD", null, null, "管理员修改账号密码***")));

        List<SysUserHistoryResponse> items = service.history(7L, "PASSWORD", 1, 20).items();

        assertEquals("PASSWORD", items.getFirst().category());
        assertEquals("重置密码", items.get(0).title());
        assertNull(items.get(0).description());
        assertEquals("管理员修改密码", items.get(1).title());
        assertNull(items.get(1).description());
    }

    private static SysUserHistoryRow row(String kind, String action, String detail, String before, String after) {
        SysUserHistoryRow row = new SysUserHistoryRow();
        row.setKind(kind);
        row.setLogId(1L);
        row.setAction(action);
        row.setOperatorUserName("zhangsan");
        row.setDetail(detail);
        row.setBeforeSnapshot(before);
        row.setAfterSnapshot(after);
        row.setIp("10.0.0.8");
        row.setOccurredAt(LocalDateTime.of(2026, 12, 18, 10, 30));
        return row;
    }
}
