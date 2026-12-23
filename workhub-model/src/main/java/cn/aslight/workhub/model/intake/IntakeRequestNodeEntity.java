package cn.aslight.workhub.model.intake;

import java.time.LocalDateTime;

/**
 * 一轮审批里的节点快照（REQ-d4ba7da5）。status 取 WAITING、APPROVING、APPROVED、REJECTED、CANCELLED；
 * approveMode 与 approverSource 的取值同 IntakeFlowNodeEntity。
 */
public class IntakeRequestNodeEntity {
    public static final String STATUS_WAITING = "WAITING";
    public static final String STATUS_APPROVING = "APPROVING";
    public static final String STATUS_APPROVED = "APPROVED";
    public static final String STATUS_REJECTED = "REJECTED";
    public static final String STATUS_CANCELLED = "CANCELLED";

    private Long id;
    private Long roundId;
    private Integer seq;
    private String name;
    private String approveMode;
    private String approverSource;
    private String status;
    private LocalDateTime startedAt;
    private LocalDateTime finishedAt;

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

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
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
}
