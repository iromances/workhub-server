package cn.aslight.workhub.controller.ops;

import cn.aslight.workhub.common.exception.GlobalExceptionHandler;
import cn.aslight.workhub.dao.ops.signal.MonitorStatusTransitionMapper;
import cn.aslight.workhub.model.ops.signal.MonitorStatusTransitionEntity;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels.MissingCheck;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels.PatrolTaskResponse;
import cn.aslight.workhub.model.ops.signal.PatrolCheckModels.RequiredCheck;
import cn.aslight.workhub.model.ops.signal.SignalFingerprintEntity;
import cn.aslight.workhub.model.ops.signal.SignalMergeRuleEntity;
import cn.aslight.workhub.model.ops.signal.SignalModels;
import cn.aslight.workhub.service.ops.signal.SignalQueryService;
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
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * 信号事件、批次、指纹字典与归并特例的接口契约与权限注解（REQ-8537152e，T-09）。
 * 写接口沿用系统预警的权限码；v1.4 起读接口另接受「Agent团队」下「信号事件」菜单的权限码。
 */
class SignalIncidentControllerTest {
    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 19, 2, 0);
    private SignalQueryService service;
    private MonitorStatusTransitionMapper transitions;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        service = mock(SignalQueryService.class);
        transitions = mock(MonitorStatusTransitionMapper.class);
        mockMvc = MockMvcBuilders.standaloneSetup(new SignalIncidentController(service, transitions))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    private static SignalModels.SignalIncidentResponse incident(long id) {
        return new SignalModels.SignalIncidentResponse(id, new SignalModels.SignalEventSummary(1L, 5L, 3L, 1L, 11L, 2L, T0),
                "LOG", "ELK", null, null, "fp-" + id, "BL000012", "PROD", "demo-pay",
                "ACTIVE", "NEW", T0, T0, 3L, 2, 10L, "订单 123 扣款失败", "java.lang.IllegalStateException", "com.demo.pay.PayService.deduct",
                "cn.demo.PayService", "订单 <N> 扣款失败", null, 99L, null, null, null, null, true, 1, null, null, null, null,
                null, null, null, T0, "ACTIVE", 0, 0, null, null, null, null, null, null);
    }

    @Test
    void listAndDetailBindFiltersAndReturnTheEnvelope() throws Exception {
        when(service.incidents(eq("BL000012"), eq("PROD"), eq("ACTIVE"), eq("NEW"), eq("demo-pay"), eq("订单"), eq(2), eq(10)))
                .thenReturn(new SignalModels.Page<>(11, List.of(incident(5))));
        mockMvc.perform(get("/api/ops/signal-incidents").param("businessLineCode", "BL000012").param("environmentCode", "PROD")
                        .param("status", "ACTIVE").param("reason", "NEW").param("serviceName", "demo-pay").param("keyword", "订单")
                        .param("page", "2").param("pageSize", "10"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(11))
                .andExpect(jsonPath("$.data.items[0].id").value(5))
                .andExpect(jsonPath("$.data.items[0].summary.eventId").value(1))
                .andExpect(jsonPath("$.data.items[0].summary.totalSignalCount").value(11))
                .andExpect(jsonPath("$.data.items[0].summary.mergedCount").value(1))
                .andExpect(jsonPath("$.data.items[0].fingerprint").value("fp-5"))
                .andExpect(jsonPath("$.data.items[0].pendingDispatch").value(true))
                .andExpect(jsonPath("$.data.items[0].messageTemplate").value("订单 <N> 扣款失败"));
        verify(service).incidents("BL000012", "PROD", "ACTIVE", "NEW", "demo-pay", "订单", 2, 10);

        // 不带任何筛选参数时用默认分页
        when(service.incidents(null, null, null, null, null, null, 1, 20)).thenReturn(new SignalModels.Page<>(0, List.of()));
        mockMvc.perform(get("/api/ops/signal-incidents"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(0));

        var detail = new SignalModels.SignalIncidentDetail(incident(5), List.of(), List.of(incident(4)), List.of(), null, 1L);
        when(service.incident(5L)).thenReturn(detail);
        mockMvc.perform(get("/api/ops/signal-incidents/5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.incident.id").value(5))
                .andExpect(jsonPath("$.data.history[0].id").value(4))
                .andExpect(jsonPath("$.data.currentBatch").doesNotExist());

        when(service.history(5L, 2)).thenReturn(new SignalModels.Page<>(21, List.of(incident(1))));
        mockMvc.perform(get("/api/ops/signal-incidents/5/history").param("page", "2"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(21))
                .andExpect(jsonPath("$.data.items[0].id").value(1));
    }

    @Test
    void resolvePassesCurrentOperatorAndReason() throws Exception {
        when(service.resolve(5L, "已修复", "ops")).thenReturn(incident(5));
        mockMvc.perform(post("/api/ops/signal-incidents/5/resolve").principal(new TestingAuthenticationToken("ops", null))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"reason\":\"已修复\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.phase").value("ACTIVE"));
        verify(service).resolve(5L, "已修复", "ops");
    }

    @Test
    void dismissFeedbackAndCategorizePassTheOperatorAndTheBody() throws Exception {
        when(service.dismiss(eq(5L), any(), eq("admin"))).thenReturn(incident(5));
        mockMvc.perform(post("/api/ops/signal-incidents/5/dismiss").principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"reason\":\"业务校验报错，不是故障\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(5));
        verify(service).dismiss(5L, "业务校验报错，不是故障", "admin");

        mockMvc.perform(post("/api/ops/signal-incidents/5/dismiss").principal(new TestingAuthenticationToken("admin", null)))
                .andExpect(status().isOk());
        verify(service).dismiss(5L, null, "admin");

        SignalMergeRuleEntity rule = new SignalMergeRuleEntity();
        rule.setId(3L);
        rule.setMatchType("LOGGER");
        rule.setMatchValue("cn.demo.PayService");
        rule.setEnabled(true);
        when(service.feedback(eq(5L), any(), eq("admin"))).thenReturn(rule);
        mockMvc.perform(post("/api/ops/signal-incidents/5/feedback").principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"MERGE\",\"targetIncidentId\":4,\"note\":\"同一个问题\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(3))
                .andExpect(jsonPath("$.data.matchType").value("LOGGER"));
        ArgumentCaptor<SignalModels.SignalFeedback> feedback = ArgumentCaptor.forClass(SignalModels.SignalFeedback.class);
        verify(service).feedback(eq(5L), feedback.capture(), eq("admin"));
        assertEquals("MERGE", feedback.getValue().action());
        assertEquals(4L, feedback.getValue().targetIncidentId());
        assertEquals("同一个问题", feedback.getValue().note());

        SignalFingerprintEntity dict = new SignalFingerprintEntity();
        dict.setId(9L);
        dict.setCategory("NOISE");
        when(service.categorize(eq(9L), any(), eq("admin"))).thenReturn(dict);
        mockMvc.perform(put("/api/ops/signal-incidents/fingerprints/9").principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"category\":\"noise\",\"handlingNote\":\"校验报错\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.category").value("NOISE"));
        ArgumentCaptor<SignalModels.SignalCategoryRequest> category = ArgumentCaptor.forClass(SignalModels.SignalCategoryRequest.class);
        verify(service).categorize(eq(9L), category.capture(), eq("admin"));
        assertEquals("noise", category.getValue().category());
        assertEquals("校验报错", category.getValue().handlingNote());
    }

    @Test
    void batchesTasksAndFingerprintsArePagedAndTransitionsClampTheLimit() throws Exception {
        SignalModels.SignalBatchResponse batch = batch(7L);
        when(service.batches(eq("BL000012"), isNull(), eq("QUEUED"), eq(1), eq(20))).thenReturn(new SignalModels.Page<>(1, List.of(batch)));
        mockMvc.perform(get("/api/ops/signal-incidents/batches").param("businessLineCode", "BL000012").param("status", "QUEUED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].id").value(7))
                .andExpect(jsonPath("$.data.items[0].items[0].incidentId").value(5));
        when(service.batch(7L)).thenReturn(batch);
        mockMvc.perform(get("/api/ops/signal-incidents/batches/7"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.sourceRef").value("SIGNAL:BL000012:PROD:1:1"));

        // 巡检任务：应检清单快照与缺项是解析好的数组，不再是 JSON 字符串
        PatrolTaskResponse task = new PatrolTaskResponse(3L, "PT20261219-0003", "SCHEDULE", "BL000012", "PROD", null, T0.minusHours(1), T0,
                List.of(new RequiredCheck("A", "检查 A", "P1")), T0.plusHours(1), "agent-1", "巡检员工甲", null, "REPORTED",
                List.of(new MissingCheck("A", "检查 A", "MISSING")), "run-1", "report-1", T0, T0, T0.plusMinutes(5), null);
        when(service.tasks(eq("SCHEDULE"), isNull(), isNull(), eq("REPORTED"), eq(1), eq(20))).thenReturn(new SignalModels.Page<>(1, List.of(task)));
        mockMvc.perform(get("/api/ops/signal-incidents/tasks").param("triggerType", "SCHEDULE").param("status", "REPORTED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].taskNo").value("PT20261219-0003"))
                .andExpect(jsonPath("$.data.items[0].agentName").value("巡检员工甲"))
                .andExpect(jsonPath("$.data.items[0].requiredChecks[0].code").value("A"))
                .andExpect(jsonPath("$.data.items[0].missing[0].reason").value("MISSING"))
                .andExpect(jsonPath("$.data.items[0].exceptionReportedAt").doesNotExist());

        SignalFingerprintEntity dict = new SignalFingerprintEntity();
        dict.setId(9L);
        when(service.dictionary(isNull(), eq("PROD"), eq("NOISE"), eq("demo"), eq(1), eq(50))).thenReturn(new SignalModels.Page<>(1, List.of(dict)));
        mockMvc.perform(get("/api/ops/signal-incidents/fingerprints").param("environmentCode", "PROD").param("category", "NOISE")
                        .param("keyword", "demo").param("pageSize", "50"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[0].id").value(9));

        MonitorStatusTransitionEntity transition = new MonitorStatusTransitionEntity();
        transition.setId(1L);
        when(transitions.listRecent(isNull(), isNull(), isNull(), anyInt())).thenReturn(List.of(transition));
        mockMvc.perform(get("/api/ops/signal-incidents/transitions").param("limit", "500"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value(1));
        mockMvc.perform(get("/api/ops/signal-incidents/transitions").param("limit", "0"));
        verify(transitions).listRecent(null, null, null, 200);
        verify(transitions).listRecent(null, null, null, 1);
    }

    /** 批次响应是个很长的记录，这里只填断言用到的字段。 */
    private static SignalModels.SignalBatchResponse batch(Long id) {
        return new SignalModels.SignalBatchResponse(id, "BL000012", "PROD", "agent-1", "巡检员工甲", "conv-1",
                "SIGNAL:BL000012:PROD:1:1", 1, "QUEUED", false, T0, null, null, "run-1", null, null, null, null, null,
                List.of(new SignalModels.SignalBatchResponse.SignalBatchItem(1L, 5L, 1, "e1", "fp-5", "demo-pay", "ACTIVE", null, null, "ACTIVE")));
    }

    @Test
    void mergeRulesAreMaintainedThroughTheApi() throws Exception {
        SignalMergeRuleEntity rule = new SignalMergeRuleEntity();
        rule.setId(3L);
        rule.setMatchType("LOGGER");
        rule.setMatchValue("cn.demo.PayService");
        rule.setEnabled(true);
        when(service.rules()).thenReturn(List.of(rule));
        mockMvc.perform(get("/api/ops/signal-incidents/merge-rules"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value(3));

        when(service.createRule(any(), eq("admin"))).thenReturn(rule);
        mockMvc.perform(post("/api/ops/signal-incidents/merge-rules").principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"matchType\":\"LOGGER\",\"matchValue\":\"cn.demo.PayService\",\"extraReplacements\":\"[[\\\"\\\\\\\\d+\\\", \\\"<N>\\\"]]\",\"enabled\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(3));
        ArgumentCaptor<SignalModels.SignalMergeRuleRequest> created = ArgumentCaptor.forClass(SignalModels.SignalMergeRuleRequest.class);
        verify(service).createRule(created.capture(), eq("admin"));
        assertEquals("LOGGER", created.getValue().matchType());
        assertEquals("[[\"\\\\d+\", \"<N>\"]]", created.getValue().extraReplacements());

        when(service.updateRule(eq(3L), any(), eq("admin"))).thenReturn(rule);
        mockMvc.perform(put("/api/ops/signal-incidents/merge-rules/3").principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"matchType\":\"LOGGER\",\"matchValue\":\"cn.demo.PayService\"}"))
                .andExpect(status().isOk());
        verify(service).updateRule(eq(3L), any(), eq("admin"));

        mockMvc.perform(delete("/api/ops/signal-incidents/merge-rules/3").principal(new TestingAuthenticationToken("admin", null)))
                .andExpect(status().isOk());
        verify(service).deleteRule(3L, "admin");
    }

    @Test
    void serviceErrorsBecomeBadRequestAndPermissionsFollowSystemAlert() throws Exception {
        when(service.incident(99999L)).thenThrow(new IllegalArgumentException("事件不存在: 99999"));
        mockMvc.perform(get("/api/ops/signal-incidents/99999")).andExpect(status().isBadRequest());
        when(service.feedback(anyLong(), any(), anyString())).thenThrow(new IllegalArgumentException("请选择反馈类型与对照的事件"));
        mockMvc.perform(post("/api/ops/signal-incidents/5/feedback").principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"action\":\"MERGE\"}"))
                .andExpect(status().isBadRequest());
        verify(service, never()).dismiss(anyLong(), any(), any());

        String view = "hasAuthority('ops:system-alert:view') or hasAuthority('ops:system-alert:manage')"
                + " or hasAuthority('agent:signal-incident:view')";
        assertPermission("incidents", view, String.class, String.class, String.class, String.class, String.class, String.class, int.class, int.class);
        assertPermission("incident", view, long.class);
        assertPermission("history", view, long.class, int.class);
        assertPermission("batches", view, String.class, String.class, String.class, int.class, int.class);
        assertPermission("batch", view, long.class);
        assertPermission("tasks", view, String.class, String.class, String.class, String.class, int.class, int.class);
        assertPermission("fingerprints", view, String.class, String.class, String.class, String.class, int.class, int.class);
        assertPermission("rules", view);
        assertPermission("transitions", view, String.class, String.class, String.class, int.class);
        assertPermission("dismiss", "hasAuthority('ops:system-alert:update') or hasAuthority('ops:system-alert:manage')",
                long.class, SignalModels.SignalDismissRequest.class, org.springframework.security.core.Authentication.class);
        assertPermission("feedback", "hasAuthority('ops:system-alert:update') or hasAuthority('ops:system-alert:manage')",
                long.class, SignalModels.SignalFeedback.class, org.springframework.security.core.Authentication.class);
        assertPermission("categorize", "hasAuthority('ops:system-alert:update') or hasAuthority('ops:system-alert:manage')",
                long.class, SignalModels.SignalCategoryRequest.class, org.springframework.security.core.Authentication.class);
        assertPermission("createRule", "hasAuthority('ops:system-alert:create') or hasAuthority('ops:system-alert:manage')",
                SignalModels.SignalMergeRuleRequest.class, org.springframework.security.core.Authentication.class);
        assertPermission("updateRule", "hasAuthority('ops:system-alert:update') or hasAuthority('ops:system-alert:manage')",
                long.class, SignalModels.SignalMergeRuleRequest.class, org.springframework.security.core.Authentication.class);
        assertPermission("deleteRule", "hasAuthority('ops:system-alert:delete') or hasAuthority('ops:system-alert:manage')",
                long.class, org.springframework.security.core.Authentication.class);
        assertNotNull(SignalIncidentController.class.getAnnotation(org.springframework.web.bind.annotation.RequestMapping.class));
    }

    private static void assertPermission(String methodName, String expected, Class<?>... params) throws Exception {
        Method method = SignalIncidentController.class.getMethod(methodName, params);
        PreAuthorize ann = method.getAnnotation(PreAuthorize.class);
        assertNotNull(ann, "缺少 @PreAuthorize: " + methodName);
        assertEquals(expected, ann.value());
    }
}
