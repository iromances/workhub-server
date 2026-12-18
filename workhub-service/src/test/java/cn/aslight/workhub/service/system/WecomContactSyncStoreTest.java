package cn.aslight.workhub.service.system;

import cn.aslight.workhub.dao.system.SysUserMapper;
import cn.aslight.workhub.dao.system.SysUserRoleMapper;
import cn.aslight.workhub.dao.system.WecomContactMapper;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.model.system.WecomDepartmentEntity;
import cn.aslight.workhub.model.system.WecomMemberEntity;
import cn.aslight.workhub.model.system.WecomSyncResponse;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** REQ-1c3cc2f0：同步计划的落库：镜像表、自动建号、停用和对应审计。 */
class WecomContactSyncStoreTest {

    private final WecomContactMapper contactMapper = mock(WecomContactMapper.class);
    private final SysUserMapper userMapper = mock(SysUserMapper.class);
    private final SysUserRoleMapper userRoleMapper = mock(SysUserRoleMapper.class);
    private final PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
    private final SystemAuditService auditService = mock(SystemAuditService.class);
    private final WecomContactSyncStore store = new WecomContactSyncStore(
            contactMapper, userMapper, userRoleMapper, passwordEncoder, auditService);

    @Test
    void applyWritesTheMirrorCreatesAccountsAndDisablesWithAudit() {
        when(userMapper.insert(any(SysUserEntity.class))).thenAnswer(invocation -> {
            invocation.<SysUserEntity>getArgument(0).setId(100L);
            return 1;
        });
        when(passwordEncoder.encode(anyString())).thenReturn("unusable-hash");
        SysUserEntity leaving = account(9L, "user9", "ACTIVE", "user9");
        when(userMapper.findById(9L)).thenReturn(leaving);
        SyncPlan plan = plan(true, false);

        store.apply(plan);

        verify(contactMapper).insertDepartment(plan.newDepartments().getFirst());
        verify(contactMapper).updateDepartment(plan.changedDepartments().getFirst());
        verify(contactMapper).insertMember(plan.newMembers().getFirst());
        verify(contactMapper).updateMember(plan.changedMembers().getFirst());
        verify(contactMapper).deleteMemberDepartments("20001");
        verify(contactMapper).insertMemberDepartments("20001", List.of(1L, 2L));
        verify(contactMapper).deleteMemberDepartments("20002");
        verify(contactMapper, never()).insertMemberDepartments(eq("20002"), any());
        verify(contactMapper).markMembersLeft(List.of("20099"));

        ArgumentCaptor<SysUserEntity> created = ArgumentCaptor.forClass(SysUserEntity.class);
        verify(userMapper).insert(created.capture());
        assertEquals("w20001", created.getValue().getUserName());
        assertEquals("王五", created.getValue().getDisplayName());
        assertEquals("20001", created.getValue().getWecomUserid());
        assertEquals("ACTIVE", created.getValue().getStatus());
        assertEquals(Boolean.FALSE, created.getValue().getMustChangePassword());
        assertEquals("unusable-hash", created.getValue().getPasswordHash());
        verify(passwordEncoder, times(1)).encode(anyString());
        verify(userRoleMapper).insertUserRoles(100L, List.of(8L));
        verify(auditService).operation("wecom-sync", "system:user:manage", "CREATE", "SYS_USER", "100", null,
                "来源=企业微信通讯录同步\n昵称=王五\n企业微信用户 ID=20001\n状态=启用", "SUCCESS", null, null);

        verify(userMapper).updateStatus(9L, "DISABLED");
        verify(auditService).operation("wecom-sync", "system:user:manage", "STATUS", "SYS_USER", "9",
                "状态=启用", "状态=停用", "SUCCESS", null, null);
    }

    @Test
    void guardSkipsDisablingAndOnlyEnabledNonAdminAccountsAreDisabled() {
        store.apply(plan(false, true));
        verify(userMapper, never()).findById(any());

        when(userMapper.findById(9L)).thenReturn(null);
        store.apply(plan(false, false));
        when(userMapper.findById(9L)).thenReturn(account(9L, "user9", "DISABLED", "20099"));
        store.apply(plan(false, false));
        when(userMapper.findById(9L)).thenReturn(account(9L, "admin", "ACTIVE", "20099"));
        store.apply(plan(false, false));
        verify(userMapper, never()).updateStatus(any(), any());

        when(userMapper.findById(9L)).thenReturn(account(9L, "user9", "ACTIVE", "20099"));
        store.apply(plan(false, false));
        verify(userMapper).updateStatus(9L, "DISABLED");
    }

    @Test
    void userNameTakenAtApplyTimeFailsTheRun() {
        when(passwordEncoder.encode(anyString())).thenReturn("unusable-hash");
        when(userMapper.findByUserName("w20001")).thenReturn(account(55L, "w20001", "DISABLED", null));

        assertThrows(IllegalStateException.class, () -> store.apply(plan(true, false)));

        verify(userMapper, never()).insert(any(SysUserEntity.class));
        verify(auditService, never()).operation(any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    /** 建号开关：withCreate；guarded：是否触发保护线。停用名单固定是 id=9、状态随 guarded。 */
    private SyncPlan plan(boolean withCreate, boolean guarded) {
        WecomDepartmentEntity newDepartment = new WecomDepartmentEntity();
        newDepartment.setId(1L);
        WecomDepartmentEntity changedDepartment = new WecomDepartmentEntity();
        changedDepartment.setId(2L);
        WecomMemberEntity newMember = new WecomMemberEntity();
        newMember.setWecomUserid("20001");
        WecomMemberEntity changedMember = new WecomMemberEntity();
        changedMember.setWecomUserid("20002");
        return new SyncPlan(
                List.of(newDepartment), List.of(changedDepartment), List.of(newMember), List.of(changedMember),
                List.of("20001", "20002"), Map.of("20001", List.of(1L, 2L)), List.of("20099"),
                List.of(new WecomContactSyncStore.Disable(9L, "20099")),
                withCreate ? List.of(new WecomContactSyncStore.NewAccount("20001", "王五", "w20001")) : List.of(),
                List.of(), List.<WecomSyncResponse.Preview>of(), 8L, 10, guarded, 2, 5, List.of());
    }

    private static SysUserEntity account(Long id, String userName, String status, String wecomUserid) {
        SysUserEntity account = new SysUserEntity();
        account.setId(id);
        account.setUserName(userName);
        account.setStatus(status);
        account.setWecomUserid(wecomUserid);
        account.setDeleted(false);
        return account;
    }
}
