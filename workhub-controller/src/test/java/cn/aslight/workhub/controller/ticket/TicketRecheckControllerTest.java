package cn.aslight.workhub.controller.ticket;

import cn.aslight.workhub.common.exception.GlobalExceptionHandler;
import cn.aslight.workhub.model.ticket.TicketRecheckEntity;
import cn.aslight.workhub.model.ticket.TicketRecheckModels.RecheckView;
import cn.aslight.workhub.model.ticket.TicketRecheckModels.TriggerRequest;
import cn.aslight.workhub.service.ticket.TicketRecheckService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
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
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 工单复查与基线回流的接口契约与权限注解（REQ-8537152e，T-12）。 */
class TicketRecheckControllerTest {
    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 19, 2, 0);

    @Test
    void rechecksListTheRoundsAndTriggerManually() throws Exception {
        TicketRecheckService service = mock(TicketRecheckService.class);
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new TicketRecheckController(service))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
        TicketRecheckEntity first = new TicketRecheckEntity();
        first.setId(3L);
        first.setTriggerStatus("PENDING_RELEASE");
        first.setStatus("RESOLVED");
        first.setFinishedAt(T0);
        when(service.view(7L)).thenReturn(new RecheckView(7L, 2, T0, T0, true, List.of(first)));
        mockMvc.perform(get("/api/iteration-tickets/7/rechecks"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ticketId").value(7))
                .andExpect(jsonPath("$.data.count").value(2))
                .andExpect(jsonPath("$.data.passedAt").value("2026-12-19T02:00:00"))
                .andExpect(jsonPath("$.data.recoveredAt").value("2026-12-19T02:00:00"))
                .andExpect(jsonPath("$.data.backflowProposed").value(true))
                .andExpect(jsonPath("$.data.items[0].triggerStatus").value("PENDING_RELEASE"))
                .andExpect(jsonPath("$.data.items[0].status").value("RESOLVED"));

        when(service.triggerManually(eq(7L), any())).thenReturn(first);
        mockMvc.perform(post("/api/iteration-tickets/7/rechecks").principal(new TestingAuthenticationToken("ops", null))
                        .contentType("application/json")
                        .content("{\"triggerStatus\":\"RELEASED\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(3));
        ArgumentCaptor<TriggerRequest> request = ArgumentCaptor.forClass(TriggerRequest.class);
        verify(service).triggerManually(eq(7L), request.capture());
        assertEquals("RELEASED", request.getValue().triggerStatus());
        // 不带请求体也可以：取工单当前的状态
        mockMvc.perform(post("/api/iteration-tickets/7/rechecks").principal(new TestingAuthenticationToken("ops", null)))
                .andExpect(status().isOk());

        when(service.triggerManually(eq(8L), isNull())).thenThrow(new IllegalArgumentException("工单复查的开关没有打开（workhub.patrol.recheck.enabled）"));
        mockMvc.perform(post("/api/iteration-tickets/8/rechecks").principal(new TestingAuthenticationToken("ops", null)))
                .andExpect(status().isBadRequest());
        when(service.view(9L)).thenThrow(new IllegalArgumentException("工单不存在: 9"));
        mockMvc.perform(get("/api/iteration-tickets/9/rechecks")).andExpect(status().isBadRequest());

        assertPermission("rechecks", "hasAuthority('demand:ticket:view')", Long.class);
        assertPermission("trigger", "hasAuthority('demand:ticket:operate')", Long.class, TriggerRequest.class, org.springframework.security.core.Authentication.class);
        assertPermission("propose", "hasAuthority('ops:system-alert:create') or hasAuthority('ops:system-alert:manage')",
                Long.class, org.springframework.security.core.Authentication.class);
    }

    private static void assertPermission(String methodName, String expected, Class<?>... params) throws Exception {
        Method method = TicketRecheckController.class.getMethod(methodName, params);
        PreAuthorize ann = method.getAnnotation(PreAuthorize.class);
        assertNotNull(ann, "缺少 @PreAuthorize: " + methodName);
        assertEquals(expected, ann.value());
    }
}
