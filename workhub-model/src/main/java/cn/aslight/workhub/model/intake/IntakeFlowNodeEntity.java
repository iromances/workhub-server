package cn.aslight.workhub.model.intake;

/**
 * 立项审批节点（REQ-d4ba7da5）。approveMode 取 OR（或签）或 AND（会签）；
 * approverSource 取 FIXED（审批人是固定成员）或 DEV_OWNER（审批人自动取这张单的开发负责人，此时没有审批人行）。
 */
public class IntakeFlowNodeEntity {
    public static final String MODE_OR = "OR";
    public static final String MODE_AND = "AND";
    public static final String SOURCE_FIXED = "FIXED";
    public static final String SOURCE_DEV_OWNER = "DEV_OWNER";

    private Long id;
    private Long flowId;
    private Integer seq;
    private String name;
    private String approveMode;
    private String approverSource;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getFlowId() {
        return flowId;
    }

    public void setFlowId(Long flowId) {
        this.flowId = flowId;
    }

    public Integer getSeq() {
        return seq;
    }

    public void setSeq(Integer seq) {
        this.seq = seq;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    public String getApproveMode() {
        return approveMode;
    }

    public void setApproveMode(String approveMode) {
        this.approveMode = approveMode;
    }

    public String getApproverSource() {
        return approverSource;
    }

    public void setApproverSource(String approverSource) {
        this.approverSource = approverSource;
    }
}
