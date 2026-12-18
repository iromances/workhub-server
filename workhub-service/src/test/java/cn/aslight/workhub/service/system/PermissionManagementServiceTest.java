package cn.aslight.workhub.service.system;

import cn.aslight.workhub.dao.system.SysAuditMapper;
import cn.aslight.workhub.dao.system.SysPermissionMapper;
import cn.aslight.workhub.dao.system.SysRoleMapper;
import cn.aslight.workhub.model.system.PermissionMatrixResponse;
import cn.aslight.workhub.model.system.SysPermissionEntity;
import cn.aslight.workhub.model.system.SysPermissionResponse;
import cn.aslight.workhub.model.system.SysPermissionSaveRequest;
import cn.aslight.workhub.model.system.SysPermissionSortRequest;
import cn.aslight.workhub.model.system.SysRoleEntity;
import cn.aslight.workhub.model.system.SysRolePermissionEntity;
import cn.aslight.workhub.model.system.SysRoleUserCount;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.springframework.dao.DuplicateKeyException;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static cn.aslight.workhub.service.system.PermissionRulesTest.migratedMenuNodesPlusButtons;
import static cn.aslight.workhub.service.system.PermissionRulesTest.node;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * REQ-7d8d38e3 T-04、T-05：权限矩阵、单元格授权与菜单按钮维护的服务单测。
 * 授权用内存里的集合模拟 sys_role_permission，断言只写差异。
 */
class PermissionManagementServiceTest {
    private static final long SUPER_ADMIN = 1L;
    private static final long TEST = 19L;

    private final SysPermissionMapper permissionMapper = mock(SysPermissionMapper.class);
    private final SysRoleMapper roleMapper = mock(SysRoleMapper.class);
    private final SystemAuditService auditService = mock(SystemAuditService.class);
    private final Map<Long, Set<String>> grants = new HashMap<>();
    private final List<SysPermissionEntity> permissions = new ArrayList<>(migratedMenuNodesPlusButtons());

    private PermissionManagementService service;

    @BeforeEach
    void setUp() {
        service = new PermissionManagementService(permissionMapper, roleMapper, auditService);
        permissions.add(node("system:permission:manage", "维护菜单与按钮", "BUTTON", "system:permission:view", null, 77, 1));
        permissions.add(node("work-item:manage", "工作项全部操作", "BUTTON", "work-item:view", null, 41, 1));
        when(permissionMapper.findAll(anyBoolean())).thenAnswer(call -> {
            boolean includeDisabled = call.getArgument(0);
            return permissions.stream().filter(entity -> includeDisabled || Boolean.TRUE.equals(entity.getEnabled())).toList();
        });
        when(permissionMapper.findByCode(anyString())).thenAnswer(call -> entity(call.getArgument(0)));
        // 用内存集合模拟表：写语句把字段落到同一个实体上
        when(permissionMapper.insert(any())).thenAnswer(call -> {
            SysPermissionEntity entity = call.getArgument(0);
            entity.setId((long) (permissions.size() + 1000));
            permissions.add(entity);
            return 1;
        });
        when(permissionMapper.update(any())).thenAnswer(call -> {
            SysPermissionEntity next = call.getArgument(0);
            SysPermissionEntity stored = entity(next.getPermissionCode());
            stored.setPermissionName(next.getPermissionName());
            stored.setParentCode(next.getParentCode());
            stored.setRoutePath(next.getRoutePath());
            stored.setVisible(next.getVisible());
            stored.setSortOrder(next.getSortOrder());
            stored.setRemark(next.getRemark());
            return 1;
        });
        when(permissionMapper.updateStatus(anyString(), anyBoolean())).thenAnswer(call -> {
            entity(call.getArgument(0)).setEnabled(call.getArgument(1));
            return 1;
        });
        when(permissionMapper.updateSortOrder(anyString(), anyInt())).thenAnswer(call -> {
            entity(call.getArgument(0)).setSortOrder(call.getArgument(1));
            return 1;
        });
        when(permissionMapper.deleteByCode(anyString())).thenAnswer(call -> permissions.remove(entity(call.getArgument(0))) ? 1 : 0);
        when(permissionMapper.findRoleGrantCodes(anyLong())).thenAnswer(call -> sorted(grants.getOrDefault(call.getArgument(0), Set.of())));
        when(permissionMapper.insertRolePermissions(anyLong(), anyList())).thenAnswer(call -> {
            grants.computeIfAbsent(call.getArgument(0), key -> new LinkedHashSet<>()).addAll(call.<List<String>>getArgument(1));
            return call.<List<String>>getArgument(1).size();
        });
        when(permissionMapper.deleteRolePermission(anyLong(), anyString())).thenAnswer(call ->
                grants.getOrDefault(call.getArgument(0), Set.of()).remove(call.<String>getArgument(1)) ? 1 : 0);
        when(permissionMapper.findPermissionCodesByRoleId(anyLong())).thenAnswer(call -> {
            Set<String> enabled = new TreeSet<>();
            for (SysPermissionEntity entity : permissions) {
                if (Boolean.TRUE.equals(entity.getEnabled()) && grants.getOrDefault(call.<Long>getArgument(0), Set.of()).contains(entity.getPermissionCode())) {
                    enabled.add(entity.getPermissionCode());
                }
            }
            return new ArrayList<>(enabled);
        });
        when(roleMapper.findByIdForUpdate(SUPER_ADMIN)).thenReturn(role(SUPER_ADMIN, "SUPER_ADMIN"));
        when(roleMapper.findByIdForUpdate(TEST)).thenReturn(role(TEST, "TEST"));
        when(roleMapper.findByCode("SUPER_ADMIN")).thenReturn(role(SUPER_ADMIN, "SUPER_ADMIN"));
    }

