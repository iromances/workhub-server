package cn.aslight.workhub.model.intake;

/**
 * 修正审批编号请求。
 */
public class IntakeApprovalCodeUpdateRequest {

    /**
     * 审批编号；传空表示清空。
     */
    private String approvalCode;

    public String getApprovalCode() {
        return approvalCode;
    }

    public void setApprovalCode(String approvalCode) {
        this.approvalCode = approvalCode;
    }
}
