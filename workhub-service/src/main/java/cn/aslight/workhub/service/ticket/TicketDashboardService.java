package cn.aslight.workhub.service.ticket;

import cn.aslight.workhub.dao.ticket.IterationTicketMapper;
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
 * 统计口径是迭代工单；工单时间是 UTC，趋势按服务器时区切分自然日。
 */
@Service
public class TicketDashboardService {
    static final List<String> SEVERITIES = List.of("P0", "P1", "P2");
    /** 趋势最多回看的天数。 */
    static final int MAX_TREND_DAYS = 90;

    private final IterationTicketMapper tickets;
    private final Clock clock;
    private final ZoneId zone;

    @Autowired
    public TicketDashboardService(IterationTicketMapper tickets) {
        this(tickets, Clock.systemUTC(), ZoneId.systemDefault());
    }

    TicketDashboardService(IterationTicketMapper tickets, Clock clock, ZoneId zone) {
        this.tickets = tickets;
        this.clock = clock;
        this.zone = zone;
    }

    /** includeReleased=false 时“当前问题”不含已上线的工单；默认只在关闭后才算解决。 */
    public TicketDashboardOverview overview(String businessLineCode, String environmentCode, String sourceType,
                                            boolean includeReleased) {
        LocalDateTime now = LocalDateTime.ofInstant(clock.instant(), ZoneOffset.UTC);
        Map<String, IterationTicketMapper.SeveritySlaCount> counts = new HashMap<>();
        for (IterationTicketMapper.SeveritySlaCount count
                : tickets.countOpenBySeverity(now, includeReleased, trimToNull(businessLineCode),
                trimToNull(environmentCode), trimToNull(sourceType))) {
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
        return new TicketDashboardOverview(List.copyOf(rows), openTotal, respondTotal, resolveTotal, now);
    }

    /** 近 N 天（含今天，最多 90 天）每天每个级别的新增、关闭、日末未关闭数量，按日期再按 P0、P1、P2 排列。 */
    public TicketDashboardTrend trend(int days, String businessLineCode, String environmentCode, String sourceType) {
        int window = Math.max(1, Math.min(days, MAX_TREND_DAYS));
        LocalDate today = LocalDate.ofInstant(clock.instant(), zone);
        LocalDate from = today.minusDays(window - 1L);
        LocalDateTime since = startOfDay(from);
        LocalDateTime until = startOfDay(today.plusDays(1));

        // 每个日期、每个级别两个计数：0 新增、1 关闭。窗口开始前创建、窗口内才关闭或仍未关闭的工单
        // 是首日的基数，这样“日末未关闭”才包含此前创建的老工单。
        Map<LocalDate, Map<String, long[]>> buckets = new HashMap<>();
        Map<String, Long> openBySeverity = new HashMap<>();
        for (String severity : SEVERITIES) openBySeverity.put(severity, 0L);
        for (IterationTicketMapper.TrendRow row : tickets.listForTrend(since, until, trimToNull(businessLineCode),
                trimToNull(environmentCode), trimToNull(sourceType))) {
            String severity = SEVERITIES.contains(row.severity()) ? row.severity() : "P2";
            if (row.createdAt() != null && row.createdAt().isBefore(since)) openBySeverity.merge(severity, 1L, Long::sum);
            if (row.createdAt() != null) bump(buckets, localDate(row.createdAt()), severity, 0);
            if (row.closedAt() != null) bump(buckets, localDate(row.closedAt()), severity, 1);
        }

        List<TicketDashboardTrend.Point> points = new ArrayList<>();
        for (LocalDate date = from; !date.isAfter(today); date = date.plusDays(1)) {
            for (String severity : SEVERITIES) {
                long[] counts = buckets.getOrDefault(date, Map.of()).getOrDefault(severity, new long[2]);
                long open = openBySeverity.merge(severity, counts[0] - counts[1], Long::sum);
                points.add(new TicketDashboardTrend.Point(date.toString(), severity, counts[0], counts[1], open));
            }
        }
        return new TicketDashboardTrend(window, from.toString(), today.toString(), List.copyOf(points));
    }

    private static void bump(Map<LocalDate, Map<String, long[]>> buckets, LocalDate date, String severity, int index) {
        buckets.computeIfAbsent(date, key -> new HashMap<>())
                .computeIfAbsent(severity, key -> new long[2])[index]++;
    }

    private LocalDateTime startOfDay(LocalDate date) {
        return date.atStartOfDay(zone).toInstant().atOffset(ZoneOffset.UTC).toLocalDateTime();
    }

    private LocalDate localDate(LocalDateTime utc) {
        return utc.toInstant(ZoneOffset.UTC).atZone(zone).toLocalDate();
    }

    private static String trimToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