    // ---------- T-04 单元格授权 ----------

    @Test
    void grantingAButtonAddsItsWithAllAncestors() {
        grants.put(TEST, new LinkedHashSet<>(Set.of("agent:view")));

        List<String> result = service.grantCell(TEST, "intake:record:detail", true, "admin", "127.0.0.1");

        assertEquals(List.of("agent:view", "intake:record:detail", "intake:record:view", "intake:view"), result);
        verify(permissionMapper).insertRolePermissions(TEST, List.of("intake:record:detail", "intake:record:view", "intake:view"));
        verify(permissionMapper, never()).deleteRolePermission(anyLong(), anyString());
        verify(permissionMapper, never()).deleteRolePermissions(anyLong());
        verify(auditService).operation(eq("admin"), eq("system:role:manage"), eq("ASSIGN_PERMISSION"), eq("SYS_ROLE"), eq("19"),
                eq("移除="), eq("新增=intake:record:detail, intake:record:view, intake:view"), eq("SUCCESS"), isNull(), eq("127.0.0.1"));
    }

    @Test
    void revokingAMenuRemovesItsWithAllDescendants() {
        grants.put(TEST, new LinkedHashSet<>(Set.of("intake:view", "intake:record:view", "intake:record:detail",
                "intake:board:view", "legacy:removed:code")));

        List<String> result = service.grantCell(TEST, "intake:record:view", false, "admin", "10.0.0.1");

        assertEquals(List.of("intake:board:view", "intake:view", "legacy:removed:code"), result, "上级与树外的历史编码不动");
        verify(permissionMapper).deleteRolePermission(TEST, "intake:record:detail");
        verify(permissionMapper, never()).deleteRolePermission(TEST, "intake:view");
        verify(permissionMapper, never()).insertRolePermissions(anyLong(), anyList());
        verify(auditService).operation(eq("admin"), eq("system:role:manage"), eq("ASSIGN_PERMISSION"), eq("SYS_ROLE"), eq("19"),
                eq("移除=intake:record:detail, intake:record:view"), eq("新增="), eq("SUCCESS"), isNull(), eq("10.0.0.1"));
    }

    @Test
    void revokingADirectoryClearsTheWholeSubtreeAndAButtonOnlyItself() {
        grants.put(TEST, new LinkedHashSet<>(Set.of("intake:view", "intake:record:view", "intake:record:detail", "intake:board:view", "dashboard:view")));
        assertEquals(List.of("dashboard:view"), service.grantCell(TEST, "intake:view", false, "admin", null), "取消目录移除全部下级");

        grants.put(TEST, new LinkedHashSet<>(Set.of("system:view", "system:role:view", "system:role:create", "system:role:assign-permission")));
        assertEquals(List.of("system:role:assign-permission", "system:role:view", "system:view"),
                service.grantCell(TEST, "system:role:create", false, "admin", null), "取消按钮只移除该按钮");
    }

    @Test
    void repeatedSubmissionChangesNothingAndWritesNoAudit() {
        grants.put(TEST, new LinkedHashSet<>(Set.of("intake:view", "intake:record:view")));

        assertEquals(List.of("intake:record:view", "intake:view"), service.grantCell(TEST, "intake:record:view", true, "admin", null));
        assertEquals(List.of("intake:record:view", "intake:view"), service.grantCell(TEST, "intake:board:view", false, "admin", null),
                "取消一个本来就没有的菜单不改动任何授权");

        verify(permissionMapper, never()).insertRolePermissions(anyLong(), anyList());
        verify(permissionMapper, never()).deleteRolePermission(anyLong(), anyString());
        verifyNoMoreInteractions(auditService);
    }

