package cn.aslight.workhub.service.ticket;

import cn.aslight.workhub.model.ticket.IterationTicketEntity;
import cn.aslight.workhub.model.ticket.TicketDashboardOverview;
import cn.aslight.workhub.model.ticket.TicketDashboardTrend;
import cn.aslight.workhub.service.ops.PatrolClosedLoopTestBase;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * 巡检中心（REQ-8537152e，v1.16 前叫问题驾驶舱）。当前时间 2026-12-19T02:00Z，服务器时区东八区（本地 12-19 10:00）。
 * 工单时间是 UTC，趋势按本地日期切分。
 */
class TicketDashboardServiceTest extends PatrolClosedLoopTestBase {
    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 19, 2, 0);
    private TicketDashboardService service;

    @BeforeEach
    void setUpDashboard() {
        service = new TicketDashboardService(ticketMapper, clock, ZoneId.of("Asia/Shanghai"));
        // 已关闭的 P0：12-18 凌晨创建（本地），12-19 凌晨关闭
        insert("BL000013", "P0", "CLOSED", "MANUAL", "2026-12-17T18:30:00", "2026-12-18T20:00:00", null, null, null);
        // 处理中的 P0：没人确认，响应已超时，解决时限未到
        insert("BL000012", "P0", "DEVELOPING", "MANUAL", "2026-12-18T19:00:00", null, null, "2026-12-19T01:00:00", "2026-12-19T06:00:00");
        // 测试中的 P1：窗口之前创建的老工单，已确认，解决已超时
        insert("BL000012", "P1", "TESTING", "AGENT_PATROL", "2026-12-10T00:00:00", null, "2026-12-10T01:00:00", "2026-12-10T00:30:00", "2026-12-18T00:00:00");
        // 已关闭的 P1：12-01 创建，12-17 傍晚关闭（本地）
        insert("BL000013", "P1", "CLOSED", "MANUAL", "2026-12-01T00:00:00", "2026-12-17T10:00:00", null, null, null);
        // 已关闭的 P2：整个窗口之前就关掉了，不出现在近 3 天的趋势里
        insert("BL000013", "P2", "CLOSED", "MANUAL", "2026-12-01T00:00:00", "2026-12-10T10:00:00", null, null, null);
        // 已上线的 P1：默认不算当前问题
        insert("BL000012", "P1", "RELEASED", "AGENT_PATROL", "2026-12-18T20:00:00", null, null, null, null);
    }

    @Test
    void overviewCountsOpenTicketsPerSeverityWithOverdueBreakdown() {
        var overview = service.overview(null, null, null, false);

        assertEquals(List.of(new TicketDashboardOverview.Severity("P0", 1, 1, 0),
                new TicketDashboardOverview.Severity("P1", 1, 0, 1),
                new TicketDashboardOverview.Severity("P2", 0, 0, 0),
                new TicketDashboardOverview.Severity("P3", 0, 0, 0)), overview.severities());
        assertEquals(2, overview.openTotal(), "已关闭与已上线都不算当前问题");
        assertEquals(1, overview.respondOverdueTotal());
        assertEquals(1, overview.resolveOverdueTotal());
        assertEquals(NOW, overview.asOf());
    }

    @Test
    void overviewCanIncludeReleasedAndFiltersByLineAndSource() {
        var withReleased = service.overview(null, null, null, true);
        assertEquals(3, withReleased.openTotal());
        assertEquals(2, withReleased.severities().get(1).openCount());
        assertEquals(1, withReleased.resolveOverdueTotal(), "已上线的工单没有到期时间，不算超时");

        var line = service.overview("BL000012", null, null, false);
        assertEquals(2, line.openTotal());
        assertEquals(0, service.overview("BL000013", null, null, false).openTotal(), "该业务线的工单都已关闭");

        var patrol = service.overview(null, null, "AGENT_PATROL", false);
        assertEquals(List.of(new TicketDashboardOverview.Severity("P0", 0, 0, 0),
                new TicketDashboardOverview.Severity("P1", 1, 0, 1),
                new TicketDashboardOverview.Severity("P2", 0, 0, 0),
                new TicketDashboardOverview.Severity("P3", 0, 0, 0)), patrol.severities());

        assertEquals(0, service.overview(null, "TEST", null, false).openTotal(), "所有工单都是生产环境");
    }

    @Test
    void trendCountsNewClosedAndOpenPerLocalDay() {
        var trend = service.trend(3, null, null, null);

        assertEquals(3, trend.days());
        assertEquals("2026-12-17", trend.fromDate());
        assertEquals("2026-12-19", trend.toDate());
        assertEquals(List.of(
                point("2026-12-17", "P0", 0, 0, 0), point("2026-12-17", "P1", 0, 1, 1), point("2026-12-17", "P2", 0, 0, 0), point("2026-12-17", "P3", 0, 0, 0),
                point("2026-12-18", "P0", 1, 0, 1), point("2026-12-18", "P1", 0, 0, 1), point("2026-12-18", "P2", 0, 0, 0), point("2026-12-18", "P3", 0, 0, 0),
                point("2026-12-19", "P0", 1, 1, 1), point("2026-12-19", "P1", 1, 0, 2), point("2026-12-19", "P2", 0, 0, 0), point("2026-12-19", "P3", 0, 0, 0)),
                trend.points());
    }

    @Test
    void trendKeepsTicketsOpenedBeforeTheWindowAsTheOpeningBaseline() {
        var trend = service.trend(3, "BL000012", null, null);

        // P1：12-10 创建的老工单是首日基数，12-19 新增一张已上线的；P0：12-19 新增一张
        assertEquals(List.of(
                point("2026-12-17", "P0", 0, 0, 0), point("2026-12-17", "P1", 0, 0, 1), point("2026-12-17", "P2", 0, 0, 0), point("2026-12-17", "P3", 0, 0, 0),
                point("2026-12-18", "P0", 0, 0, 0), point("2026-12-18", "P1", 0, 0, 1), point("2026-12-18", "P2", 0, 0, 0), point("2026-12-18", "P3", 0, 0, 0),
                point("2026-12-19", "P0", 1, 0, 1), point("2026-12-19", "P1", 1, 0, 2), point("2026-12-19", "P2", 0, 0, 0), point("2026-12-19", "P3", 0, 0, 0)),
                trend.points());
    }

    @Test
    void trendWindowIsClampedToOneToNinetyDays() {
        var wide = service.trend(400, null, null, null);
        assertEquals(90, wide.days());
        assertEquals("2026-09-21", wide.fromDate());
        assertEquals(360, wide.points().size());

        var single = service.trend(0, "BL000012", null, null);
        assertEquals(1, single.days());
        assertEquals("2026-12-19", single.fromDate());
        assertEquals(List.of(point("2026-12-19", "P0", 1, 0, 1), point("2026-12-19", "P1", 1, 0, 2), point("2026-12-19", "P2", 0, 0, 0), point("2026-12-19", "P3", 0, 0, 0)),
                single.points());
    }

    @Test
    void snapshotsKeepPastDaysWhenPriorityChangesTicketClosesReopensAndReleases() {
        insert("BL090000", "P2", "PENDING_DEV", "AGENT_PATROL", "2026-12-14T02:00:00", null, null, null, null);
        Long id = jdbc.queryForObject("SELECT id FROM pm_iteration_ticket WHERE business_line_code='BL090000'", Long.class);
        snapshot(id, "CREATE", "P2", "PENDING_DEV", "2026-12-14T02:00:00");
        snapshot(id, "PATROL_ASSESSMENT", "P0", "PENDING_DEV", "2026-12-14T16:00:00");
        snapshot(id, "CLOSE", "P0", "CLOSED", "2026-12-16T02:00:00");
        snapshot(id, "REOPEN", "P0", "PENDING_DEV", "2026-12-17T02:00:00");
        snapshot(id, "PATROL_ASSESSMENT", "P2", "PENDING_DEV", "2026-12-18T02:00:00");
        snapshot(id, "RELEASE", "P2", "RELEASED", "2026-12-19T01:00:00");

        var filter = cn.aslight.workhub.model.ticket.IterationTicketFilter.dashboard("BL090000", null, null, false, false);
        var trend = service.trend(6, filter);
        assertEquals("Asia/Shanghai", trend.timeZone());
        assertEquals(NOW, trend.asOf());
        org.junit.jupiter.api.Assertions.assertFalse(trend.legacyHistory());
        var points = trend.points();
        assertEquals(point("2026-12-14", "P2", 1, 0, 1), points.get(2));
        assertEquals(point("2026-12-15", "P0", 0, 0, 1), points.get(4));
        assertEquals(point("2026-12-16", "P0", 0, 1, 0), points.get(8));
        assertEquals(point("2026-12-17", "P0", 0, 0, 1), points.get(12));
        assertEquals(point("2026-12-18", "P2", 0, 0, 1), points.get(18));
        assertEquals(point("2026-12-19", "P2", 0, 0, 0), points.get(22));
        assertEquals(point("2026-12-19", "P2", 0, 0, 1), service.trend(6, "BL090000", null, null).points().get(22));
        org.junit.jupiter.api.Assertions.assertTrue(service.trend(6, "BL000013", null, null).legacyHistory());
    }

    private void snapshot(long id, String action, String severity, String state, String instant) {
        jdbc.update("UPDATE pm_iteration_ticket SET severity=?, status=? WHERE id=?", severity, state, id);
        ticketLogMapper.insert(new cn.aslight.workhub.model.ticket.IterationTicketLogEntity(null, id, action, null,
                state, "admin", null, LocalDateTime.parse(instant)));
    }

    private static TicketDashboardTrend.Point point(String date, String severity, long created, long closed, long open) {
        return new TicketDashboardTrend.Point(date, severity, created, closed, open);
    }

    private void insert(String line, String severity, String status, String sourceType, String createdAt, String closedAt,
                        String acknowledgedAt, String respondDueAt, String resolveDueAt) {
        var entity = new IterationTicketEntity();
        entity.setTicketNo("TK-" + System.nanoTime() % 1000000 + "-" + severity);
        entity.setTitle("ELK 错误日志激增");
        entity.setSeverity(severity);
        entity.setStatus(status);
        entity.setBusinessLineCode(line);
        entity.setEnvironmentCode("PROD");
        entity.setSourceType(sourceType);
        entity.setCreatedAt(LocalDateTime.parse(createdAt));
        entity.setUpdatedAt(LocalDateTime.parse(createdAt));
        entity.setClosedAt(closedAt == null ? null : LocalDateTime.parse(closedAt));
        entity.setAcknowledgedAt(acknowledgedAt == null ? null : LocalDateTime.parse(acknowledgedAt));
        entity.setRespondDueAt(respondDueAt == null ? null : LocalDateTime.parse(respondDueAt));
        entity.setResolveDueAt(resolveDueAt == null ? null : LocalDateTime.parse(resolveDueAt));
        entity.setCreatedBy("admin");
        ticketMapper.insert(entity);
    }
}
