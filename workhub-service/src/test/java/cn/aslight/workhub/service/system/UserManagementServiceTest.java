package cn.aslight.workhub.service.system;

import cn.aslight.workhub.dao.system.SysRoleMapper;
import cn.aslight.workhub.dao.system.SysUserMapper;
import cn.aslight.workhub.dao.system.SysUserRoleMapper;
import cn.aslight.workhub.dao.system.WecomContactMapper;
import cn.aslight.workhub.model.system.SysRoleEntity;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.model.system.SysUserPasswordRequest;
import cn.aslight.workhub.model.system.SysUserResponse;
import cn.aslight.workhub.model.system.SysUserRoleCode;
import cn.aslight.workhub.model.system.SysUserRoleRequest;
import cn.aslight.workhub.model.system.SysUserSaveRequest;
import cn.aslight.workhub.model.system.SysUserStatusRequest;
import cn.aslight.workhub.model.system.WecomMemberDepartmentRow;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class UserManagementServiceTest {

    private static final String MANAGE = "system:user:manage";
    private static final String USER = "SYS_USER";

    private final SysUserMapper userMapper = mock(SysUserMapper.class);
    private final SysRoleMapper roleMapper = mock(SysRoleMapper.class);
    private final SysUserRoleMapper userRoleMapper = mock(SysUserRoleMapper.class);
    private final WecomContactMapper wecomContactMapper = mock(WecomContactMapper.class);
    private final PasswordEncoder passwordEncoder = mock(PasswordEncoder.class);
    private final PasswordGenerator passwordGenerator = mock(PasswordGenerator.class);
    private final SystemAuditService auditService = mock(SystemAuditService.class);
    private final WecomUserLinkService wecomUserLinkService = mock(WecomUserLinkService.class);
    private final UserManagementService service = new UserManagementService(userMapper, roleMapper, userRoleMapper,
            wecomContactMapper, passwordEncoder, passwordGenerator, auditService, wecomUserLinkService);

    @Test
    void listQueriesTheRequestedPageAndLoadsRoleCodesInOneBatch() {
        when(userMapper.count("zhang", "ACTIVE", false)).thenReturn(25L);
        when(userMapper.findPage("zhang", "ACTIVE", false, 20, 10)).thenReturn(List.of(user(1L, "zhangsan"), user(2L, "zhangsi")));
        when(userRoleMapper.findRoleCodesByUserIds(List.of(1L, 2L))).thenReturn(List.of(
                new SysUserRoleCode(1L, "DEV"), new SysUserRoleCode(1L, "SUPER_ADMIN")));

        var page = service.list(" zhang ", "ACTIVE", false, 3, 10);

        assertEquals(25L, page.total());
        assertEquals(List.of("zhangsan", "zhangsi"), page.items().stream().map(SysUserResponse::userName).toList());
        assertEquals(List.of("DEV", "SUPER_ADMIN"), page.items().getFirst().roleCodes());
        assertEquals(List.of(), page.items().get(1).roleCodes());
        assertEquals("NONE", page.items().getFirst().wecomActive(), "没有同步到企微成员时为 NONE");
        verify(roleMapper, never()).findByUserId(any());
    }

    @Test
    void listNormalizesPageAndPageSizeAndKeepsTotalForEmptyPage() {
        service.list(null, null, false, 0, 500);
        verify(userMapper).findPage(isNull(), isNull(), eq(false), eq(0), eq(100));

        when(userMapper.count(null, null, true)).thenReturn(25L);
        var page = service.list(null, null, true, 2, 0);
        verify(userMapper).findPage(isNull(), isNull(), eq(true), eq(1), eq(1));
        assertEquals(25L, page.total());
        assertTrue(page.items().isEmpty());
        verify(userRoleMapper, never()).findRoleCodesByUserIds(any());
        verify(wecomContactMapper, never()).findMembersWithDepartments(any());
    }

    @Test
    void listShowsDepartmentAndPositionOfTheLinkedWecomMember() {
        when(userMapper.count(null, null, false)).thenReturn(2L);
        SysUserEntity linked = user(1L, "zhangsan");
        linked.setWecomUserid("20163");
        SysUserEntity left = user(2L, "lisi");
        left.setWecomUserid("20164");
        when(userMapper.findPage(null, null, false, 0, 20)).thenReturn(List.of(linked, left));
        WecomMemberDepartmentRow leftRow = row("20164", null, 0);
        leftRow.setActive(false);
        when(wecomContactMapper.findMembersWithDepartments(List.of("20163", "20164"))).thenReturn(List.of(
                row("20163", "平台组", 1), row("20163", "研发中心", 2), leftRow));

        var page = service.list(null, null, false, 1, 20);

        SysUserResponse first = page.items().getFirst();
        assertEquals(List.of("平台组", "研发中心"), first.departmentNames(), "按联查顺序（排序值、部门ID）列出");
        assertEquals("工程师", first.position());
        assertEquals("ACTIVE", first.wecomActive());
        assertEquals(List.of(), page.items().get(1).departmentNames());
        assertEquals("LEFT", page.items().get(1).wecomActive());
    }

    @Test
    void wecomCandidatesRequireExactlyOneActiveMember() {
        when(userMapper.findById(7L)).thenReturn(user(7L, "zhangsan"));
        when(wecomContactMapper.findActiveMemberWithDepartments("zhangsan")).thenReturn(List.of(row("20163", "研发中心", 1)));
        assertEquals("20163", service.wecomCandidates(7L).getFirst().userid());

        when(wecomContactMapper.findActiveMemberWithDepartments("zhangsan")).thenReturn(List.of());
        when(wecomContactMapper.findActiveMembersByNameWithDepartments("张三")).thenReturn(List.of(
                row("20163", "研发中心", 1), row("20164", "平台组", 1)));
        assertTrue(service.wecomCandidates(7L).isEmpty(), "重名时不给候选");

        SysUserEntity linked = user(7L, "zhangsan");
        linked.setWecomUserid("20163");
        when(userMapper.findById(7L)).thenReturn(linked);
        assertTrue(service.wecomCandidates(7L).isEmpty(), "已关联的账号不再给候选");

        when(userMapper.findById(1L)).thenReturn(user(1L, "admin"));
        assertTrue(service.wecomCandidates(1L).isEmpty(), "内置管理员不参与");
        verify(wecomContactMapper, never()).findActiveMemberWithDepartments("admin");
    }

    private static WecomMemberDepartmentRow row(String userid, String departmentName, int sortOrder) {
        WecomMemberDepartmentRow row = new WecomMemberDepartmentRow();
        row.setWecomUserid(userid);
        row.setName("张三");
        row.setPosition("工程师");
        row.setActive(true);
        row.setDepartmentName(departmentName);
        row.setDepartmentSortOrder(sortOrder);
        return row;
    }

    @Test
    void createRecordsInitialAccountValuesWithoutPassword() {
        when(userMapper.insert(any(SysUserEntity.class))).thenAnswer(invocation -> {
            invocation.<SysUserEntity>getArgument(0).setId(7L);
            return 1;
        });
        when(passwordGenerator.generate()).thenReturn("OneTimePass12");
        when(passwordEncoder.encode("OneTimePass12")).thenReturn("hashed-initial");

        var response = service.create(save("张三", "zhangsan@corp.com", "13800138000", null, "ACTIVE"), "admin", "10.0.0.8");

        assertEquals("OneTimePass12", response.initialPassword());
        var snapshots = auditSnapshots("CREATE");
        assertNull(snapshots[0]);
        assertEquals("""
                昵称=张三
                邮箱=zhangsan@corp.com
                手机号=13800138000
                企业微信用户 ID=空
                头像=空
                状态=启用""", snapshots[1]);
        verify(wecomUserLinkService).requireAvailable(isNull(), isNull());
    }

    @Test
    void createStopsWhenWecomUseridIsTakenByAnotherAccount() {
        doThrow(new IllegalArgumentException("企业微信用户 zhangsan 已关联账号 other"))
                .when(wecomUserLinkService).requireAvailable("zhangsan", null);

        var error = assertThrows(IllegalArgumentException.class,
                () -> service.create(save("张三", null, null, "zhangsan", "ACTIVE"), "admin", "10.0.0.8"));

        assertEquals("企业微信用户 zhangsan 已关联账号 other", error.getMessage());
        verify(userMapper, never()).insert(any());
        verifyNoInteractions(auditService);
    }

    @Test
    void duplicateKeyFromConcurrentWriteBecomesReadableMessage() {
        when(userMapper.insert(any(SysUserEntity.class))).thenThrow(new DuplicateKeyException(
                "Duplicate entry 'u1' for key 'sys_user.uk_sys_user_wecom_userid'"));
        var wecom = assertThrows(IllegalArgumentException.class,
                () -> service.create(save("张三", null, null, "u1", "ACTIVE"), "admin", "10.0.0.8"));
        assertEquals("企业微信用户已被其他账号关联，请刷新后重试", wecom.getMessage());

        when(userMapper.insert(any(SysUserEntity.class))).thenThrow(new DuplicateKeyException(
                "Duplicate entry 'zhangsan' for key 'sys_user.uk_sys_user_user_name'"));
        var name = assertThrows(IllegalArgumentException.class,
                () -> service.create(save("张三", null, null, null, "ACTIVE"), "admin", "10.0.0.8"));
        assertEquals("用户名已存在，请刷新后重试", name.getMessage());
    }

    @Test
    void updateRecordsOnlyChangedFields() {
        when(userMapper.findById(7L)).thenReturn(user(7L, "zhangsan"));

        service.update(7L, save("张三", "new@corp.com", "13800138000", null, "DISABLED"), "admin", "10.0.0.8");

        verify(userMapper).update(any(SysUserEntity.class));
        var snapshots = auditSnapshots("UPDATE");
        assertEquals("邮箱=old@corp.com\n状态=启用", snapshots[0]);
        assertEquals("邮箱=new@corp.com\n状态=停用", snapshots[1]);
    }

    @Test
    void updateWithoutChangesWritesNothing() {
        when(userMapper.findById(7L)).thenReturn(user(7L, "zhangsan"));

        var response = service.update(7L, save("张三", "old@corp.com", "13800138000", null, "ACTIVE"), "admin", "10.0.0.8");

        assertEquals("zhangsan", response.userName());
        verify(userMapper, never()).update(any());
        verifyNoInteractions(auditService);
        verify(wecomUserLinkService, never()).requireAvailable(any(), any());
    }

    @Test
    void statusIsComparedByRawValueAndOnlyLabelledForDisplay() {
        SysUserEntity locked = user(7L, "zhangsan");
        locked.setStatus("DISABLED");
        when(userMapper.findById(7L)).thenReturn(locked);

        service.update(7L, save("张三", "old@corp.com", "13800138000", null, "LOCKED"), "admin", "10.0.0.8");

        verify(userMapper).update(any(SysUserEntity.class));
        var snapshots = auditSnapshots("UPDATE");
        assertEquals("状态=停用", snapshots[0]);
        assertEquals("状态=停用", snapshots[1]);
    }

    @Test
    void statusChangeRecordsTheTransition() {
        when(userMapper.findById(7L)).thenReturn(user(7L, "zhangsan"));

        service.updateStatus(7L, status("DISABLED"), "admin", "10.0.0.8");

        verify(userMapper).updateStatus(7L, "DISABLED");
        var snapshots = auditSnapshots("STATUS");
        assertEquals("状态=启用", snapshots[0]);
        assertEquals("状态=停用", snapshots[1]);

        service.updateStatus(7L, status("ACTIVE"), "admin", "10.0.0.8");
        verify(userMapper, times(1)).updateStatus(any(), any());
    }

    @Test
    void unchangedStatusIsIgnoredAndBuiltInAdminIsStillProtected() {
        when(userMapper.findById(7L)).thenReturn(user(7L, "zhangsan"));

        service.updateStatus(7L, status("ACTIVE"), "admin", "10.0.0.8");

        verify(userMapper, never()).updateStatus(any(), any());
        verifyNoInteractions(auditService);

        when(userMapper.findById(1L)).thenReturn(user(1L, "admin"));
        var error = assertThrows(IllegalArgumentException.class,
                () -> service.updateStatus(1L, status("DISABLED"), "admin", "10.0.0.8"));
        assertEquals("不能停用内置管理员账号", error.getMessage());
    }

    @Test
    void roleChangeRecordsBeforeAndAfterAndUnchangedSetIsIgnored() {
        when(userMapper.findById(7L)).thenReturn(user(7L, "zhangsan"));
        when(roleMapper.findByUserId(7L)).thenReturn(List.of(role(1L, "SUPER_ADMIN"), role(2L, "DEV")));
        when(roleMapper.findById(2L)).thenReturn(role(2L, "DEV"));
        when(userRoleMapper.countOtherActiveSuperAdmins(7L)).thenReturn(1);
        when(userRoleMapper.findRoleIdsByUserId(7L)).thenReturn(List.of(2L));

        service.updateRoles(7L, roles(2L), "admin", "10.0.0.8");

        verify(userRoleMapper).deleteByUserId(7L);
        verify(userRoleMapper).insertUserRoles(7L, List.of(2L));
        var snapshots = auditSnapshots("ASSIGN_ROLE");
        assertEquals("角色=SUPER_ADMIN, DEV", snapshots[0]);
        assertEquals("角色=DEV", snapshots[1]);

        when(roleMapper.findById(1L)).thenReturn(role(1L, "SUPER_ADMIN"));
        service.updateRoles(7L, roles(2L, 1L, 2L), "admin", "10.0.0.8");
        verify(userRoleMapper, times(1)).deleteByUserId(7L);
    }

    @Test
    void lastSuperAdminCannotBeRemoved() {
        when(userMapper.findById(7L)).thenReturn(user(7L, "zhangsan"));
        when(roleMapper.findByUserId(7L)).thenReturn(List.of(role(1L, "SUPER_ADMIN")));
        when(userRoleMapper.countOtherActiveSuperAdmins(7L)).thenReturn(0);

        var error = assertThrows(IllegalArgumentException.class,
                () -> service.updateRoles(7L, roles(), "admin", "10.0.0.8"));

        assertEquals("不能移除最后一个超级管理员", error.getMessage());
        verify(userRoleMapper, never()).deleteByUserId(any());
    }

    @Test
    void changePasswordAppliesLengthRuleAndDefaultsToForcedChange() {
        when(userMapper.findById(7L)).thenReturn(user(7L, "zhangsan"));

        var shortPassword = new SysUserPasswordRequest();
        shortPassword.setNewPassword("short");
        var error = assertThrows(IllegalArgumentException.class,
                () -> service.changePassword(7L, shortPassword, "admin", "10.0.0.8"));
        assertEquals("新密码至少 8 位", error.getMessage());
        verify(userMapper, never()).updatePassword(any(), any(), anyBoolean());
        verifyNoInteractions(auditService);

        when(passwordEncoder.encode("Abcdefgh123")).thenReturn("hashed-new");
        var request = new SysUserPasswordRequest();
        request.setNewPassword("Abcdefgh123");
        service.changePassword(7L, request, "admin", "10.0.0.8");
        verify(userMapper).updatePassword(7L, "hashed-new", true);
        var snapshots = auditSnapshots("UPDATE_PASSWORD");
        assertNull(snapshots[0]);
        assertEquals("管理员修改账号密码", snapshots[1]);

        request.setMustChangePassword(false);
        service.changePassword(7L, request, "admin", "10.0.0.8");
        verify(userMapper).updatePassword(7L, "hashed-new", false);
    }

    private String[] auditSnapshots(String actionType) {
        ArgumentCaptor<String> before = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> after = ArgumentCaptor.forClass(String.class);
        verify(auditService).operation(eq("admin"), eq(MANAGE), eq(actionType), eq(USER), eq("7"),
                before.capture(), after.capture(), eq("SUCCESS"), isNull(), eq("10.0.0.8"));
        return new String[] {before.getValue(), after.getValue()};
    }

    private static SysUserEntity user(Long id, String userName) {
        SysUserEntity user = new SysUserEntity();
        user.setId(id);
        user.setUserName(userName);
        user.setDisplayName("张三");
        user.setEmail("old@corp.com");
        user.setMobile("13800138000");
        user.setStatus("ACTIVE");
        return user;
    }

    private static SysUserSaveRequest save(String displayName, String email, String mobile, String wecomUserid, String status) {
        SysUserSaveRequest request = new SysUserSaveRequest();
        request.setUserName("zhangsan");
        request.setDisplayName(displayName);
        request.setEmail(email);
        request.setMobile(mobile);
        request.setWecomUserid(wecomUserid);
        request.setStatus(status);
        return request;
    }

    private static SysUserStatusRequest status(String status) {
        SysUserStatusRequest request = new SysUserStatusRequest();
        request.setStatus(status);
        return request;
    }

    private static SysUserRoleRequest roles(Long... roleIds) {
        SysUserRoleRequest request = new SysUserRoleRequest();
        request.setRoleIds(List.of(roleIds));
        return request;
    }

    private static SysRoleEntity role(Long id, String roleCode) {
        SysRoleEntity role = new SysRoleEntity();
        role.setId(id);
        role.setRoleCode(roleCode);
        return role;
    }
}
