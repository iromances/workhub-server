package cn.aslight.workhub.model.intake;

/**
 * 企微审批单同步表实体（REQ-1a5980f6）。一张企微审批单一行：概要（编号、模板、提单时间、状态、申请人）
 * 加解析后的正文 contentJson 与同步状态 contentStatus（REQ-47e72fa4 v1.2、v1.3）。
 * 附件文件本身存在附件表，业务类型 WECOM_APPROVAL_ATTACHMENT，业务 ID 指向本行的 id。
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
    /** 同步时解析出的正文（WecomApprovalContent 保存的 JSON）。存量行与解析失败的行为 null，由同步任务补读。 */
    private String contentJson;
    /** 正文与附件的同步状态，取值见 WecomApproval.ContentStatus。 */
    private Integer contentStatus;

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

    public String getContentJson() {
        return contentJson;
    }

    public void setContentJson(String contentJson) {
        this.contentJson = contentJson;
    }

    public Integer getContentStatus() {
        return contentStatus;
    }

    public void setContentStatus(Integer contentStatus) {
        this.contentStatus = contentStatus;
    }
}
