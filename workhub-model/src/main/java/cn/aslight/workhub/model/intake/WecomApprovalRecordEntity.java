package cn.aslight.workhub.model.intake;

/**
 * 企微审批单同步表实体（REQ-1a5980f6）。一张企微审批单一行，只存概要，不存表单正文和附件。
 * apply_time 与 detail_synced_at 为 Unix 秒。
 */
public class WecomApprovalRecordEntity {
    private Long id;
    private String corpId;
    private String approvalCode;
    private String templateId;
    private String templateType;
    private String templateName;
    private Long applyTime;
    private Integer status;
    private String applicantName;
    private String detailHash;
    private Long detailSyncedAt;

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

    public String getApprovalCode() {
        return approvalCode;
    }

    public void setApprovalCode(String approvalCode) {
        this.approvalCode = approvalCode;
    }

    public String getTemplateId() {
        return templateId;
    }

    public void setTemplateId(String templateId) {
        this.templateId = templateId;
    }

    public String getTemplateType() {
        return templateType;
    }

    public void setTemplateType(String templateType) {
        this.templateType = templateType;
    }

    public String getTemplateName() {
        return templateName;
    }

    public void setTemplateName(String templateName) {
        this.templateName = templateName;
    }

    public Long getApplyTime() {
        return applyTime;
    }

    public void setApplyTime(Long applyTime) {
        this.applyTime = applyTime;
    }

    public Integer getStatus() {
        return status;
    }

    public void setStatus(Integer status) {
        this.status = status;
    }

    public String getApplicantName() {
        return applicantName;
    }

    public void setApplicantName(String applicantName) {
        this.applicantName = applicantName;
    }

    public String getDetailHash() {
        return detailHash;
    }

    public void setDetailHash(String detailHash) {
        this.detailHash = detailHash;
    }

    public Long getDetailSyncedAt() {
        return detailSyncedAt;
    }

    public void setDetailSyncedAt(Long detailSyncedAt) {
        this.detailSyncedAt = detailSyncedAt;
    }
}