    @Test
    void auditListsAtMostTwentyCodes() {
        grants.put(TEST, new LinkedHashSet<>());
        SysPermissionEntity many = node("bulk:view", "批量", "MENU", null, "/bulk", 5, 1);
        permissions.add(many);
        List<String> expected = new ArrayList<>(List.of("bulk:view"));
        for (int index = 1; index <= 21; index++) {
            permissions.add(node("bulk:button-" + index, "按钮" + index, "BUTTON", "bulk:view", null, index, 1));
            expected.add("bulk:button-" + index);
        }
        List<String> grantedCodes = new ArrayList<>(List.of("bulk:view"));
        for (int index = 1; index <= 21; index++) {
            grantedCodes.add("bulk:button-" + index);
        }
        grants.put(TEST, new LinkedHashSet<>(grantedCodes));

        assertEquals(List.of(), service.grantCell(TEST, "bulk:view", false, "admin", null));
        verify(auditService).operation(eq("admin"), eq("system:role:manage"), eq("ASSIGN_PERMISSION"), eq("SYS_ROLE"), eq("19"),
                eq("移除=共 22 项"), eq("新增="), eq("SUCCESS"), isNull(), isNull());
    }

    @Test
    void auditKeepsTheCodesAfterAPasswordNamedCode() {
        // 审计落库前会遮盖 password 等词之后、直到英文逗号之前的内容，所以编码之间只能用英文逗号分隔
        permissions.add(node("system:user:reset-password", "重置密码", "BUTTON", "system:user:view", null, 77, 1));
        grants.put(TEST, new LinkedHashSet<>());
        SysAuditMapper auditMapper = mock(SysAuditMapper.class);

        new PermissionManagementService(permissionMapper, roleMapper, new SystemAuditService(auditMapper))
                .grantCell(TEST, "system:user:reset-password", true, "admin", "127.0.0.1");

        ArgumentCaptor<String> after = ArgumentCaptor.forClass(String.class);
        verify(auditMapper).insertOperationLog(eq("admin"), eq("system:role:manage"), eq("ASSIGN_PERMISSION"), eq("SYS_ROLE"), eq("19"),
                eq("移除="), after.capture(), eq("SUCCESS"), isNull(), eq("127.0.0.1"));
        assertEquals("新增=system:user:reset-password***, system:user:view", after.getValue(), "遮盖只影响含 password 的那个编码");
    }

    @Test
    void superAdminIsRejectedBeforeAnythingIsWritten() {
        assertMessage(() -> service.grantCell(SUPER_ADMIN, "intake:record:view", false, "admin", null), "超级管理员固定拥有全部权限，不能修改");
        assertMessage(() -> service.replaceRolePermissions(SUPER_ADMIN, List.of(), "admin", null), "超级管理员固定拥有全部权限，不能修改");
        assertMessage(() -> service.replaceRolePermissions(SUPER_ADMIN, List.of("dashboard:view"), "admin", null), "超级管理员固定拥有全部权限，不能修改");
        verify(permissionMapper, never()).insertRolePermissions(anyLong(), anyList());
        verify(permissionMapper, never()).deleteRolePermission(anyLong(), anyString());
        verify(permissionMapper, never()).deleteRolePermissions(anyLong());
        verifyNoMoreInteractions(auditService);
    }

    @Test
    void unknownRoleOrPermissionIsRejected() {
        assertMessage(() -> service.grantCell(99L, "intake:record:view", true, "admin", null), "角色不存在");
        assertMessage(() -> service.grantCell(TEST, "no:such:code", true, "admin", null), "权限点不存在或已停用");
        SysPermissionEntity disabled = permissions.stream().filter(entity -> "ops:monitor:view".equals(entity.getPermissionCode())).findFirst().orElseThrow();
        disabled.setEnabled(false);
        assertMessage(() -> service.grantCell(TEST, "ops:monitor:view", true, "admin", null), "权限点不存在或已停用");
        verifyNoMoreInteractions(auditService);
    }

    @Test
    void roleRowIsLockedBeforeGrantsAreRead() {
        grants.put(TEST, new LinkedHashSet<>(Set.of("dashboard:view")));
        service.grantCell(TEST, "dashboard:view", false, "admin", null);
        InOrder order = inOrder(roleMapper, permissionMapper);
        order.verify(roleMapper).findByIdForUpdate(TEST);
        order.verify(permissionMapper).findAll(true);
        order.verify(permissionMapper).findRoleGrantCodes(TEST);
        order.verify(permissionMapper).deleteRolePermission(TEST, "dashboard:view");
    }

