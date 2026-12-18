package cn.aslight.workhub.model.intake;

/**
 * 企微审批单审批人实体（REQ-1a5980f6）。一张单的每个审批人一行；同一个人出现在多个节点只留一行，
 * node_index 取第一次出现的节点序号（从 1 开始），step_status 与 operated_at 取最近一次操作的。
 * operated_at 为 Unix 秒，0 表示还没操作。
 */
public class WecomApprovalApproverEntity {
    private Long id;
    private Long approvalId;
    private String userid;
    private Integer nodeIndex;
    private Integer stepStatus;
    private Long operatedAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getApprovalId() {
        return approvalId;
    }

    public void setApprovalId(Long approvalId) {
        this.approvalId = approvalId;
    }

    public String getUserid() {
        return userid;
    }

    public void setUserid(String userid) {
        this.userid = userid;
    }

    public Integer getNodeIndex() {
        return nodeIndex;
    }

    public void setNodeIndex(Integer nodeIndex) {
        this.nodeIndex = nodeIndex;
    }

    public Integer getStepStatus() {
        return stepStatus;
    }

    public void setStepStatus(Integer stepStatus) {
        this.stepStatus = stepStatus;
    }

    public Long getOperatedAt() {
        return operatedAt;
    }

    public void setOperatedAt(Long operatedAt) {
        this.operatedAt = operatedAt;
    }
}
