package cn.aslight.workhub.service.ticket;

import cn.aslight.workhub.dao.ticket.IterationTicketMapper;
import cn.aslight.workhub.dao.ticket.IterationTicketMapper.TrendRow;
import cn.aslight.workhub.model.ticket.IterationTicketFilter;
import cn.aslight.workhub.model.ticket.TicketDashboardOverview;
import cn.aslight.workhub.model.ticket.TicketDashboardTrend;
import org.springframework.beans.factory.annotation.Autowired;

import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * REQ-8537152e 巡检中心（原问题驾驶舱，v1.16 改名）：按级别统计当前未关闭工单及超时数量，并按本地日期给出新增、关闭、日末未关闭的趋势。
 * 统计口径是迭代工单；工单时间是 UTC，趋势按巡检时区切分自然日。
 */
@Service
public class TicketDashboardService {
    static final List<String> SEVERITIES = List.of("P0", "P1", "P2", "P3");
    /** 趋势最多回看的天数。 */
    static final int MAX_TREND_DAYS = 90;

    private final IterationTicketMapper tickets;
    private final Clock clock;
    private final ZoneId zone;

    @Autowired
    public TicketDashboardService(IterationTicketMapper tickets) {
        this(tickets, Clock.systemUTC(), ZoneId.of(IterationTicketFilter.ZONE));
    }

    TicketDashboardService(IterationTicketMapper tickets, Clock clock, ZoneId zone) {
        this.tickets = tickets;
        this.clock = clock;
        this.zone = zone;
    }

    /** 默认排除已上线和已关闭，勾选 includeReleased 后保留已上线。 */
    public TicketDashboardOverview overview(String businessLineCode, String environmentCode, String sourceType,
                                            boolean includeReleased) {
        return overview(IterationTicketFilter.dashboard(businessLineCode, environmentCode, sourceType, true, includeReleased));
    }

    public TicketDashboardOverview overview(IterationTicketFilter request) {
        var filter = request.at(LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
        LocalDateTime now = filter.asOf();
        Map<String, IterationTicketMapper.SeveritySlaCount> counts = new HashMap<>();
        for (var count : tickets.countOpenBySeverity(now, filter, null)) {
            if (count.severity() != null) counts.put(count.severity(), count);
        }
        long openTotal = 0;
        long respondTotal = 0;
        long resolveTotal = 0;
        List<TicketDashboardOverview.Severity> rows = new ArrayList<>();
        for (String severity : SEVERITIES) {
            IterationTicketMapper.SeveritySlaCount count = counts.get(severity);
            long open = count == null ? 0 : count.openCount();
            long respond = count == null ? 0 : count.respondOverdue();
            long resolve = count == null ? 0 : count.resolveOverdue();
            rows.add(new TicketDashboardOverview.Severity(severity, open, respond, resolve));
            openTotal += open;
            respondTotal += respond;
            resolveTotal += resolve;
        }
        return new TicketDashboardOverview(List.copyOf(rows), openTotal, respondTotal, resolveTotal, now,
                zone.getId(), IterationTicketFilter.SCOPE_VERSION);
    }

    /** 不带新参数的旧调用仍将已上线视作未关闭。新页面从概览传入同一筛选条件和截止时间。 */
    public TicketDashboardTrend trend(int days, String businessLineCode, String environmentCode, String sourceType) {
        return trend(days, IterationTicketFilter.dashboard(businessLineCode, environmentCode, sourceType, false, true));
    }

    public TicketDashboardTrend trend(int days, IterationTicketFilter request) {
        var filter = request.at(LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC));
        int window = Math.max(1, Math.min(days, MAX_TREND_DAYS));
        LocalDate today = localDate(filter.asOf());
        LocalDate from = today.minusDays(window - 1L);
        var series = new History(from, filter.includeReleased());
        var rows = tickets.listForTrend(startOfDay(from), filter.asOf(), filter, null);
        for (var row : rows) series.apply(row);
        var cutover = series.legacy ? tickets.historyCutover() : null;
        return new TicketDashboardTrend(window, from.toString(), today.toString(), series.points(today),
                filter.asOf(), zone.getId(), IterationTicketFilter.SCOPE_VERSION, series.legacy,
                cutover == null ? null : localDate(cutover).toString());
    }

