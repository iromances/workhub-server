package cn.aslight.workhub.controller.ops;

import cn.aslight.workhub.common.exception.GlobalExceptionHandler;
import cn.aslight.workhub.model.ops.OncallRosterRequest;
import cn.aslight.workhub.model.ops.OncallRosterResponse;
import cn.aslight.workhub.service.ops.OncallRosterService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 值班与责任表控制器契约与权限注解（REQ-8537152e）：写接口用系统预警的权限码；v1.4 起读接口另接受「Agent团队」下对应菜单的权限码。
 */
class OncallRosterControllerTest {
    private OncallRosterService service;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        service = mock(OncallRosterService.class);
        mockMvc = MockMvcBuilders.standaloneSetup(new OncallRosterController(service))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void listCreateUpdateAndDeleteBindArgumentsAndReturnSuccess() throws Exception {
        when(service.list("BL000012")).thenReturn(List.of(response(1L, "alice", true)));
        mockMvc.perform(get("/api/ops/oncall-roster").param("businessLineCode", "BL000012"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data[0].userName").value("alice"))
                .andExpect(jsonPath("$.data[0].roleLabel").value("主值班"));

        when(service.create(any(), eq("admin"))).thenReturn(response(2L, "bob", true));
        mockMvc.perform(post("/api/ops/oncall-roster")
                        .principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"businessLineCode":"BL000012","environmentCode":"prod","role":"primary","userName":"bob","enabled":true,"remark":"夜班"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(2));
        var created = ArgumentCaptor.forClass(OncallRosterRequest.class);
        verify(service).create(created.capture(), eq("admin"));
        assertEquals("BL000012", created.getValue().businessLineCode());
        assertEquals("prod", created.getValue().environmentCode(), "归一化由服务负责，控制器原样透传");
        assertEquals("primary", created.getValue().role());
        assertEquals("bob", created.getValue().userName());
        assertEquals("夜班", created.getValue().remark());

        when(service.update(eq(1L), any(), eq("admin"))).thenReturn(response(1L, "alice", false));
        mockMvc.perform(put("/api/ops/oncall-roster/1")
                        .principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"businessLineCode":"BL000012","environmentCode":"PROD","role":"primary","userName":"alice","enabled":false,"remark":"休假"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(false));
        verify(service).update(eq(1L), eq(new OncallRosterRequest("BL000012", "PROD", "primary", "alice", false, "休假")), eq("admin"));

        mockMvc.perform(delete("/api/ops/oncall-roster/1").principal(new TestingAuthenticationToken("admin", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0));
        verify(service).delete(1L, "admin");
    }

    @Test
    void optionsReturnLinesUsersAndDefaultSuppressHours() throws Exception {
        when(service.options()).thenReturn(new cn.aslight.workhub.model.ops.PatrolConfigOptions(
                List.of(new cn.aslight.workhub.model.ops.PatrolConfigOptions.BusinessLineOption("BL000012", "测试业务线", List.of("TEST", "PROD"))),
                List.of(new cn.aslight.workhub.model.ops.PatrolConfigOptions.UserOption("alice", "Alice")), 24));

        mockMvc.perform(get("/api/ops/oncall-roster/options"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.businessLines[0].code").value("BL000012"))
                .andExpect(jsonPath("$.data.businessLines[0].environments[1]").value("PROD"))
                .andExpect(jsonPath("$.data.users[0].userName").value("alice"))
                .andExpect(jsonPath("$.data.defaultSuppressHours").value(24));
    }

    @Test
    void blankRequiredFieldsAreRejectedBeforeReachingTheService() throws Exception {
        mockMvc.perform(post("/api/ops/oncall-roster")
                        .principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"businessLineCode":" ","environmentCode":"","role":"PRIMARY","userName":"alice"}
                                """))
                .andExpect(status().isBadRequest());

        mockMvc.perform(put("/api/ops/oncall-roster/1")
                        .principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"enabled":false,"remark":"没有业务线、角色和人员"}
                                """))
                .andExpect(status().isBadRequest());
        verify(service, never()).create(any(), any());
        verify(service, never()).update(anyLong(), any(), any());
    }

    @Test
    void serviceErrorsBecomeBadRequest() throws Exception {
        doThrow(new IllegalArgumentException("值班记录不存在: 9")).when(service).delete(9L, "admin");
        mockMvc.perform(delete("/api/ops/oncall-roster/9").principal(new TestingAuthenticationToken("admin", null)))
                .andExpect(status().isBadRequest());
    }

    /** v1.4：读接口在系统预警的权限之外，另接受「Agent团队」下对应菜单的权限码；写接口仍只用系统预警的权限码。 */
    @Test
    void endpointsDeclareSystemAlertPermissions() throws Exception {
        assertPermission("list", "hasAuthority('ops:system-alert:view') or hasAuthority('ops:system-alert:manage')"
                + " or hasAuthority('agent:oncall:view')", String.class);
        assertPermission("options", "hasAuthority('ops:system-alert:view') or hasAuthority('ops:system-alert:manage')"
                + " or hasAuthority('agent:oncall:view') or hasAuthority('agent:notify-policy:view')"
                + " or hasAuthority('agent:signal-incident:view') or hasAuthority('agent:signal-config:view')");
        assertPermission("create", "hasAuthority('ops:system-alert:create') or hasAuthority('ops:system-alert:manage')",
                OncallRosterRequest.class, org.springframework.security.core.Authentication.class);
        assertPermission("update", "hasAuthority('ops:system-alert:update') or hasAuthority('ops:system-alert:manage')",
                Long.class, OncallRosterRequest.class, org.springframework.security.core.Authentication.class);
        assertPermission("delete", "hasAuthority('ops:system-alert:delete') or hasAuthority('ops:system-alert:manage')", Long.class, org.springframework.security.core.Authentication.class);
    }

    private static void assertPermission(String methodName, String expected, Class<?>... params) throws Exception {
        Method method = OncallRosterController.class.getMethod(methodName, params);
        PreAuthorize ann = method.getAnnotation(PreAuthorize.class);
        assertNotNull(ann, "缺少 @PreAuthorize: " + methodName);
        assertEquals(expected, ann.value());
    }

    private static OncallRosterResponse response(Long id, String userName, boolean enabled) {
        var now = LocalDateTime.of(2026, 12, 19, 2, 0);
        return new OncallRosterResponse(id, "BL000012", "测试业务线", "PROD", "PRIMARY", "主值班", userName, userName,
                enabled, null, "admin", now, now);
    }
}
