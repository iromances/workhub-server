package cn.aslight.workhub.controller.system;

import cn.aslight.workhub.controller.intake.IntakeController;
import cn.aslight.workhub.model.system.PermissionMatrixResponse;
import cn.aslight.workhub.model.system.PermissionMatrixRoleResponse;
import cn.aslight.workhub.model.system.SysPermissionResponse;
import cn.aslight.workhub.model.system.SysPermissionSaveRequest;
import cn.aslight.workhub.model.system.SysPermissionSortRequest;
import cn.aslight.workhub.model.system.SysPermissionStatusRequest;
import cn.aslight.workhub.model.system.SysRolePermissionGrantRequest;
import cn.aslight.workhub.model.system.SysRolePermissionRequest;
import cn.aslight.workhub.service.system.PermissionManagementService;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** REQ-7d8d38e3 T-03～T-05：权限管理接口的契约与权限注解。 */
class PermissionManagementControllerTest {

    private static final String ADMIN = "hasAuthority('system:permission:manage')";
    private static final String ASSIGN = "hasAuthority('system:role:assign-permission') or hasAuthority('system:role:manage')";

    private PermissionManagementService service;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        service = mock(PermissionManagementService.class);
        mockMvc = MockMvcBuilders.standaloneSetup(new PermissionManagementController(service)).build();
    }

    @Test
    void matrixReturnsTreeRolesAndGrants() throws Exception {
        when(service.matrix(true)).thenReturn(new PermissionMatrixResponse(
                List.of(new SysPermissionResponse("intake:view", "需求管理", "DIR", null, null, 20, true, true, true, null, List.of())),
                List.of(new PermissionMatrixRoleResponse(19L, "TEST", "测试人员", true, false, 3, false)),
                Map.of(19L, List.of("agent:view"))));

        mockMvc.perform(get("/api/system/permission-matrix").param("includeDisabled", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.permissions[0].permissionCode").value("intake:view"))
                .andExpect(jsonPath("$.data.permissions[0].permissionType").value("DIR"))
                .andExpect(jsonPath("$.data.permissions[0].visible").value(true))
                .andExpect(jsonPath("$.data.permissions[0].builtIn").value(true))
                .andExpect(jsonPath("$.data.roles[0].userCount").value(3))
                .andExpect(jsonPath("$.data.roles[0].locked").value(false))
                .andExpect(jsonPath("$.data.grants.19[0]").value("agent:view"));
        verify(service).matrix(true);

        mockMvc.perform(get("/api/system/permission-matrix")).andExpect(status().isOk());
        verify(service).matrix(false);

        when(service.permissionTree(true)).thenReturn(List.of());
        mockMvc.perform(get("/api/system/permissions").param("includeDisabled", "true")).andExpect(status().isOk());
        verify(service).permissionTree(true);
        mockMvc.perform(get("/api/system/permissions")).andExpect(status().isOk());
        verify(service).permissionTree(false);
    }

    @Test
    void cellGrantBindsRolePermissionAndGrantedFlag() throws Exception {
        when(service.grantCell(19L, "system:role:create", true, "admin", "127.0.0.1"))
                .thenReturn(List.of("system:role:create", "system:role:view", "system:view"));

        mockMvc.perform(put("/api/system/roles/19/permissions/{code}", "system:role:create")
                        .principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"granted\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.permissionCodes[0]").value("system:role:create"))
                .andExpect(jsonPath("$.data.permissionCodes[2]").value("system:view"));
        verify(service).grantCell(19L, "system:role:create", true, "admin", "127.0.0.1");

        mockMvc.perform(put("/api/system/roles/19/permissions/{code}", "system:role:create")
                        .principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"granted\":false}"))
                .andExpect(status().isOk());
        verify(service).grantCell(19L, "system:role:create", false, "admin", "127.0.0.1");

        // 编码里的冒号按原样出现在路径里，不经过 URL 编码也能定位
        mockMvc.perform(put("/api/system/roles/19/permissions/{code}", "ops:function-call:view")
                        .principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"granted\":true}"))
                .andExpect(status().isOk());
        verify(service).grantCell(19L, "ops:function-call:view", true, "admin", "127.0.0.1");
    }

    @Test
    void fullReplaceKeepsThePlainArrayResponse() throws Exception {
        when(service.replaceRolePermissions(19L, List.of("dashboard:view"), "admin", "127.0.0.1")).thenReturn(List.of("dashboard:view"));

        mockMvc.perform(put("/api/system/roles/19/permissions")
                        .principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"permissionCodes\":[\"dashboard:view\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0]").value("dashboard:view"));
    }

    @Test
    void maintenanceRoutesDoNotShadowEachOther() throws Exception {
        SysPermissionResponse response = new SysPermissionResponse("x:y:view", "X", "MENU", null, "/x", 10, false, true, false, null, List.of());
        when(service.create(any(), eq("admin"), any())).thenReturn(response);
        when(service.updateStatus(eq("x:y:view"), anyBoolean(), eq("admin"), any())).thenReturn(response);
        when(service.update(eq("x:y:view"), any(), eq("admin"), any())).thenReturn(response);

        mockMvc.perform(post("/api/system/permissions")
                        .principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"permissionCode\":\"x:y:view\",\"permissionName\":\"X\",\"permissionType\":\"MENU\",\"routePath\":\"/x\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.builtIn").value(false));
        verify(service).create(argThat((SysPermissionSaveRequest request) -> "x:y:view".equals(request.getPermissionCode())
                && "MENU".equals(request.getPermissionType()) && "/x".equals(request.getRoutePath())), eq("admin"), any());

        // /permissions/sort-order 是字面路径，不能被 /permissions/{code} 抢走
        mockMvc.perform(put("/api/system/permissions/sort-order")
                        .principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"orders\":[{\"permissionCode\":\"x:y:view\",\"sortOrder\":20}]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
        verify(service).updateSortOrder(argThat((List<SysPermissionSortRequest.Order> orders) -> orders.size() == 1
                && "x:y:view".equals(orders.getFirst().permissionCode()) && orders.getFirst().sortOrder() == 20), eq("admin"), any());

        mockMvc.perform(put("/api/system/permissions/{code}/status", "x:y:view")
                        .principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"enabled\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(false));
        verify(service).updateStatus(eq("x:y:view"), eq(true), eq("admin"), any());

        mockMvc.perform(put("/api/system/permissions/{code}", "x:y:view")
                        .principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"permissionCode\":\"x:y:view\",\"permissionName\":\"X2\",\"permissionType\":\"MENU\",\"routePath\":\"/x\"}"))
                .andExpect(status().isOk());
        verify(service).update(eq("x:y:view"), argThat((SysPermissionSaveRequest request) -> "X2".equals(request.getPermissionName())),
                eq("admin"), any());

        mockMvc.perform(delete("/api/system/permissions/{code}", "x:y:view").principal(new TestingAuthenticationToken("admin", null)))
                .andExpect(status().isOk());
        verify(service).delete(eq("x:y:view"), eq("admin"), any());
    }

    @Test
    void endpointsDeclareTheirPermissions() throws Exception {
        assertPermission("matrix", "hasAuthority('system:permission:view') or hasAuthority('system:role:view') or hasAuthority('system:role:manage')",
                boolean.class);
        assertPermission("permissions", "hasAuthority('system:permission:view') or hasAuthority('system:permission:manage') "
                + "or hasAuthority('system:role:view') or hasAuthority('system:role:manage')", boolean.class);
        assertPermission("create", ADMIN, SysPermissionSaveRequest.class, Authentication.class, HttpServletRequest.class);
        assertPermission("updateSortOrder", ADMIN, SysPermissionSortRequest.class, Authentication.class, HttpServletRequest.class);
        assertPermission("updateStatus", ADMIN, String.class, SysPermissionStatusRequest.class, Authentication.class, HttpServletRequest.class);
        assertPermission("update", ADMIN, String.class, SysPermissionSaveRequest.class, Authentication.class, HttpServletRequest.class);
        assertPermission("delete", ADMIN, String.class, Authentication.class, HttpServletRequest.class);
        assertPermission("grant", ASSIGN, Long.class, String.class, SysRolePermissionGrantRequest.class,
                Authentication.class, HttpServletRequest.class);
        assertPermission("replaceRolePermissions", ASSIGN, Long.class, SysRolePermissionRequest.class,
                Authentication.class, HttpServletRequest.class);

        Method board = IntakeController.class.getMethod("board", boolean.class, String.class);
        assertEquals("hasAuthority('intake:board:view')", board.getAnnotation(PreAuthorize.class).value(), "需求看板使用独立权限码");
    }

    @Test
    void roleControllerNoLongerHostsPermissionWrites() {
        assertEquals(List.of("rolePermissions"), Arrays.stream(RoleManagementController.class.getDeclaredMethods())
                .map(Method::getName).filter(name -> name.contains("ermission")).toList());
    }

    private static void assertPermission(String methodName, String expected, Class<?>... params) throws Exception {
        Method method = PermissionManagementController.class.getMethod(methodName, params);
        PreAuthorize annotation = method.getAnnotation(PreAuthorize.class);
        assertNotNull(annotation, "缺少 @PreAuthorize: " + methodName);
        assertEquals(expected, annotation.value());
    }
}
