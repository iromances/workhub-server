package cn.aslight.workhub.controller.ticket;

import cn.aslight.workhub.model.ticket.IterationTicketFilter;
import cn.aslight.workhub.model.ticket.TicketDashboardOverview;
import cn.aslight.workhub.model.ticket.TicketDashboardTrend;
import cn.aslight.workhub.service.ticket.TicketDashboardService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 巡检中心控制器契约与权限注解（REQ-8537152e）：读接口用工单中心的查看权限或「Agent团队」下「巡检中心」菜单的权限码（v1.16）。 */
class TicketDashboardControllerTest {
    private TicketDashboardService service;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        service = mock(TicketDashboardService.class);
        mockMvc = MockMvcBuilders.standaloneSetup(new TicketDashboardController(service)).build();
    }

    @Test
    void overviewBindsFiltersAndDefaultsToExcludingReleased() throws Exception {
        var now = LocalDateTime.of(2026, 12, 19, 2, 0);
        when(service.overview(IterationTicketFilter.dashboard("BL000012", "PROD", "AGENT_PATROL", true, true))).thenReturn(new TicketDashboardOverview(
                List.of(new TicketDashboardOverview.Severity("P0", 2, 1, 0)), 2, 1, 0, now));
        when(service.overview(IterationTicketFilter.dashboard(null, null, null, true, false))).thenReturn(new TicketDashboardOverview(
                List.of(new TicketDashboardOverview.Severity("P0", 0, 0, 0)), 0, 0, 0, now));

        mockMvc.perform(get("/api/iteration-tickets/dashboard/overview")
                        .param("businessLineCode", "BL000012").param("environmentCode", "PROD")
                        .param("sourceType", "AGENT_PATROL").param("includeReleased", "true"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.openTotal").value(2))
                .andExpect(jsonPath("$.data.respondOverdueTotal").value(1))
                .andExpect(jsonPath("$.data.severities[0].severity").value("P0"))
                .andExpect(jsonPath("$.data.severities[0].openCount").value(2))
                .andExpect(jsonPath("$.data.asOf").value("2026-12-19T02:00:00"));

        mockMvc.perform(get("/api/iteration-tickets/dashboard/overview"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.openTotal").value(0));
    }

    @Test
    void trendBindsDaysAndDefaultsToThirty() throws Exception {
        var now = LocalDateTime.of(2026, 12, 19, 2, 0);
        when(service.trend(7, IterationTicketFilter.dashboard("BL000012", null, null, false, true))).thenReturn(new TicketDashboardTrend(7, "2026-12-13", "2026-12-19",
                List.of(new TicketDashboardTrend.Point("2026-12-13", "P0", 1, 0, 3))));
        when(service.trend(30, IterationTicketFilter.dashboard(null, null, null, false, true))).thenReturn(new TicketDashboardTrend(30, "2026-11-20", "2026-12-19", List.of()));

        mockMvc.perform(get("/api/iteration-tickets/dashboard/trend").param("days", "7").param("businessLineCode", "BL000012"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.days").value(7))
                .andExpect(jsonPath("$.data.points[0].date").value("2026-12-13"))
                .andExpect(jsonPath("$.data.points[0].severity").value("P0"))
                .andExpect(jsonPath("$.data.points[0].newCount").value(1))
                .andExpect(jsonPath("$.data.points[0].closedCount").value(0))
                .andExpect(jsonPath("$.data.points[0].openCount").value(3));

        mockMvc.perform(get("/api/iteration-tickets/dashboard/trend"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.days").value(30))
                .andExpect(jsonPath("$.data.points").isEmpty());
    }

    @Test
    void endpointsAcceptTicketViewOrPatrolCenterView() throws Exception {
        assertPermission("overview", "hasAuthority('demand:ticket:view') or hasAuthority('agent:patrol-center:view')",
                String.class, String.class, String.class, boolean.class, String.class, String.class, boolean.class, LocalDateTime.class);
        assertPermission("trend", "hasAuthority('demand:ticket:view') or hasAuthority('agent:patrol-center:view')",
                int.class, String.class, String.class, String.class, boolean.class, String.class, String.class, boolean.class, LocalDateTime.class);
    }

    private static void assertPermission(String methodName, String expected, Class<?>... params) throws Exception {
        Method method = TicketDashboardController.class.getMethod(methodName, params);
        PreAuthorize ann = method.getAnnotation(PreAuthorize.class);
        assertNotNull(ann, "缺少 @PreAuthorize: " + methodName);
        assertEquals(expected, ann.value());
    }
}
