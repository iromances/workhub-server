package cn.aslight.workhub.model.intake;

import java.time.LocalDateTime;

/** 需求单的一轮审批（REQ-d4ba7da5）。status 取 APPROVING、APPROVED、REJECTED、WITHDRAWN。 */
public class IntakeRequestRoundEntity {
    public static final String STATUS_APPROVING = "APPROVING";
    public static final String STATUS_APPROVED = "APPROVED";
    public static final String STATUS_REJECTED = "REJECTED";
    public static final String STATUS_WITHDRAWN = "WITHDRAWN";

    private Long id;
    private Long requestId;
    private Integer roundNo;
    private Long flowId;
    private String status;
    private Integer currentNodeSeq;
    private LocalDateTime submittedAt;
    private LocalDateTime finishedAt;

    public Long getId() {
        return id;
    }

    public void setId(Long id) {
        this.id = id;
    }

    public Long getRequestId() {
        return requestId;
    }

    public void setRequestId(Long requestId) {
        this.requestId = requestId;
    }

    public Integer getRoundNo() {
        return roundNo;
    }

    public void setRoundNo(Integer roundNo) {
        this.roundNo = roundNo;
    }

    public Long getFlowId() {
        return flowId;
    }

    public void setFlowId(Long flowId) {
        this.flowId = flowId;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Integer getCurrentNodeSeq() {
        return currentNodeSeq;
    }

    public void setCurrentNodeSeq(Integer currentNodeSeq) {
        this.currentNodeSeq = currentNodeSeq;
    }

    public LocalDateTime getSubmittedAt() {
        return submittedAt;
    }

    public void setSubmittedAt(LocalDateTime submittedAt) {
        this.submittedAt = submittedAt;
    }

    public LocalDateTime getFinishedAt() {
        return finishedAt;
    }

    public void setFinishedAt(LocalDateTime finishedAt) {
        this.finishedAt = finishedAt;
    }
}
