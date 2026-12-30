package cn.aslight.workhub.service.ticket;

import cn.aslight.workhub.dao.project.BusinessLineMapper;
import cn.aslight.workhub.model.ticket.IterationTicketFilter;
import cn.aslight.workhub.model.ticket.IterationTicketPageResponse;
import cn.aslight.workhub.service.ops.PatrolClosedLoopTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;

/** E10：用同一批工单对照卡片、分页 ID 集合、状态计数和清空筛选后的结果。 */
class TicketDashboardDrillTest extends PatrolClosedLoopTestBase {
    private TicketDashboardService dashboard;
    private IterationTicketService tickets;

    @BeforeEach
    void setUpDrill() {
        dashboard = new TicketDashboardService(ticketMapper, clock, ZoneId.of("Asia/Shanghai"));
        tickets = new IterationTicketService(ticketMapper, ticketLogMapper, mock(BusinessLineMapper.class),
                null, null, null, null, null, null, null, null, null, null, new ObjectMapper(), clock);
        jdbc.update("""
                INSERT INTO pm_iteration_ticket
                  (id, ticket_no, title, severity, status, business_line_code, environment_code, source_type, created_by)
                VALUES
                  (1, 'TK-1', '处理', 'P1', 'DEVELOPING', 'BL000012', 'PROD', 'AGENT_PATROL', 'tester'),
                  (2, 'TK-2', '测试', 'P1', 'TESTING',    'BL000012', 'PROD', 'AGENT_PATROL', 'tester'),
                  (3, 'TK-3', '上线', 'P1', 'RELEASED',   'BL000012', 'PROD', 'AGENT_PATROL', 'tester'),
                  (4, 'TK-4', '关闭', 'P1', 'CLOSED',     'BL000012', 'PROD', 'AGENT_PATROL', 'tester'),
                  (5, 'TK-5', '其他环境', 'P1', 'TESTING', 'BL000012', 'TEST', 'AGENT_PATROL', 'tester'),
                  (6, 'TK-6', '其他来源', 'P1', 'TESTING', 'BL000012', 'PROD', 'MANUAL', 'tester'),
                  (7, 'TK-7', '其他级别', 'P0', 'TESTING', 'BL000012', 'PROD', 'AGENT_PATROL', 'tester'),
                  (8, 'TK-8', '其他业务', 'P1', 'TESTING', 'BL000013', 'PROD', 'AGENT_PATROL', 'tester')
                """);
        jdbc.update("UPDATE pm_iteration_ticket SET created_at = '2026-12-18 01:00:00'");
    }

    @Test
    void drillMatchesCardAndStatusCountsAcrossPagesWithAndWithoutReleased() {
        for (boolean includeReleased : List.of(false, true)) {
            var overview = dashboard.overview("BL000012", "PROD", "AGENT_PATROL", includeReleased);
            var card = overview.severities().stream().filter(s -> "P1".equals(s.severity())).findFirst().orElseThrow();
            List<Long> expected = includeReleased ? List.of(1L, 2L, 3L) : List.of(1L, 2L);
            assertEquals(expected.size(), card.openCount());
            List<Long> ids = new ArrayList<>();
            for (int page = 1; page <= expected.size(); page++) {
                var result = drill(null, includeReleased, page);
                assertEquals(card.openCount(), result.total());
                assertEquals(card.openCount(), result.statusCounts().get("ALL"));
                assertEquals(0L, result.statusCounts().get("CLOSED"));
                assertEquals(includeReleased ? 1L : 0L, result.statusCounts().get("RELEASED"));
                assertEquals(1, result.items().size());
                ids.add(result.items().getFirst().id());
            }
            assertEquals(expected, ids.stream().sorted().toList());
        }
    }

    @Test
    void statusTabNarrowsItemsOnlyAndClearingDrillRestoresAllStates() {
        var testing = drill("TESTING", false, 1);
        assertEquals(1L, testing.total());
        assertEquals(2L, testing.items().getFirst().id());
        assertEquals(2L, testing.statusCounts().get("ALL"));
        assertEquals(0L, drill("CLOSED", true, 1).total());
        assertEquals(0L, drill("RELEASED", false, 1).total());
        assertEquals(1L, drill("RELEASED", true, 1).total());
        var all = tickets.list(null, null, null, null, null, null, null, null, null, false, 1, 20);
        assertEquals(8L, all.total());
        assertEquals(1L, all.statusCounts().get("CLOSED"));
        assertEquals(1L, all.statusCounts().get("RELEASED"));
    }

    private IterationTicketPageResponse drill(String status, boolean includeReleased, int page) {
        return tickets.list(status, new IterationTicketFilter("BL000012", "prod", null, "P1", "agent_patrol",
                null, null, null, false, true, includeReleased), null, page, 1);
    }
}
