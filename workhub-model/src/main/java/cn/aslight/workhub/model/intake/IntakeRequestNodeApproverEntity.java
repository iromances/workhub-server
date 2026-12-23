package cn.aslight.workhub.model.intake;

/** 一轮审批里节点的审批人快照（REQ-d4ba7da5）。提交后改流程配置不影响它。 */
public class IntakeRequestNodeApproverEntity {
    private Long id;
    private Long nodeId;
    private String userName;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getNodeId() {
        return nodeId;
    }

    public void setNodeId(Long nodeId) {
        this.nodeId = nodeId;
    }

    public String getUserName() {
        return userName;
    }

    public void setUserName(String userName) {
        this.userName = userName;
    }
}
