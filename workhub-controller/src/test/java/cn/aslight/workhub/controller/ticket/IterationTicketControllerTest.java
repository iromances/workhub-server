package cn.aslight.workhub.controller.ticket;

import cn.aslight.workhub.model.ticket.*;
import cn.aslight.workhub.service.ticket.IterationTicketService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 迭代工单控制器契约与权限注解测试（REQ-2c66af44）。 */
class IterationTicketControllerTest {

    private IterationTicketService service;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        service = mock(IterationTicketService.class);
        mockMvc = MockMvcBuilders.standaloneSetup(new IterationTicketController(service))
                .setControllerAdvice(new cn.aslight.workhub.common.exception.GlobalExceptionHandler()).build();
    }

    @Test
    void listCreateAndTransitionEndpointsBindArgumentsAndReturnSuccess() throws Exception {
        var sample = sampleResponse(1L, "PENDING_DEV", "待开发");
        when(service.list("PENDING_DEV", new IterationTicketFilter("BL000000", null, "workhub-server", "P1",
                null, null, "ELK", "dev1", true, false, false), 7L, 1, 20))
                .thenReturn(new IterationTicketPageResponse(1, 1, 20, List.of(sample), Map.of("ALL", 1L, "PENDING_DEV", 1L)));
        when(service.createManual(any(), eq("admin"))).thenReturn(sample);
        when(service.transition(eq(1L), any(), eq("admin"))).thenReturn(sampleResponse(1L, "DEVELOPING", "开发中"));

        mockMvc.perform(get("/api/iteration-tickets")
                        .param("status", "PENDING_DEV")
                        .param("businessLineCode", "BL000000")
                        .param("systemName", "workhub-server")
                        .param("severity", "P1")
                        .param("keyword", "ELK")
                        .param("devOwner", "dev1")
                        .param("devUnassigned", "true")
                        .param("ticketId", "7"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.page").value(1))
                .andExpect(jsonPath("$.data.pageSize").value(20))
                .andExpect(jsonPath("$.data.items[0].ticketNo").value("TK-20261214-001"))
                .andExpect(jsonPath("$.data.items[0].systemName").value("workhub-server"))
                .andExpect(jsonPath("$.data.items[0].occurrenceCount").value(2))
                .andExpect(jsonPath("$.data.items[0].introducer.attributionStatus").value("VERIFIED"))
                .andExpect(jsonPath("$.data.items[0].introducer.authorName").value("cairui"));

        mockMvc.perform(post("/api/iteration-tickets")
                        .principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"title":"ELK 采集滞留","severity":"P1","businessLineCode":"BL000000"}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("PENDING_DEV"));

        mockMvc.perform(post("/api/iteration-tickets/1/transition")
                        .principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"expectedVersion":0,"action":"START_DEV","autoAiDev":false}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("DEVELOPING"));
    }

    @Test
    void patrolDetailExposesTheBusinessImpactSeparatelyFromTheSymptom() throws Exception {
        when(service.detail(1L)).thenReturn(sampleResponse(1L, "PENDING_DEV", "待开发", "账期对账单未生成。"));
        mockMvc.perform(get("/api/iteration-tickets/1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.problemSummary").value("现象"))
                .andExpect(jsonPath("$.data.impactSummary").value("账期对账单未生成。"))
                .andExpect(jsonPath("$.data.evidenceSummary").value("证据"));
    }

    @Test
    void drillPreservesOpenScopeAndReleasedChoice() throws Exception {
        mockMvc.perform(get("/api/iteration-tickets").param("openOnly", "true").param("includeReleased", "true")
                        .param("severity", "p1").param("environmentCode", "prod").param("sourceType", "agent_patrol"))
                .andExpect(status().isOk());
        verify(service).list(null, new IterationTicketFilter(null, "PROD", null, "P1", "AGENT_PATROL",
                null, null, null, false, true, true), null, 1, 20);
    }

    @Test
    void patrolPermissionOnlyAllowsScopeOptionsAndCannotReadTicketDetails() throws Exception {
        try (var context = new AnnotationConfigApplicationContext(SecurityConfig.class)) {
            var secured = MockMvcBuilders.standaloneSetup(context.getBean(IterationTicketController.class))
                    .setControllerAdvice(new cn.aslight.workhub.common.exception.GlobalExceptionHandler()).build();
            SecurityContextHolder.getContext().setAuthentication(
                    new TestingAuthenticationToken("patroller", null, "agent:patrol-center:view"));
            secured.perform(get("/api/iteration-tickets").param("openOnly", "true")).andExpect(status().isForbidden());
            secured.perform(get("/api/iteration-tickets/1")).andExpect(status().isForbidden());
            secured.perform(get("/api/iteration-tickets/options")).andExpect(status().isForbidden());
            secured.perform(get("/api/iteration-tickets/dashboard/options")).andExpect(status().isOk());
            SecurityContextHolder.getContext().setAuthentication(
                    new TestingAuthenticationToken("viewer", null, "demand:ticket:view"));
            secured.perform(get("/api/iteration-tickets/dashboard/options")).andExpect(status().isOk());
            secured.perform(get("/api/iteration-tickets").param("openOnly", "true")).andExpect(status().isOk());
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    @Configuration
    @EnableMethodSecurity
    static class SecurityConfig {
        @Bean IterationTicketController controller() {
            return new IterationTicketController(mock(IterationTicketService.class));
        }
    }

    @Test
    void acknowledgeBindsVersionAndOperator() throws Exception {
        when(service.acknowledge(eq(1L), eq(3L), eq("alice"))).thenReturn(sampleResponse(1L, "PENDING_DEV", "待开发"));

        mockMvc.perform(post("/api/iteration-tickets/1/acknowledge")
                        .principal(new TestingAuthenticationToken("alice", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"expectedVersion":3}
                                """))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.status").value("PENDING_DEV"))
                .andExpect(jsonPath("$.data.sla").doesNotExist());

        // 缺版本号：400
        mockMvc.perform(post("/api/iteration-tickets/1/acknowledge")
                        .principal(new TestingAuthenticationToken("alice", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void controllerEndpointsDeclareDemandTicketPermissions() throws Exception {
        assertPermission("list", "hasAuthority('demand:ticket:view')",
                String.class, String.class, String.class, String.class, String.class, String.class, String.class, String.class, String.class,
                Boolean.class, boolean.class, boolean.class, String.class, String.class, boolean.class, java.time.LocalDateTime.class,
                Long.class, int.class, int.class);
        assertPermission("options", "hasAuthority('demand:ticket:view')");
        assertPermission("detail", "hasAuthority('demand:ticket:view')", Long.class);
        assertPermission("create", "hasAuthority('demand:ticket:create')",
                IterationTicketCreateRequest.class, org.springframework.security.core.Authentication.class);
        assertPermission("update", "hasAuthority('demand:ticket:operate')",
                Long.class, IterationTicketUpdateRequest.class, org.springframework.security.core.Authentication.class);
        assertPermission("transition", "hasAuthority('demand:ticket:operate')",
                Long.class, IterationTicketTransitionRequest.class, org.springframework.security.core.Authentication.class);
        assertPermission("acknowledge", "hasAuthority('demand:ticket:operate')",
                Long.class, cn.aslight.workhub.model.ticket.TicketAcknowledgementRequest.class, org.springframework.security.core.Authentication.class);
        assertPermission("submitTestReview", "hasAuthority('demand:ticket:operate')",
                Long.class, Map.class, org.springframework.security.core.Authentication.class);
        assertPermission("triggerAiStage", "hasAuthority('demand:ticket:operate')",
                Long.class, IterationTicketAiTriggerRequest.class, org.springframework.security.core.Authentication.class);
    }

    private static void assertPermission(String methodName, String expected, Class<?>... params) throws Exception {
        Method method = IterationTicketController.class.getMethod(methodName, params);
        PreAuthorize ann = method.getAnnotation(PreAuthorize.class);
        assertNotNull(ann, "缺少 @PreAuthorize: " + methodName);
        assertEquals(expected, ann.value());
    }

    private static IterationTicketResponse sampleResponse(Long id, String status, String label) {
        return sampleResponse(id, status, label, null);
    }

    private static IterationTicketResponse sampleResponse(Long id, String status, String label, String impact) {
        var now = LocalDateTime.of(2026, 12, 14, 2, 0);
        return new IterationTicketResponse(
                id, "TK-20261214-001", "ELK 采集滞留", "P1", status, label,
                "BL000000", "工作台", "PROD", "workhub-server", impact == null ? "AGENT_CHAT" : "AGENT_PATROL",
                "agent-1", "自愈工程师", "conv-1", "run-1", null, "sig-1",
                "现象", impact, "证据", "根因", "建议", "dev1", "qa1", null, null,
                false, "workhub-server", null, null, null, null, null, null, null, null,
                null, false, null, null, null, false, null, null, false, null, null, null,
                null, null, null, false, null, null, null, null, null, false, null, null, null, null, null,
                null, "admin", 0L, now, now,
                2, now, new IterationTicketIntroducerResponse("scf-order", "OrderLimit.java", 88,
                        "89abcdef0123456789abcdef0123456789abcdef", "2026-11-28T17:42:10.000+08:00", "cairui", "cairui@xxt.com",
                        "202610190007 订单限额", "repository_blame 第 88 行", "VERIFIED", "cairui", "蔡锐"),
                List.of("START_DEV", "CLOSE"), List.of(), null);
    }
}
