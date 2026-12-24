package cn.aslight.workhub.model.intake;

/** 立项审批节点的固定审批人（REQ-d4ba7da5）。审批人取「这张单的开发负责人」的节点没有行。 */
public class IntakeFlowNodeApproverEntity {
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