    @Test
    void fullReplaceOnlyTouchesEnabledTreeCodesAndWritesTheDifference() {
        SysPermissionEntity disabled = permissions.stream().filter(entity -> "work-item:manage".equals(entity.getPermissionCode())).findFirst().orElseThrow();
        disabled.setEnabled(false);
        grants.put(TEST, new LinkedHashSet<>(Set.of("dashboard:view", "agent:view", "legacy:removed:code", "work-item:manage")));

        List<String> result = service.replaceRolePermissions(TEST, List.of("dashboard:view", "ops:monitor:view", "ops:monitor:view", " "), "admin", null);

        assertEquals(List.of("dashboard:view", "ops:monitor:view", "ops:view"), result, "返回值与既有接口一致：启用的权限码");
        assertEquals(Set.of("dashboard:view", "ops:monitor:view", "ops:view", "legacy:removed:code", "work-item:manage"), grants.get(TEST),
                "树外历史编码与停用权限点上的授权不动");
        verify(permissionMapper).insertRolePermissions(TEST, List.of("ops:monitor:view", "ops:view"));
        verify(permissionMapper).deleteRolePermission(TEST, "agent:view");
        verify(permissionMapper, never()).deleteRolePermissions(anyLong());
        verify(auditService).operation(eq("admin"), eq("system:role:manage"), eq("ASSIGN_PERMISSION"), eq("SYS_ROLE"), eq("19"),
                eq("移除=agent:view"), eq("新增=ops:monitor:view, ops:view"), eq("SUCCESS"), isNull(), isNull());
    }

    @Test
    void clearingARoleRemovesOnlyItsEnabledTreeGrants() {
        grants.put(TEST, new LinkedHashSet<>(Set.of("dashboard:view", "intake:view", "intake:record:view", "legacy:removed:code")));

        assertEquals(List.of(), service.replaceRolePermissions(TEST, List.of(), "admin", null));
        assertEquals(Set.of("legacy:removed:code"), grants.get(TEST));
    }

    @Test
    void fullReplaceRejectsUnknownOrDisabledCodes() {
        assertMessage(() -> service.replaceRolePermissions(TEST, List.of("no:such:code"), "admin", null), "权限点不存在或已停用");
        SysPermissionEntity disabled = permissions.stream().filter(entity -> "ops:monitor:view".equals(entity.getPermissionCode())).findFirst().orElseThrow();
        disabled.setEnabled(false);
        assertMessage(() -> service.replaceRolePermissions(TEST, List.of("dashboard:view", "ops:monitor:view"), "admin", null), "权限点不存在或已停用");
        verify(permissionMapper, never()).insertRolePermissions(anyLong(), anyList());
        verify(permissionMapper, never()).deleteRolePermission(anyLong(), anyString());
    }

    @Test
    void matrixLoadsEverythingInFourQueries() {
        grants.put(SUPER_ADMIN, new LinkedHashSet<>(Set.of("dashboard:view")));
        grants.put(TEST, new LinkedHashSet<>(Set.of("dashboard:view", "legacy:removed:code")));
        SysRoleEntity testRole = role(TEST, "TEST");
        SysRoleEntity oldRole = role(20L, "OLD");
        oldRole.setEnabled(false);
        when(roleMapper.findAll(null, true)).thenReturn(List.of(role(SUPER_ADMIN, "SUPER_ADMIN"), testRole));
        when(permissionMapper.findAllRoleGrants()).thenAnswer(call -> {
            List<SysRolePermissionEntity> rows = new ArrayList<>();
            grants.forEach((roleId, codes) -> new TreeSet<>(codes).forEach(code -> {
                SysRolePermissionEntity row = new SysRolePermissionEntity();
                row.setRoleId(roleId);
                row.setPermissionCode(code);
                rows.add(row);
            }));
            rows.sort(java.util.Comparator.comparing(SysRolePermissionEntity::getRoleId).thenComparing(SysRolePermissionEntity::getPermissionCode));
            return rows;
        });
        SysRoleUserCount count = new SysRoleUserCount();
        count.setRoleId(TEST);
        count.setUserCount(3);
        when(roleMapper.countActiveUsersByRole()).thenReturn(List.of(count));

        PermissionMatrixResponse matrix = service.matrix(false);

        assertEquals(List.of("dashboard:view", "agent:view", "intake:view", "ops:view", "work-item:view", "system:view"),
                matrix.permissions().stream().map(SysPermissionResponse::permissionCode).toList());
        assertEquals(List.of("intake:record:view", "intake:board:view", "demand:ticket:view"),
                matrix.permissions().get(2).children().stream().map(SysPermissionResponse::permissionCode).toList());
        assertEquals(List.of("intake:record:detail"), matrix.permissions().get(2).children().getFirst().children()
                .stream().map(SysPermissionResponse::permissionCode).toList());
        assertEquals(2, matrix.roles().size());
        assertEquals(new cn.aslight.workhub.model.system.PermissionMatrixRoleResponse(SUPER_ADMIN, "SUPER_ADMIN", "SUPER_ADMIN", true, true, 0, true),
                matrix.roles().getFirst());
        assertEquals(new cn.aslight.workhub.model.system.PermissionMatrixRoleResponse(TEST, "TEST", "TEST", true, true, 3, false),
                matrix.roles().get(1));
        assertEquals(List.of("dashboard:view"), matrix.grants().get(SUPER_ADMIN));
        assertEquals(List.of("dashboard:view", "legacy:removed:code"), matrix.grants().get(TEST), "树外的历史编码原样返回");

        verify(permissionMapper, times(1)).findAll(false);
        verify(roleMapper, times(1)).findAll(null, true);
        verify(permissionMapper, times(1)).findAllRoleGrants();
        verify(roleMapper, times(1)).countActiveUsersByRole();
        verifyNoMoreInteractions(permissionMapper, roleMapper);
    }

