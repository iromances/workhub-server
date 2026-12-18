package cn.aslight.workhub.model.system;

import java.time.LocalDateTime;

/**
 * 账号历史查询行：登录日志与操作日志按账号合并后的一行。列名与 SysAuditMapper 的账号历史查询一致。
 */
public class SysUserHistoryRow {

    /** LOGIN 或 OPERATION。 */
    private String kind;
    private Long logId;
    /** 登录为 LOGIN_SUCCESS / LOGIN_FAILED，操作为 action_type。 */
    private String action;
    private String operatorUserName;
    /** 登录失败原因或操作错误信息。 */
    private String detail;
    private String beforeSnapshot;
    private String afterSnapshot;
    private String ip;
    private String userAgent;
    private LocalDateTime occurredAt;

    public String getKind() {
        return kind;
    }

    public void setKind(String kind) {
        this.kind = kind;
    }

    public Long getLogId() {
        return logId;
    }

    public void setLogId(Long logId) {
        this.logId = logId;
    }

    public String getAction() {
        return action;
    }

    public void setAction(String action) {
        this.action = action;
    }

    public String getOperatorUserName() {
        return operatorUserName;
    }

    public void setOperatorUserName(String operatorUserName) {
        this.operatorUserName = operatorUserName;
    }

    public String getDetail() {
        return detail;
    }

    public void setDetail(String detail) {
        this.detail = detail;
    }

    public String getBeforeSnapshot() {
        return beforeSnapshot;
    }

    public void setBeforeSnapshot(String beforeSnapshot) {
        this.beforeSnapshot = beforeSnapshot;
    }

    public String getAfterSnapshot() {
        return afterSnapshot;
    }

    public void setAfterSnapshot(String afterSnapshot) {
        this.afterSnapshot = afterSnapshot;
    }

    public String getIp() {
        return ip;
    }

    public void setIp(String ip) {
        this.ip = ip;
    }

    public String getUserAgent() {
        return userAgent;
    }

    public void setUserAgent(String userAgent) {
        this.userAgent = userAgent;
    }

    public LocalDateTime getOccurredAt() {
        return occurredAt;
    }

    public void setOccurredAt(LocalDateTime occurredAt) {
        this.occurredAt = occurredAt;
    }
}
