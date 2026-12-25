package cn.aslight.workhub.model.test;

import java.time.LocalDateTime;

/**
 * AI 生成任务（REQ-e28a2785，Design 3.1）：一个需求的一次「出测试点」或「出用例」。
 * 任务本身不产生任何测试点或用例；人在页面上勾选确认后才落库。
 */
public class TestGenerationTaskEntity {
    private Long id;
    private Long intakeId;
    private String taskType;
    private String status;
    private String inputJson;
    private String skillIdsJson;
    private String resultJson;
    private String errorMessage;
    private Integer confirmedCount;
    private String confirmedBy;
    private LocalDateTime confirmedAt;
    private String createdBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    private Long version;

    /** 还没结束（排队或执行中）。 */
    public boolean open() {
        return TestGenerationModels.PENDING.equals(status) || TestGenerationModels.RUNNING.equals(status);
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getIntakeId() { return intakeId; }
    public void setIntakeId(Long intakeId) { this.intakeId = intakeId; }
    public String getTaskType() { return taskType; }
    public void setTaskType(String taskType) { this.taskType = taskType; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getInputJson() { return inputJson; }
    public void setInputJson(String inputJson) { this.inputJson = inputJson; }
    public String getSkillIdsJson() { return skillIdsJson; }
    public void setSkillIdsJson(String skillIdsJson) { this.skillIdsJson = skillIdsJson; }
    public String getResultJson() { return resultJson; }
    public void setResultJson(String resultJson) { this.resultJson = resultJson; }
    public String getErrorMessage() { return errorMessage; }
    public void setErrorMessage(String errorMessage) { this.errorMessage = errorMessage; }
    public Integer getConfirmedCount() { return confirmedCount; }
    public void setConfirmedCount(Integer confirmedCount) { this.confirmedCount = confirmedCount; }
    public String getConfirmedBy() { return confirmedBy; }
    public void setConfirmedBy(String confirmedBy) { this.confirmedBy = confirmedBy; }
    public LocalDateTime getConfirmedAt() { return confirmedAt; }
    public void setConfirmedAt(LocalDateTime confirmedAt) { this.confirmedAt = confirmedAt; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
    public Long getVersion() { return version; }
    public void setVersion(Long version) { this.version = version; }
}
