package cn.aslight.workhub.model.test;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 测试轮次（REQ-e28a2785，Design 3.1）：一个需求的一轮测试。选一批用例、执行、记结果，关闭时出报告。
 * {@code seqNo} 是这个需求的第几轮；{@code autoExecuteEnabled} 是这一轮的自动执行开关，默认关。
 */
public class TestRoundEntity {
    public static final String OPEN = "OPEN";
    public static final String CLOSED = "CLOSED";

    public static final String SMOKE = "SMOKE";
    public static final String FUNCTION = "FUNCTION";
    public static final String REGRESSION = "REGRESSION";

    public static final String EXEC_RUNNING = "RUNNING";
    public static final String EXEC_COMPLETED = "COMPLETED";
    public static final String EXEC_FAILED = "FAILED";
    public static final String EXEC_CANCELLED = "CANCELLED";

    public static final Map<String, String> TYPE_LABELS = new LinkedHashMap<>();
    public static final Map<String, String> STATUS_LABELS = new LinkedHashMap<>();
    public static final Map<String, String> EXECUTE_LABELS = new LinkedHashMap<>();

    static {
        TYPE_LABELS.put(SMOKE, "冒烟");
        TYPE_LABELS.put(FUNCTION, "功能");
        TYPE_LABELS.put(REGRESSION, "回归");
        STATUS_LABELS.put(OPEN, "进行中");
        STATUS_LABELS.put(CLOSED, "已关闭");
        EXECUTE_LABELS.put(EXEC_RUNNING, "执行中");
        EXECUTE_LABELS.put(EXEC_COMPLETED, "已完成");
        EXECUTE_LABELS.put(EXEC_FAILED, "异常结束");
        EXECUTE_LABELS.put(EXEC_CANCELLED, "已取消");
    }

    private Long id;
    private String roundNo;
    private Long intakeId;
    private Integer seqNo;
    private String title;
    private String roundType;
    private String environmentCode;
    private String status;
    private Boolean autoExecuteEnabled;
    private String executeAgentId;
    private String executeStatus;
    private String executeRunId;
    private String executeSummary;
    private String skillIdsJson;
    private String reportJson;
    private String waiverReason;
    private String waivedBy;
    private LocalDateTime waivedAt;
    private String closedBy;
    private LocalDateTime closedAt;
    private String createdBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    private Long version;

    public boolean open() {
        return OPEN.equals(status);
    }

    public boolean executing() {
        return EXEC_RUNNING.equals(executeStatus);
    }

    /** 执行状态到了终态（含从没启动过）。 */
    public boolean executeSettled() {
        return executeStatus == null || !EXEC_RUNNING.equals(executeStatus);
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getRoundNo() { return roundNo; }
    public void setRoundNo(String roundNo) { this.roundNo = roundNo; }
    public Long getIntakeId() { return intakeId; }
    public void setIntakeId(Long intakeId) { this.intakeId = intakeId; }
    public Integer getSeqNo() { return seqNo; }
    public void setSeqNo(Integer seqNo) { this.seqNo = seqNo; }
    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
    public String getRoundType() { return roundType; }
    public void setRoundType(String roundType) { this.roundType = roundType; }
    public String getEnvironmentCode() { return environmentCode; }
    public void setEnvironmentCode(String environmentCode) { this.environmentCode = environmentCode; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public Boolean getAutoExecuteEnabled() { return autoExecuteEnabled; }
    public void setAutoExecuteEnabled(Boolean autoExecuteEnabled) { this.autoExecuteEnabled = autoExecuteEnabled; }
    public String getExecuteAgentId() { return executeAgentId; }
    public void setExecuteAgentId(String executeAgentId) { this.executeAgentId = executeAgentId; }
    public String getExecuteStatus() { return executeStatus; }
    public void setExecuteStatus(String executeStatus) { this.executeStatus = executeStatus; }
    public String getExecuteRunId() { return executeRunId; }
    public void setExecuteRunId(String executeRunId) { this.executeRunId = executeRunId; }
    public String getExecuteSummary() { return executeSummary; }
    public void setExecuteSummary(String executeSummary) { this.executeSummary = executeSummary; }
    public String getSkillIdsJson() { return skillIdsJson; }
    public void setSkillIdsJson(String skillIdsJson) { this.skillIdsJson = skillIdsJson; }
    public String getReportJson() { return reportJson; }
    public void setReportJson(String reportJson) { this.reportJson = reportJson; }
    public String getWaiverReason() { return waiverReason; }
    public void setWaiverReason(String waiverReason) { this.waiverReason = waiverReason; }
    public String getWaivedBy() { return waivedBy; }
    public void setWaivedBy(String waivedBy) { this.waivedBy = waivedBy; }
    public LocalDateTime getWaivedAt() { return waivedAt; }
    public void setWaivedAt(LocalDateTime waivedAt) { this.waivedAt = waivedAt; }
    public String getClosedBy() { return closedBy; }
    public void setClosedBy(String closedBy) { this.closedBy = closedBy; }
    public LocalDateTime getClosedAt() { return closedAt; }
    public void setClosedAt(LocalDateTime closedAt) { this.closedAt = closedAt; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
    public Long getVersion() { return version; }
    public void setVersion(Long version) { this.version = version; }
}