    /** 顺序消费日志。升档、降级和重开只迁移存量，绝不算作新建。窗口前的变化合入首日基数。 */
    private final class History {
        private final LocalDate from;
        private final boolean includeReleased;
        private final Map<LocalDate, Map<String, Day>> days = new HashMap<>();
        private Long ticketId;
        private String severity;
        private String status;
        private boolean legacy;

        History(LocalDate from, boolean includeReleased) {
            this.from = from;
            this.includeReleased = includeReleased;
        }

        void apply(TrendRow row) {
            if (!row.id().equals(ticketId)) {
                ticketId = row.id();
                boolean snapshot = "CREATE".equals(row.action());
                legacy |= !snapshot;
                severity = row.initialSeverity() != null ? row.initialSeverity()
                        : row.grade() != null ? row.grade() : row.severity();
                status = "OPEN";
                var created = localDate(row.createdAt());
                var first = day(created, severity);
                if (!created.isBefore(from)) first.created++;
                first.delta++;
                if (!snapshot) restoreLegacy(row);
            }
            if (row.changedAt() != null) change(localDate(row.changedAt()), row.grade(), row.delivery());
        }

        private void restoreLegacy(TrendRow row) {
            if (row.releasedAt() != null && (row.changedAt() == null || row.releasedAt().isBefore(row.changedAt()))) {
                change(localDate(row.releasedAt()), severity, "RELEASED");
            } else if (row.releasedAt() == null && "RELEASED".equals(row.status())
                    && (row.changedAt() == null || "PATROL_BASELINE".equals(row.action()))) {
                change(localDate(row.createdAt()), severity, "RELEASED");
            }
            if (row.closedAt() != null && (row.changedAt() == null || row.closedAt().isBefore(row.changedAt()))) {
                change(localDate(row.closedAt()), severity, "CLOSED");
            }
        }

        private void change(LocalDate date, String next, String state) {
            if (next.equals(severity) && state.equals(status)) return;
            if (open(status)) day(date, severity).delta--;
            if (open(state)) day(date, next).delta++;
            if ("CLOSED".equals(state) && !"CLOSED".equals(status) && !date.isBefore(from)) day(date, next).closed++;
            severity = next;
            status = state;
        }

        private boolean open(String state) {
            return !"CLOSED".equals(state) && (includeReleased || !"RELEASED".equals(state));
        }

        private Day day(LocalDate date, String grade) {
            return days.computeIfAbsent(date.isBefore(from) ? from : date, key -> new HashMap<>())
                    .computeIfAbsent(grade, key -> new Day());
        }

        List<TicketDashboardTrend.Point> points(LocalDate today) {
            var totals = new HashMap<String, Long>();
            var result = new ArrayList<TicketDashboardTrend.Point>();
            for (LocalDate date = from; !date.isAfter(today); date = date.plusDays(1)) {
                for (String level : SEVERITIES) {
                    Day count = day(date, level);
                    long open = totals.merge(level, count.delta, Long::sum);
                    result.add(new TicketDashboardTrend.Point(date.toString(), level, count.created, count.closed, open));
                }
            }
            return List.copyOf(result);
        }
    }

    private static class Day {
        long created;
        long closed;
        long delta;
    }

    private LocalDateTime startOfDay(LocalDate date) {
        return date.atStartOfDay(zone).toInstant().atOffset(ZoneOffset.UTC).toLocalDateTime();
    }

    private LocalDate localDate(LocalDateTime utc) {
        return utc.toInstant(ZoneOffset.UTC).atZone(zone).toLocalDate();
    }

}
