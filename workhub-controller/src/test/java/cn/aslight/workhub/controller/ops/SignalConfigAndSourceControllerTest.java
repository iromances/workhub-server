package cn.aslight.workhub.controller.ops;

import cn.aslight.workhub.common.exception.GlobalExceptionHandler;
import cn.aslight.workhub.model.ops.PatrolConfigOptions;
import cn.aslight.workhub.model.ops.signal.SignalModels;
import cn.aslight.workhub.model.ops.signal.SignalSourceEntity;
import cn.aslight.workhub.service.ops.signal.SignalConfigService;
import cn.aslight.workhub.service.ops.signal.SignalDefaults;
import cn.aslight.workhub.service.ops.signal.SignalSourceService;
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
 * 信号配置与信号源登记的接口契约与权限注解（REQ-8537152e，T-05、T-06）。写接口沿用系统预警的权限码；
 * v1.4 起读接口另接受「Agent团队」下「信号配置」菜单的权限码。
 */
class SignalConfigAndSourceControllerTest {
    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 19, 2, 0);
    private static final String VIEW = "hasAuthority('ops:system-alert:view') or hasAuthority('ops:system-alert:manage')"
            + " or hasAuthority('agent:signal-config:view')";

    @Test
    void configEndpointsBindArgumentsAndListOptions() throws Exception {
        SignalConfigService service = mock(SignalConfigService.class);
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new SignalConfigController(service))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        SignalModels.SignalParams params = new SignalDefaults(24, 10, 50, 7, 7, 200, 30, 60, 10, 1, 60, 24, 20, 50, 10, 10, 3,
                "XXL_JOB", 200, 20000, false, 1440).params();
        SignalModels.SignalConfigResponse response = new SignalModels.SignalConfigResponse(1L, "BL000012", "测试业务线", "PROD", true,
                "agent-1", "巡检员工甲", true, "XXL_JOB", null, null, 20, null, null, null, null, 60, 5, null, null, null, null,
                null, null, "试点", params, T0, T0);
        when(service.list()).thenReturn(List.of(response));
        mockMvc.perform(get("/api/ops/signal-config"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value(1))
                .andExpect(jsonPath("$.data[0].effective.batchSize").value(10))
                .andExpect(jsonPath("$.data[0].effective.spikeThreshold").value(50))
                .andExpect(jsonPath("$.data[0].hardSignalTypes").value("XXL_JOB"));
        when(service.options()).thenReturn(new SignalModels.SignalConfigOptions(
                List.of(new PatrolConfigOptions.BusinessLineOption("BL000012", "测试业务线", List.of("PROD"))),
                List.of(new SignalModels.SignalConfigOptions.AgentOption("agent-1", "巡检员工甲", "owner-a", true,
                        List.<cn.aslight.workhub.model.agent.AgentScope>of())), params));
        mockMvc.perform(get("/api/ops/signal-config/options"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.businessLines[0].code").value("BL000012"))
                .andExpect(jsonPath("$.data.agents[0].id").value("agent-1"))
                .andExpect(jsonPath("$.data.defaults.batchSize").value(10));

        when(service.create(any(), eq("admin"))).thenReturn(response);
        mockMvc.perform(post("/api/ops/signal-config").principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"businessLineCode":"BL000012","environmentCode":"prod","enabled":true,"agentId":"agent-1",
                                 "directNotifyEnabled":true,"spikeThreshold":20,"batchSize":5,"batchWindowSeconds":60,"remark":"试点"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(1));
        ArgumentCaptor<SignalModels.SignalConfigRequest> created = ArgumentCaptor.forClass(SignalModels.SignalConfigRequest.class);
        verify(service).create(created.capture(), eq("admin"));
        assertEquals("prod", created.getValue().environmentCode(), "原样交给服务，由服务统一成大写");
        assertEquals(20, created.getValue().spikeThreshold());
        assertEquals(5, created.getValue().batchSize());
        assertEquals(true, created.getValue().directNotifyEnabled());

        when(service.update(eq(1L), any(), eq("admin"))).thenReturn(response);
        mockMvc.perform(put("/api/ops/signal-config/1").principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"businessLineCode\":\"BL000012\",\"environmentCode\":\"PROD\",\"enabled\":false}"))
                .andExpect(status().isOk());
        verify(service).update(eq(1L), any(), eq("admin"));

        mockMvc.perform(delete("/api/ops/signal-config/1").principal(new TestingAuthenticationToken("admin", null)))
                .andExpect(status().isOk());
        verify(service).delete(1L, "admin");

        when(service.update(eq(2L), any(), anyString())).thenThrow(new IllegalArgumentException("信号配置已被删除，请刷新后重试"));
        mockMvc.perform(put("/api/ops/signal-config/2").principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"businessLineCode\":\"BL000012\",\"environmentCode\":\"PROD\"}"))
                .andExpect(status().isBadRequest());

        assertPermission(SignalConfigController.class, "list", VIEW);
        // 信号事件页里的应检清单也用这份下拉，所以四个菜单的权限码都能读
        assertPermission(SignalConfigController.class, "options", "hasAuthority('ops:system-alert:view') or hasAuthority('ops:system-alert:manage')"
                + " or hasAuthority('agent:oncall:view') or hasAuthority('agent:notify-policy:view')"
                + " or hasAuthority('agent:signal-incident:view') or hasAuthority('agent:signal-config:view')");
        assertPermission(SignalConfigController.class, "create", "hasAuthority('ops:system-alert:create') or hasAuthority('ops:system-alert:manage')",
                SignalModels.SignalConfigRequest.class, org.springframework.security.core.Authentication.class);
        assertPermission(SignalConfigController.class, "update", "hasAuthority('ops:system-alert:update') or hasAuthority('ops:system-alert:manage')",
                Long.class, SignalModels.SignalConfigRequest.class, org.springframework.security.core.Authentication.class);
        assertPermission(SignalConfigController.class, "delete", "hasAuthority('ops:system-alert:delete') or hasAuthority('ops:system-alert:manage')",
                Long.class, org.springframework.security.core.Authentication.class);
    }

    @Test
    void sourceEndpointsBindTheCodeFromThePathAndCount() throws Exception {
        SignalSourceService service = mock(SignalSourceService.class);
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new SignalSourceController(service))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        SignalSourceEntity sentry = new SignalSourceEntity();
        sentry.setSourceCode("SENTRY_WEB");
        sentry.setSignalType("LOG");
        sentry.setEnabled(true);
        when(service.list()).thenReturn(List.of(sentry));
        mockMvc.perform(get("/api/ops/signal-sources"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].sourceCode").value("SENTRY_WEB"));
        when(service.stats()).thenReturn(List.of(new SignalSourceService.Stats("ELK", 10, 2, 1)));
        mockMvc.perform(get("/api/ops/signal-sources/stats"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].accepted").value(10))
                .andExpect(jsonPath("$.data[0].duplicates").value(2));

        when(service.create(eq("SENTRY_WEB"), any(), eq("admin"))).thenReturn(sentry);
        mockMvc.perform(post("/api/ops/signal-sources/SENTRY_WEB").principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sourceName\":\"Sentry 网页端\",\"signalType\":\"LOG\",\"collectMode\":\"PUSH\",\"enabled\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sourceCode").value("SENTRY_WEB"));
        ArgumentCaptor<SignalModels.SignalSourceRequest> created = ArgumentCaptor.forClass(SignalModels.SignalSourceRequest.class);
        verify(service).create(eq("SENTRY_WEB"), created.capture(), eq("admin"));
        assertEquals("PUSH", created.getValue().collectMode());

        when(service.update(eq("SENTRY_WEB"), any(), eq("admin"))).thenReturn(sentry);
        mockMvc.perform(put("/api/ops/signal-sources/SENTRY_WEB").principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sourceName\":\"Sentry 网页端\",\"signalType\":\"LOG\",\"collectMode\":\"PUSH\",\"enabled\":false}"))
                .andExpect(status().isOk());
        verify(service).update(eq("SENTRY_WEB"), any(), eq("admin"));

        mockMvc.perform(delete("/api/ops/signal-sources/SENTRY_WEB").principal(new TestingAuthenticationToken("admin", null)))
                .andExpect(status().isOk());
        verify(service).delete("SENTRY_WEB", "admin");

        doThrow(new IllegalArgumentException("平台已有采集器的信号源不能删除，可以停用")).when(service).delete(eq("ELK"), anyString());
        mockMvc.perform(delete("/api/ops/signal-sources/ELK").principal(new TestingAuthenticationToken("admin", null)))
                .andExpect(status().isBadRequest());

        assertPermission(SignalSourceController.class, "list", VIEW);
        assertPermission(SignalSourceController.class, "stats", VIEW);
        assertPermission(SignalSourceController.class, "create", "hasAuthority('ops:system-alert:create') or hasAuthority('ops:system-alert:manage')",
                String.class, SignalModels.SignalSourceRequest.class, org.springframework.security.core.Authentication.class);
        assertPermission(SignalSourceController.class, "update", "hasAuthority('ops:system-alert:update') or hasAuthority('ops:system-alert:manage')",
                String.class, SignalModels.SignalSourceRequest.class, org.springframework.security.core.Authentication.class);
        assertPermission(SignalSourceController.class, "delete", "hasAuthority('ops:system-alert:delete') or hasAuthority('ops:system-alert:manage')",
                String.class, org.springframework.security.core.Authentication.class);
    }

    private static void assertPermission(Class<?> controller, String methodName, String expected, Class<?>... params) throws Exception {
        Method method = controller.getMethod(methodName, params);
        PreAuthorize ann = method.getAnnotation(PreAuthorize.class);
        assertNotNull(ann, "缺少 @PreAuthorize: " + controller.getSimpleName() + "." + methodName);
        assertEquals(expected, ann.value());
    }
}
