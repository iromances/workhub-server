package cn.aslight.workhub.model.ops.signal;

import java.time.LocalDateTime;

/** 查询投影。继承部分仍是本轮的原始字段，累计值只用于展示，不能参与派发或恢复判定。 */
public final class SignalEventView extends SignalIncidentEntity {
    private Long eventId;
    private Long latestIncidentId;
    private Long roundCount;
    private Long mergedCount;
    private Long totalSignalCount;
    private Long ticketCount;
    private Long historyTotal;
    private LocalDateTime eventFirstSeenAt;

    public SignalModels.SignalEventSummary summary() {
        return new SignalModels.SignalEventSummary(eventId, latestIncidentId, roundCount, mergedCount, totalSignalCount,
                ticketCount, eventFirstSeenAt);
    }

    public void setEventId(Long eventId) { this.eventId = eventId; }
    public void setLatestIncidentId(Long latestIncidentId) { this.latestIncidentId = latestIncidentId; }
    public void setRoundCount(Long roundCount) { this.roundCount = roundCount; }
    public void setMergedCount(Long mergedCount) { this.mergedCount = mergedCount; }
    public void setTotalSignalCount(Long totalSignalCount) { this.totalSignalCount = totalSignalCount; }
    public void setTicketCount(Long ticketCount) { this.ticketCount = ticketCount; }
    public Long getHistoryTotal() { return historyTotal; }
    public void setHistoryTotal(Long historyTotal) { this.historyTotal = historyTotal; }
    public void setEventFirstSeenAt(LocalDateTime eventFirstSeenAt) { this.eventFirstSeenAt = eventFirstSeenAt; }
}
