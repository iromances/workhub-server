package cn.aslight.workhub.model.intake;

import java.time.LocalDateTime;

/**
 * 研发分析草稿实体。
 */
public class DevelopmentAnalysisEntity implements IntakeAnalysisRun {

    private Long id;
    private Long intakeId;
    private Long projectId;
    private String businessLineCode;
    private String businessLine;
    private String repositoryUrl;
    private String analysisStatus;
    private String analysisMessage;
    private String errorStack;

    public String getErrorStack() { return errorStack; }

    public void setErrorStack(String errorStack) { this.errorStack = errorStack; }
    private LocalDateTime startedAt;
    private LocalDateTime finishedAt;
    private String draftJson;
    private String zentaoSyncStatus;
    private String zentaoSyncMessage;
    private String createdBy;
    private String updatedBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getIntakeId() {
        return intakeId;
    }

    public void setIntakeId(Long intakeId) {
        this.intakeId = intakeId;
    }

    public Long getProjectId() {
        return projectId;
    }

    public void setProjectId(Long projectId) {
        this.projectId = projectId;
    }

    public String getBusinessLine() {
        return businessLine;
    }

    public String getBusinessLineCode() {
        return businessLineCode;
    }

    public void setBusinessLineCode(String businessLineCode) {
        this.businessLineCode = businessLineCode;
    }

    public void setBusinessLine(String businessLine) {
        this.businessLine = businessLine;
    }

    public String getRepositoryUrl() {
        return repositoryUrl;
    }

    public void setRepositoryUrl(String repositoryUrl) {
        this.repositoryUrl = repositoryUrl;
    }

    public String getAnalysisStatus() {
        return analysisStatus;
    }

    public void setAnalysisStatus(String analysisStatus) {
        this.analysisStatus = analysisStatus;
    }

    public String getAnalysisMessage() {
        return analysisMessage;
    }

    public void setAnalysisMessage(String analysisMessage) {
        this.analysisMessage = analysisMessage;
    }

    public LocalDateTime getStartedAt() {
        return startedAt;
    }

    public void setStartedAt(LocalDateTime startedAt) {
        this.startedAt = startedAt;
    }

    public LocalDateTime getFinishedAt() {
        return finishedAt;
    }

    public void setFinishedAt(LocalDateTime finishedAt) {
        this.finishedAt = finishedAt;
    }

    public String getDraftJson() {
        return draftJson;
    }

    public void setDraftJson(String draftJson) {
        this.draftJson = draftJson;
    }

    public String getZentaoSyncStatus() {
        return zentaoSyncStatus;
    }

    public void setZentaoSyncStatus(String zentaoSyncStatus) {
        this.zentaoSyncStatus = zentaoSyncStatus;
    }

    public String getZentaoSyncMessage() {
        return zentaoSyncMessage;
    }

    public void setZentaoSyncMessage(String zentaoSyncMessage) {
        this.zentaoSyncMessage = zentaoSyncMessage;
    }

    public String getCreatedBy() {
        return createdBy;
    }

    public void setCreatedBy(String createdBy) {
        this.createdBy = createdBy;
    }

    public String getUpdatedBy() {
        return updatedBy;
    }

    public void setUpdatedBy(String updatedBy) {
        this.updatedBy = updatedBy;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}
