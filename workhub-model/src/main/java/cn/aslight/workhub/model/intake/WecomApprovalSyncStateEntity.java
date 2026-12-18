package cn.aslight.workhub.model.intake;

/**
 * 企微审批单同步状态实体（REQ-1a5980f6）。每个企业一行：历史回溯位置、同步租约和最近一轮结果。
 * history_since / history_covered_until / lease_until / last_started_at / last_finished_at 为 Unix 秒；
 * history_covered_until 小于等于 history_since 表示历史回溯完成。
 */
public class WecomApprovalSyncStateEntity {
    private Long id;
    private String corpId;
    private Long historySince;
    private Long historyCoveredUntil;
    private String leaseOwner;
    private Long leaseUntil;
    private Long lastStartedAt;
    private Long lastFinishedAt;
    private String lastStatus;
    private String lastMessage;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getCorpId() {
        return corpId;
    }

    public void setCorpId(String corpId) {
        this.corpId = corpId;
    }

    public Long getHistorySince() {
        return historySince;
    }

    public void setHistorySince(Long historySince) {
        this.historySince = historySince;
    }

    public Long getHistoryCoveredUntil() {
        return historyCoveredUntil;
    }

    public void setHistoryCoveredUntil(Long historyCoveredUntil) {
        this.historyCoveredUntil = historyCoveredUntil;
    }

    public String getLeaseOwner() {
        return leaseOwner;
    }

    public void setLeaseOwner(String leaseOwner) {
        this.leaseOwner = leaseOwner;
    }

    public Long getLeaseUntil() {
        return leaseUntil;
    }

    public void setLeaseUntil(Long leaseUntil) {
        this.leaseUntil = leaseUntil;
    }

    public Long getLastStartedAt() {
        return lastStartedAt;
    }

    public void setLastStartedAt(Long lastStartedAt) {
        this.lastStartedAt = lastStartedAt;
    }

    public Long getLastFinishedAt() {
        return lastFinishedAt;
    }

    public void setLastFinishedAt(Long lastFinishedAt) {
        this.lastFinishedAt = lastFinishedAt;
    }

    public String getLastStatus() {
        return lastStatus;
    }

    public void setLastStatus(String lastStatus) {
        this.lastStatus = lastStatus;
    }

    public String getLastMessage() {
        return lastMessage;
    }

    public void setLastMessage(String lastMessage) {
        this.lastMessage = lastMessage;
    }
}
