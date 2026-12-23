package cn.aslight.workhub.model.intake;

import java.time.LocalDateTime;

/**
 * 需求单的处理记录（REQ-d4ba7da5），只追加不改。
 * action 取 SUBMIT（提交）、RESUBMIT（重新提交）、APPROVE（同意）、REJECT（驳回）、WITHDRAW（撤回）；
 * 提交、重新提交、撤回的 nodeId 为空。
 */
public class IntakeRequestDecisionEntity {
    public static final String ACTION_SUBMIT = "SUBMIT";
    public static final String ACTION_RESUBMIT = "RESUBMIT";
    public static final String ACTION_APPROVE = "APPROVE";
    public static final String ACTION_REJECT = "REJECT";
    public static final String ACTION_WITHDRAW = "WITHDRAW";

    private Long id;
    private Long roundId;
    private Long nodeId;
    private String userName;
    private String action;
    private String opinion;
    private LocalDateTime createdAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getRoundId() {
        return roundId;
    }

    public void setRoundId(Long roundId) {
        this.roundId = roundId;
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

    public String getAction() {
        return action;
    }

    public void setAction(String action) {
        this.action = action;
    }

    public String getOpinion() {
        return opinion;
    }

    public void setOpinion(String opinion) {
        this.opinion = opinion;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(LocalDateTime createdAt) {
        this.createdAt = createdAt;
    }
}
