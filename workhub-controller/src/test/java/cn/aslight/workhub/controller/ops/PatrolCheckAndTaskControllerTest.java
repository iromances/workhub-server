package cn.aslight.workhub.controller.ops;

import cn.aslight.workhub.common.exception.GlobalExceptionHandler;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels.LineReconcile;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels.MissingCheck;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels.PatrolReconcileView;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels.RequiredCheck;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels.SuperiorOption;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels.TaskBrief;
import cn.aslight.workhub.model.ops.signal.PatrolRequiredCheckEntity;
import cn.aslight.workhub.service.ops.patrol.PatrolCheckService;
import cn.aslight.workhub.service.ops.patrol.PatrolReconcileService;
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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 应检清单与巡检任务对账的接口契约与权限注解（REQ-8537152e，T-10、T-11）。写接口沿用系统预警的权限码；
 * v1.4 起读接口另接受「Agent团队」下「信号事件」菜单的权限码。
 */
class PatrolCheckAndTaskControllerTest {
    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 19, 2, 0);
    private static final String VIEW = "hasAuthority('ops:system-alert:view') or hasAuthority('ops:system-alert:manage')"
            + " or hasAuthority('agent:signal-incident:view')";
    private static final String UPDATE = "hasAuthority('ops:system-alert:update') or hasAuthority('ops:system-alert:manage')";

    private static PatrolRequiredCheckEntity check() {
        PatrolRequiredCheckEntity entity = new PatrolRequiredCheckEntity();
        entity.setId(5L);
        entity.setBusinessLineCode("BL000012");
        entity.setEnvironmentCode("PROD");
        entity.setCheckCode("XXL_JOB_FAILED");
        entity.setCategory("XXLJOB");
        entity.setTitle("检查定时任务是否有失败");
        entity.setDefaultSeverity("P1");
        entity.setEnabled(false);
        entity.setOrigin("INCIDENT");
        entity.setSourceTicketId(88L);
        entity.setProposedBy("boss-1");
        entity.setCreatedAt(T0);
        entity.setUpdatedAt(T0);
        return entity;
    }

    @Test
    void checkEndpointsBindArgumentsAndPassTheOperator() throws Exception {
        PatrolCheckService service = mock(PatrolCheckService.class);
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new PatrolCheckController(service))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        when(service.list(eq("BL000012"), isNull(), eq(true))).thenReturn(List.of(check()));
        mockMvc.perform(get("/api/ops/patrol-checks").param("businessLineCode", "BL000012").param("pendingOnly", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].checkCode").value("XXL_JOB_FAILED"))
                .andExpect(jsonPath("$.data[0].enabled").value(false))
                .andExpect(jsonPath("$.data[0].origin").value("INCIDENT"))
                .andExpect(jsonPath("$.data[0].sourceTicketId").value(88));
        // 不传 pendingOnly 时列出全部
        mockMvc.perform(get("/api/ops/patrol-checks")).andExpect(status().isOk());
        verify(service).list(isNull(), isNull(), eq(false));

        when(service.create(any(), eq("admin"))).thenReturn(check());
        mockMvc.perform(post("/api/ops/patrol-checks").principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"businessLineCode":"BL000012","environmentCode":"prod","checkCode":"xxl_job_failed","category":"XXLJOB",
                                 "title":"检查定时任务是否有失败","params":"{\\"window\\":\\"1h\\"}","evidenceRequirement":"截图执行器日志",
                                 "defaultSeverity":"p2","enabled":true,"sortOrder":20,"remark":"上线后必查"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(5));
        ArgumentCaptor<PatrolCheckModels.PatrolCheckRequest> created = ArgumentCaptor.forClass(PatrolCheckModels.PatrolCheckRequest.class);
        verify(service).create(created.capture(), eq("admin"));
        assertEquals("prod", created.getValue().environmentCode(), "原样交给服务，由服务统一成大写");
        assertEquals("xxl_job_failed", created.getValue().checkCode());
        assertEquals("{\"window\":\"1h\"}", created.getValue().params(), "参数是合法 JSON 时原样透传");
        assertEquals(20, created.getValue().sortOrder());
        assertEquals(true, created.getValue().enabled());

        when(service.update(eq(5L), any(), eq("admin"))).thenReturn(check());
        mockMvc.perform(put("/api/ops/patrol-checks/5").principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"businessLineCode\":\"BL000012\",\"environmentCode\":\"PROD\",\"title\":\"改\",\"category\":\"XXLJOB\"}"))
                .andExpect(status().isOk());
        verify(service).update(eq(5L), any(), eq("admin"));

        when(service.confirm(eq(5L), eq("ops"))).thenReturn(check());
        mockMvc.perform(post("/api/ops/patrol-checks/5/confirm").principal(new TestingAuthenticationToken("ops", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(5));
        verify(service).confirm(5L, "ops");

        mockMvc.perform(delete("/api/ops/patrol-checks/5").principal(new TestingAuthenticationToken("admin", null)))
                .andExpect(status().isOk());
        verify(service).delete(5L, "admin");

        when(service.create(any(), anyString())).thenThrow(new IllegalArgumentException("检查项编号须是 1 到 64 位的大写字母、数字或下划线，并以字母开头"));
        mockMvc.perform(post("/api/ops/patrol-checks").principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"businessLineCode\":\"BL000012\",\"environmentCode\":\"PROD\",\"checkCode\":\"bad-code\",\"category\":\"X\",\"title\":\"t\"}"))
                .andExpect(status().isBadRequest());

        assertPermission(PatrolCheckController.class, "list", VIEW, String.class, String.class, boolean.class);
        assertPermission(PatrolCheckController.class, "create", "hasAuthority('ops:system-alert:create') or hasAuthority('ops:system-alert:manage')",
                PatrolCheckModels.PatrolCheckRequest.class, org.springframework.security.core.Authentication.class);
        assertPermission(PatrolCheckController.class, "update", UPDATE, long.class, PatrolCheckModels.PatrolCheckRequest.class,
                org.springframework.security.core.Authentication.class);
        assertPermission(PatrolCheckController.class, "confirm", UPDATE, long.class, org.springframework.security.core.Authentication.class);
        assertPermission(PatrolCheckController.class, "delete", "hasAuthority('ops:system-alert:delete') or hasAuthority('ops:system-alert:manage')",
                long.class, org.springframework.security.core.Authentication.class);
    }

    @Test
    void taskEndpointsReturnTheSuperiorsAndTheReconcileView() throws Exception {
        PatrolReconcileService service = mock(PatrolReconcileService.class);
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new PatrolTaskController(service))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        when(service.superiors()).thenReturn(List.of(new SuperiorOption("boss-1", "巡检负责人", true, 2)));
        mockMvc.perform(get("/api/ops/patrol-tasks/superiors"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].agentId").value("boss-1"))
                .andExpect(jsonPath("$.data[0].subordinates").value(2))
                .andExpect(jsonPath("$.data[0].enabled").value(true));

        LineReconcile line = new LineReconcile("BL000012", "PROD", "agent-1", "巡检员工甲", List.of(new RequiredCheck("A", "检查 A", "P1")),
                "CRON 0 * * * * ? Asia/Shanghai", 3, 2, List.of(new TaskBrief(9L, "PT20261219-0009", "SCHEDULE", "REPORTED", T0, T0,
                List.of(new MissingCheck("A", "检查 A", "NOT_VERIFIED")), null)), List.of(), 4, 1, 0, 2, false);
        when(service.view(eq("boss-1"), eq(12))).thenReturn(new PatrolReconcileView("boss-1", "巡检负责人", 12, T0.minusHours(12), T0, List.of(line)));
        mockMvc.perform(get("/api/ops/patrol-tasks/reconcile").param("agentId", "boss-1").param("hours", "12"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.superiorName").value("巡检负责人"))
                .andExpect(jsonPath("$.data.windowHours").value(12))
                .andExpect(jsonPath("$.data.lines[0].subordinateName").value("巡检员工甲"))
                .andExpect(jsonPath("$.data.lines[0].scheduledTasks").value(3))
                .andExpect(jsonPath("$.data.lines[0].reportedTasks").value(2))
                .andExpect(jsonPath("$.data.lines[0].missing[0].taskNo").value("PT20261219-0009"))
                .andExpect(jsonPath("$.data.lines[0].missing[0].missing[0].reason").value("NOT_VERIFIED"))
                .andExpect(jsonPath("$.data.lines[0].pendingIncidents").value(1))
                .andExpect(jsonPath("$.data.lines[0].backlog").value(false));

        // 不传窗口取服务里配置的默认窗口
        mockMvc.perform(get("/api/ops/patrol-tasks/reconcile").param("agentId", "boss-1")).andExpect(status().isOk());
        verify(service).view("boss-1", null);

        when(service.view(eq("nobody"), isNull())).thenThrow(new IllegalArgumentException("数字员工不存在: nobody"));
        mockMvc.perform(get("/api/ops/patrol-tasks/reconcile").param("agentId", "nobody")).andExpect(status().isBadRequest());
        // agentId 必填：缺了就是 400
        mockMvc.perform(get("/api/ops/patrol-tasks/reconcile")).andExpect(status().isBadRequest());

        assertPermission(PatrolTaskController.class, "superiors", VIEW);
        assertPermission(PatrolTaskController.class, "reconcile", VIEW, String.class, Integer.class);
    }

    private static void assertPermission(Class<?> controller, String methodName, String expected, Class<?>... params) throws Exception {
        Method method = controller.getMethod(methodName, params);
        PreAuthorize ann = method.getAnnotation(PreAuthorize.class);
        assertNotNull(ann, "缺少 @PreAuthorize: " + controller.getSimpleName() + "." + methodName);
        assertEquals(expected, ann.value());
    }
}