    @Test
    void matrixCanIncludeDisabledRolesAndPermissions() {
        when(roleMapper.findAll(null, null)).thenReturn(List.of());
        when(permissionMapper.findAllRoleGrants()).thenReturn(List.of());
        when(roleMapper.countActiveUsersByRole()).thenReturn(List.of());
        permissions.stream().filter(entity -> "ops:monitor:view".equals(entity.getPermissionCode())).findFirst().orElseThrow().setEnabled(false);

        PermissionMatrixResponse matrix = service.matrix(true);

        assertTrue(matrix.permissions().get(3).children().stream().anyMatch(node -> "ops:monitor:view".equals(node.permissionCode())));
        assertEquals(List.of(), matrix.roles());
        verify(permissionMapper).findAll(true);
    }

    // ---------- T-05 菜单与按钮维护 ----------

    @Test
    void createBuildsEachTypeWithDefaultsAndGrantsSuperAdmin() {
        SysPermissionResponse dir = service.create(save("report:view", "报表", "DIR", null, null, null, null, null), "admin", "127.0.0.1");
        SysPermissionResponse menu = service.create(save("report:daily:view", "日报", "MENU", "report:view", "/reports/daily", false, null, "每天"), "admin", null);
        SysPermissionResponse button = service.create(save("report:daily:export", "导出", "button", "report:daily:view", "/ignored", null, 60, null), "admin", null);

        assertEquals(List.of("report:view", "report:daily:view", "report:daily:export"), permissions.stream()
                .filter(entity -> entity.getPermissionCode().startsWith("report:")).map(SysPermissionEntity::getPermissionCode).toList());
        SysPermissionEntity dirEntity = entity("report:view");
        assertEquals(PermissionRules.DIR, dirEntity.getPermissionType());
        assertNull(dirEntity.getRoutePath(), "目录的路由强制为空");
        assertEquals(Boolean.TRUE, dirEntity.getVisible());
        assertEquals(60, dirEntity.getSortOrder(), "没有给排序时排在同级最后");
        assertEquals(Boolean.FALSE, dirEntity.getBuiltIn());
        assertEquals(Boolean.TRUE, dirEntity.getEnabled());
        assertEquals(null, dir.parentCode());
        assertEquals(Boolean.TRUE, dir.visible());
        assertEquals(Boolean.FALSE, dir.builtIn());

        SysPermissionEntity menuEntity = entity("report:daily:view");
        assertEquals("/reports/daily", menuEntity.getRoutePath());
        assertEquals(Boolean.FALSE, menuEntity.getVisible(), "菜单可以不进侧边栏");
        assertEquals(10, menuEntity.getSortOrder());
        assertEquals("每天", menuEntity.getRemark());

        SysPermissionEntity buttonEntity = entity("report:daily:export");
        assertEquals(PermissionRules.BUTTON, buttonEntity.getPermissionType(), "类型大小写不敏感");
        assertNull(buttonEntity.getRoutePath(), "按钮的路由强制为空");
        assertEquals(Boolean.TRUE, buttonEntity.getVisible());
        assertEquals(60, buttonEntity.getSortOrder());

        assertEquals(Set.of("report:view", "report:daily:view", "report:daily:export"), grants.get(SUPER_ADMIN), "新建的权限点自动授予超管");
        verify(auditService).operation(eq("admin"), eq("system:permission:manage"), eq("CREATE"), eq("SYS_PERMISSION"), eq("report:daily:view"),
                isNull(), eq("name=日报, type=MENU, parent=report:view, route=/reports/daily, visible=false, sortOrder=10, remark=每天"),
                eq("SUCCESS"), isNull(), isNull());
    }

    @Test
    void newSiblingIsSortedAfterTheExistingOnes() {
        service.create(save("system:custom:view", "自定义", "MENU", "system:view", "/system/custom", null, null, null), "admin", null);
        assertEquals(65, entity("system:custom:view").getSortOrder(), "系统管理下现有菜单最大排序是 55");
    }

