package cn.aslight.workhub.controller.ops;

import cn.aslight.workhub.common.exception.GlobalExceptionHandler;
import cn.aslight.workhub.model.ops.NotifyPolicyRequest;
import cn.aslight.workhub.model.ops.NotifyPolicyResponse;
import cn.aslight.workhub.service.ops.NotifyPolicyService;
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
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 通报策略控制器契约与权限注解（REQ-8537152e）：写接口用系统预警的权限码；v1.4 起读接口另接受「Agent团队」下对应菜单的权限码。
 */
class NotifyPolicyControllerTest {
    private NotifyPolicyService service;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        service = mock(NotifyPolicyService.class);
        mockMvc = MockMvcBuilders.standaloneSetup(new NotifyPolicyController(service))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void listCreateUpdateAndDeleteBindArgumentsAndReturnSuccess() throws Exception {
        when(service.list(null)).thenReturn(List.of(response(1L, "P1")));
        mockMvc.perform(get("/api/ops/notify-policy"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].severity").value("P1"))
                .andExpect(jsonPath("$.data[0].channels[0]").value("INBOX"))
                .andExpect(jsonPath("$.data[0].channels[1]").value("WECOM"));

        when(service.create(any(), eq("admin"))).thenReturn(response(2L, "P0"));
        mockMvc.perform(post("/api/ops/notify-policy")
                        .principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"businessLineCode":"BL000012","environmentCode":"PROD","severity":"P0",
                                 "channels":["INBOX","WECOM"],"respondMinutes":15,"resolveMinutes":120,"suppressHours":6,
                                 "overdueReminderMinutes":60}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.overdueReminderMinutes").value(60))
                .andExpect(jsonPath("$.data.id").value(2));
        var created = ArgumentCaptor.forClass(NotifyPolicyRequest.class);
        verify(service).create(created.capture(), eq("admin"));
        assertEquals("P0", created.getValue().severity());
        assertEquals(List.of("INBOX", "WECOM"), created.getValue().channels());
        assertEquals(15, created.getValue().respondMinutes());
        assertEquals(120, created.getValue().resolveMinutes());
        assertEquals(6, created.getValue().suppressHours());
        assertEquals(60, created.getValue().overdueReminderMinutes());

        when(service.update(eq(1L), any(), eq("admin"))).thenReturn(response(1L, "P1"));
        mockMvc.perform(put("/api/ops/notify-policy/1")
                        .principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"businessLineCode":"BL000012","environmentCode":"PROD","severity":"P1","channels":["WECOM"]}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(1));
        verify(service).update(eq(1L), any(), eq("admin"));

        mockMvc.perform(delete("/api/ops/notify-policy/1").principal(new TestingAuthenticationToken("admin", null)))
                .andExpect(status().isOk());
        verify(service).delete(1L, "admin");
    }

    @Test
    void invalidSeverityChannelAndLimitsAreRejectedBeforeReachingTheService() throws Exception {
        for (String body : List.of(
                """
                        {"businessLineCode":"BL000012","severity":"P0","channels":["INBOX"],"overdueReminderMinutes":0}
                        """,
                """
                        {"businessLineCode":"BL000012","severity":"P0","channels":["INBOX"],"overdueReminderMinutes":12.5}
                        """,
                """
                        {"businessLineCode":"BL000012","severity":"P0","channels":["WECOM"],"overdueReminderMinutes":1441}
                        """,
                """
                        {"businessLineCode":"BL000012","environmentCode":"PROD","severity":"P4","channels":["INBOX"]}
                        """,
                """
                        {"businessLineCode":"BL000012","environmentCode":"PROD","severity":"P1","channels":["SMS"]}
                        """,
                """
                        {"businessLineCode":"BL000012","environmentCode":"PROD","severity":"P1","channels":[]}
                        """,
                """
                        {"businessLineCode":"BL000012","environmentCode":"PROD","severity":"P1","channels":["INBOX"],"respondMinutes":0}
                        """,
                """
                        {"businessLineCode":"BL000012","environmentCode":"PROD","severity":"P1","channels":["INBOX"],"resolveMinutes":44641}
                        """)) {
            mockMvc.perform(post("/api/ops/notify-policy")
                            .principal(new TestingAuthenticationToken("admin", null))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body))
                    .andExpect(status().isBadRequest());
        }
        verify(service, never()).create(any(), any());
    }

    @Test
    void endpointsDeclareSystemAlertPermissions() throws Exception {
        assertPermission("list", "hasAuthority('ops:system-alert:view') or hasAuthority('ops:system-alert:manage')"
                + " or hasAuthority('agent:notify-policy:view')", String.class);
        assertPermission("create", "hasAuthority('ops:system-alert:create') or hasAuthority('ops:system-alert:manage')",
                NotifyPolicyRequest.class, org.springframework.security.core.Authentication.class);
        assertPermission("update", "hasAuthority('ops:system-alert:update') or hasAuthority('ops:system-alert:manage')",
                Long.class, NotifyPolicyRequest.class, org.springframework.security.core.Authentication.class);
        assertPermission("delete", "hasAuthority('ops:system-alert:delete') or hasAuthority('ops:system-alert:manage')", Long.class, org.springframework.security.core.Authentication.class);
    }

    private static void assertPermission(String methodName, String expected, Class<?>... params) throws Exception {
        Method method = NotifyPolicyController.class.getMethod(methodName, params);
        PreAuthorize ann = method.getAnnotation(PreAuthorize.class);
        assertNotNull(ann, "缺少 @PreAuthorize: " + methodName);
        assertEquals(expected, ann.value());
    }

    private static NotifyPolicyResponse response(Long id, String severity) {
        var now = LocalDateTime.of(2026, 12, 19, 2, 0);
        return new NotifyPolicyResponse(id, "BL000012", "测试业务线", "PROD", severity, List.of("INBOX", "WECOM"),
                30, 240, 12, "admin", now, now, null, null, null, 1L, "P0".equals(severity) ? 60 : null);
    }
}
