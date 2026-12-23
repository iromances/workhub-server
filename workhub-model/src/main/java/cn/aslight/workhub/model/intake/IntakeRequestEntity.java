package cn.aslight.workhub.model.intake;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * 需求单（REQ-d4ba7da5）。status 取 APPROVING（审批中）、APPROVED（已通过）、REJECTED（已驳回）、WITHDRAWN（已撤回）。
 * roundCount 是当前轮次号；已驳回、已撤回的单修改后重新提交会产生新一轮。通过后 intakeId 指向生成的需求。
 */
public class IntakeRequestEntity {
    public static final String STATUS_APPROVING = "APPROVING";
    public static final String STATUS_APPROVED = "APPROVED";
    public static final String STATUS_REJECTED = "REJECTED";
    public static final String STATUS_WITHDRAWN = "WITHDRAWN";

    private Long id;
    private String requestNo;
    private String requirementType;
    private String title;
    private String summary;
    private String subsidiary;
    private String businessLineCode;
    private String devOwnerUserName;
    private String qualityOwnerUserName;
    private LocalDate expectedDate;
    private String estimatedEffort;
    /** 是否属 ETC 业务：true 是、false 否、null 未填。只有数据提取/运维用。 */
    private Boolean etcBusiness;
    private String remark;
    private String applicantUserName;
    private String status;
    private Integer roundCount;
    private Long intakeId;
    private LocalDateTime submittedAt;
    private LocalDateTime updatedAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public String getRequestNo() {
        return requestNo;
    }

    public void setRequestNo(String requestNo) {
        this.requestNo = requestNo;
    }

    public String getRequirementType() {
        return requirementType;
    }

    public void setRequirementType(String requirementType) {
        this.requirementType = requirementType;
    }

    public String getTitle() {
        return title;
    }

    public void setTitle(String title) {
        this.title = title;
    }

    public String getSummary() {
        return summary;
    }

    public void setSummary(String summary) {
        this.summary = summary;
    }

    public String getSubsidiary() {
        return subsidiary;
    }

    public void setSubsidiary(String subsidiary) {
        this.subsidiary = subsidiary;
    }

    public String getBusinessLineCode() {
        return businessLineCode;
    }

    public void setBusinessLineCode(String businessLineCode) {
        this.businessLineCode = businessLineCode;
    }

    public String getDevOwnerUserName() {
        return devOwnerUserName;
    }

    public void setDevOwnerUserName(String devOwnerUserName) {
        this.devOwnerUserName = devOwnerUserName;
    }

    public String getQualityOwnerUserName() {
        return qualityOwnerUserName;
    }

    public void setQualityOwnerUserName(String qualityOwnerUserName) {
        this.qualityOwnerUserName = qualityOwnerUserName;
    }

    public LocalDate getExpectedDate() {
        return expectedDate;
    }

    public void setExpectedDate(LocalDate expectedDate) {
        this.expectedDate = expectedDate;
    }

    public String getEstimatedEffort() {
        return estimatedEffort;
    }

    public void setEstimatedEffort(String estimatedEffort) {
        this.estimatedEffort = estimatedEffort;
    }

    public Boolean getEtcBusiness() {
        return etcBusiness;
    }

    public void setEtcBusiness(Boolean etcBusiness) {
        this.etcBusiness = etcBusiness;
    }

    public String getRemark() {
        return remark;
    }

    public void setRemark(String remark) {
        this.remark = remark;
    }

    public String getApplicantUserName() {
        return applicantUserName;
    }

    public void setApplicantUserName(String applicantUserName) {
        this.applicantUserName = applicantUserName;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Integer getRoundCount() {
        return roundCount;
    }

    public void setRoundCount(Integer roundCount) {
        this.roundCount = roundCount;
    }

    public Long getIntakeId() {
        return intakeId;
    }

    public void setIntakeId(Long intakeId) {
        this.intakeId = intakeId;
    }

    public LocalDateTime getSubmittedAt() {
        return submittedAt;
    }

    public void setSubmittedAt(LocalDateTime submittedAt) {
        this.submittedAt = submittedAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }

    public void setUpdatedAt(LocalDateTime updatedAt) {
        this.updatedAt = updatedAt;
    }
}