    static List<Arguments> invalidSaves() {
        return List.of(
                Arguments.of("权限编码格式不正确", save("System:View", "x", "MENU", null, "/x", null, null, null)),
                Arguments.of("权限编码格式不正确", save("novendor", "x", "MENU", null, "/x", null, null, null)),
                Arguments.of("权限编码格式不正确", save(" ", "x", "MENU", null, "/x", null, null, null)),
                Arguments.of("权限类型不正确", save("x:y:view", "x", "PAGE", null, "/x", null, null, null)),
                Arguments.of("权限名称不能为空", save("x:y:view", " ", "MENU", null, "/x", null, null, null)),
                Arguments.of("按钮只能挂在菜单下", save("x:y:create", "x", "BUTTON", "system:view", null, null, null, null)),
                Arguments.of("按钮只能挂在菜单下", save("x:y:create", "x", "BUTTON", null, null, null, null, null)),
                Arguments.of("按钮只能挂在菜单下", save("x:y:create", "x", "BUTTON", "intake:record:detail", null, null, null, null)),
                Arguments.of("菜单的上级只能是目录", save("x:y:view", "x", "MENU", "system:role:view", "/x", null, null, null)),
                Arguments.of("目录的上级只能是目录", save("x:y:view", "x", "DIR", "system:role:view", null, null, null, null)),
                Arguments.of("上级权限点不存在", save("x:y:view", "x", "MENU", "no:such:dir", "/x", null, null, null)),
                Arguments.of("菜单必须填写路由", save("x:y:view", "x", "MENU", null, " ", null, null, null)),
                Arguments.of("路由格式不正确", save("x:y:view", "x", "MENU", null, "system/roles", null, null, null)),
                Arguments.of("路由格式不正确", save("x:y:view", "x", "MENU", null, "/system roles", null, null, null)),
                Arguments.of("路由格式不正确", save("x:y:view", "x", "MENU", null, "/system/roles?x=1", null, null, null)),
                Arguments.of("路由格式不正确", save("x:y:view", "x", "MENU", null, "/" + "a".repeat(260), null, null, null)),
                Arguments.of("该路由已被菜单「角色管理」使用", save("x:y:view", "x", "MENU", "system:view", "/system/roles", null, null, null))
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("invalidSaves")
    void createRejectsInvalidInput(String message, SysPermissionSaveRequest request) {
        int before = permissions.size();
        assertMessage(() -> service.create(request, "admin", null), message);
        assertEquals(before, permissions.size(), "校验失败时不落库");
        verify(permissionMapper, never()).insert(any());
        verifyNoMoreInteractions(auditService);
    }

    @Test
    void duplicateCodeIsReportedWhetherFoundFirstOrRacedAtInsert() {
        assertMessage(() -> service.create(save("dashboard:view", "重复", "MENU", null, "/duplicate", null, null, null), "admin", null), "权限编码已存在");
        when(permissionMapper.findByCode("raced:view")).thenReturn(null);
        // doThrow 不会再触发已有的 Answer
        org.mockito.Mockito.doThrow(new DuplicateKeyException("uk_sys_permission_code")).when(permissionMapper).insert(any());
        assertMessage(() -> service.create(save("raced:view", "并发", "MENU", null, "/raced", null, null, null), "admin", null), "权限编码已存在");
        verifyNoMoreInteractions(auditService);
    }

    @Test
    void overlongNameAndRemarkAreRejectedBeforeWriting() {
        assertMessage(() -> service.create(save("report:view", "长".repeat(129), "DIR", null, null, null, null, null), "admin", null), "权限名称过长");
        assertMessage(() -> service.create(save("report:view", "报表", "DIR", null, null, null, null, "长".repeat(256)), "admin", null), "备注过长");
        assertMessage(() -> service.create(save("report:view", "报表", "DIR", "no:such:code", null, null, null, null), "admin", null), "上级权限点不存在");
        verify(permissionMapper, never()).insert(any(SysPermissionEntity.class));
        verifyNoMoreInteractions(auditService);
    }

    @Test
    void updateChangesFieldsButNeverCodeOrType() {
        SysPermissionResponse response = service.update("agent:view", save("agent:view", "数字员工平台", "DIR", "system:view", "/agents", false, 65, "改名"), "admin", "127.0.0.1");

        SysPermissionEntity entity = entity("agent:view");
        assertEquals("数字员工平台", entity.getPermissionName());
        assertEquals("system:view", entity.getParentCode());
        assertEquals(PermissionRules.MENU, entity.getPermissionType(), "类型不被请求覆盖");
        assertEquals(Boolean.TRUE, entity.getEnabled());
        assertEquals(Boolean.TRUE, entity.getBuiltIn(), "内置标记不被更新");
        assertEquals("数字员工平台", response.permissionName());
        assertEquals("system:view", response.parentCode());
        ArgumentCaptor<SysPermissionEntity> updated = ArgumentCaptor.forClass(SysPermissionEntity.class);
        verify(permissionMapper).update(updated.capture());
        assertEquals("agent:view", updated.getValue().getPermissionCode(), "更新按编码定位，编码不在更新列里");
        assertEquals(PermissionRules.MENU, updated.getValue().getPermissionType());
        verify(auditService).operation(eq("admin"), eq("system:permission:manage"), eq("UPDATE"), eq("SYS_PERMISSION"), eq("agent:view"),
                eq("name=数字员工, parent=null, visible=true, sortOrder=15, remark=null"),
                eq("name=数字员工平台, parent=system:view, visible=false, sortOrder=65, remark=改名"), eq("SUCCESS"), isNull(), eq("127.0.0.1"));
    }

    @Test
    void updateKeepsFieldsTheRequestLeavesOutAndSkipsAuditWhenNothingChanges() {
        SysPermissionResponse response = service.update("agent:view", save(null, "数字员工", null, null, "/agents", null, null, null), "admin", null);

        assertEquals("数字员工", response.permissionName());
        assertNull(response.parentCode());
        assertEquals(15, entity("agent:view").getSortOrder());
        assertNull(entity("agent:view").getRemark());
        assertEquals(Boolean.TRUE, entity("agent:view").getVisible());
        verify(permissionMapper, never()).update(any());
        verifyNoMoreInteractions(auditService);
    }

    @Test
    void updateRejectsMovingUnderItselfOrItsDescendant() {
        assertMessage(() -> service.update("intake:view", save(null, "需求管理", null, "intake:view", null, null, null, null), "admin", null), "上级不能是自身或下级");
        assertMessage(() -> service.update("intake:view", save(null, "需求管理", null, "intake:record:detail", null, null, null, null), "admin", null), "上级不能是自身或下级");
        assertMessage(() -> service.update("system:role:view", save("system:admin:view", "角色管理", null, null, "/system/roles", null, null, null), "admin", null),
                "权限编码创建后不能修改");
        assertMessage(() -> service.update("no:such:code", save(null, "x", null, null, "/x", null, null, null), "admin", null), "权限点不存在");
        verify(permissionMapper, never()).update(any());
    }

    @Test
    void updateIgnoresItsOwnRouteWhenCheckingUniqueness() {
        SysPermissionResponse response = service.update("agent:view", save(null, "数字员工", null, null, "/agents", null, 16, null), "admin", null);
        assertEquals("/agents", response.routePath());
        assertEquals(16, entity("agent:view").getSortOrder());
    }

    @Test
    void statusChangeProtectsTheEntryPointsAndAuditsBothDirections() {
        service.updateStatus("system:permission:manage", false, "admin", null);
        assertFalse(entity("system:permission:manage").getEnabled());
        verify(permissionMapper).updateStatus("system:permission:manage", false);
        verify(auditService).operation(eq("admin"), eq("system:permission:manage"), eq("STATUS"), eq("SYS_PERMISSION"), eq("system:permission:manage"),
                eq("enabled=true"), eq("enabled=false"), eq("SUCCESS"), isNull(), isNull());

        service.updateStatus("system:permission:manage", true, "admin", null);
        verify(auditService).operation(eq("admin"), eq("system:permission:manage"), eq("STATUS"), eq("SYS_PERMISSION"), eq("system:permission:manage"),
                eq("enabled=false"), eq("enabled=true"), eq("SUCCESS"), isNull(), isNull());
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"system:permission:view", "system:role:view", "system:view"})
    void entryPointsAndTheirAncestorsCannotBeDisabled(String code) {
        assertMessage(() -> service.updateStatus(code, false, "admin", null), "该权限点是进入权限管理的入口，不能停用");
        verify(permissionMapper, never()).updateStatus(anyString(), anyBoolean());
    }

    @Test
    void sortOrderOnlyAcceptsOneParent() {
        service.updateSortOrder(List.of(new SysPermissionSortRequest.Order("intake:record:view", 40), new SysPermissionSortRequest.Order("intake:board:view", 10)),
                "admin", null);
        assertEquals(40, entity("intake:record:view").getSortOrder());
        assertEquals(10, entity("intake:board:view").getSortOrder());
        verify(permissionMapper).updateSortOrder("intake:record:view", 40);
        verify(permissionMapper).updateSortOrder("intake:board:view", 10);
        verify(auditService).operation(eq("admin"), eq("system:permission:manage"), eq("SORT"), eq("SYS_PERMISSION"), eq("intake:view"),
                eq("intake:record:view=20, intake:board:view=30"), eq("intake:record:view=40, intake:board:view=10"), eq("SUCCESS"), isNull(), isNull());

        assertMessage(() -> service.updateSortOrder(List.of(new SysPermissionSortRequest.Order("dashboard:view", 1),
                new SysPermissionSortRequest.Order("system:role:view", 2)), "admin", null), "只能调整同一上级下的排序");
        assertMessage(() -> service.updateSortOrder(List.of(new SysPermissionSortRequest.Order("no:such:code", 1)), "admin", null), "权限点不存在");
        assertMessage(() -> service.updateSortOrder(List.of(new SysPermissionSortRequest.Order("dashboard:view", null)), "admin", null), "排序不能为空");
        service.updateSortOrder(List.of(), "admin", null);
        verify(permissionMapper, times(2)).updateSortOrder(anyString(), anyInt());
    }

    @Test
    void deleteRequiresNoChildrenNoGrantsAndNotBuiltIn() {
        assertMessage(() -> service.delete("system:role:view", "admin", null), "该权限点是进入权限管理的入口，不能删除");
        assertMessage(() -> service.delete("system:view", "admin", null), "该权限点是进入权限管理的入口，不能删除");
        assertMessage(() -> service.delete("system:role:create", "admin", null), "内置权限点不能删除");
        verify(permissionMapper, never()).countChildren(anyString());

        SysPermissionEntity custom = node("custom:view", "自定义", "MENU", null, "/custom", 5, 1);
        custom.setBuiltIn(false);
        permissions.add(custom);
        SysPermissionEntity child = node("custom:edit", "编辑", "BUTTON", "custom:view", null, 6, 1);
        child.setBuiltIn(false);
        permissions.add(child);
        when(permissionMapper.countChildren("custom:view")).thenReturn(1);
        assertMessage(() -> service.delete("custom:view", "admin", null), "请先移除下级权限点");

        when(permissionMapper.countChildren("custom:edit")).thenReturn(0);
        when(permissionMapper.countRoleGrants("custom:edit")).thenReturn(3);
        assertMessage(() -> service.delete("custom:edit", "admin", null), "请先在权限矩阵中取消 3 个角色的授权");
        verify(permissionMapper, never()).deleteByCode(anyString());

        when(permissionMapper.countRoleGrants("custom:edit")).thenReturn(0);
        service.delete("custom:edit", "admin", "10.0.0.9");
        verify(permissionMapper).deleteByCode("custom:edit");
        verify(auditService).operation(eq("admin"), eq("system:permission:manage"), eq("DELETE"), eq("SYS_PERMISSION"), eq("custom:edit"),
                eq("name=编辑, type=BUTTON, parent=custom:view, route=null, visible=true, sortOrder=6, remark=null"), isNull(), eq("SUCCESS"), isNull(), eq("10.0.0.9"));
        assertMessage(() -> service.delete("no:such:code", "admin", null), "权限点不存在");
    }

    @Test
    void treeResponsesCarryTheNewFields() {
        SysPermissionResponse workItem = service.permissionTree(false).stream()
                .filter(node -> "work-item:view".equals(node.permissionCode())).findFirst().orElseThrow();
        assertFalse(workItem.visible());
        assertTrue(workItem.builtIn());
        assertTrue(workItem.enabled());
        assertNull(workItem.remark());
        assertEquals(PermissionRules.DIR, service.permissionTree(false).get(2).permissionType());
        assertEquals(List.of("work-item:manage"), service.permissionTree(false).get(4).children().stream().map(SysPermissionResponse::permissionCode).toList());
    }

    private static SysRoleEntity role(Long id, String code) {
        SysRoleEntity role = new SysRoleEntity();
        role.setId(id);
        role.setRoleCode(code);
        role.setRoleName(code);
        role.setEnabled(true);
        role.setBuiltIn(true);
        return role;
    }

    /** 测试里 findByCode 返回的是集合里的同一个对象，服务写回的字段直接落在它上面。 */
    private SysPermissionEntity entity(String code) {
        return permissions.stream().filter(entity -> entity.getPermissionCode().equals(code)).findFirst().orElse(null);
    }

    private static List<String> sorted(Set<String> codes) {
        return new ArrayList<>(new TreeSet<>(codes));
    }

    private static SysPermissionSaveRequest save(String code, String name, String type, String parent, String route,
                                                 Boolean visible, Integer sortOrder, String remark) {
        SysPermissionSaveRequest request = new SysPermissionSaveRequest();
        request.setPermissionCode(code);
        request.setPermissionName(name);
        request.setPermissionType(type);
        request.setParentCode(parent);
        request.setRoutePath(route);
        request.setVisible(visible);
        request.setSortOrder(sortOrder);
        request.setRemark(remark);
        return request;
    }

    private static void assertMessage(org.junit.jupiter.api.function.Executable executable, String message) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class, executable);
        assertEquals(message, error.getMessage());
    }
}
