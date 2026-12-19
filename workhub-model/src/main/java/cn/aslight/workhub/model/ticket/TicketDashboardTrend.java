package cn.aslight.workhub.model.ticket;

import java.util.List;

/**
 * 问题趋势（REQ-8537152e）：按本地日期、按级别给出当日新增、当日关闭、日末仍未关闭的工单数。
 * 日期为服务器时区的自然日；日末未关闭指当天结束时未关闭的工单数（含此前创建、当天仍未关闭的）。
 */
public record TicketDashboardTrend(int days, String fromDate, String toDate, List<Point> points) {

    public record Point(String date, String severity, long newCount, long closedCount, long openCount) {
    }
}
