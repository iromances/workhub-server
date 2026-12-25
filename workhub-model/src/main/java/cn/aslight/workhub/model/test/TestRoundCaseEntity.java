package cn.aslight.workhub.model.test;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 测试轮次里的一条用例和它的结果（REQ-e28a2785，Design 3.1、3.4）。
 *
 * <p>结果：{@code PENDING} 还没出结果，关闭时按「未执行」计；{@code PASS} 通过；{@code FAIL} 失败；{@code BLOCKED} 阻塞；
 * {@code SKIPPED} 跳过；{@code ERROR} 执行出错，不算失败、不生成缺陷。来源：人工记的是 {@code HUMAN}，数字员工回写的是 {@code AGENT}。</p>
 */
public class TestRoundCaseEntity {
    public static final String PENDING = "PENDING";
    public static final String PASS = "PASS";
    public static final String FAIL = "FAIL";
    public static final String BLOCKED = "BLOCKED";
    public static final String SKIPPED = "SKIPPED";
    public static final String ERROR = "ERROR";

    /** 人工能选的结果。 */
    public static final List<String> RESULTS = List.of(PENDING, PASS, FAIL, BLOCKED, SKIPPED, ERROR);
    /** 数字员工能回写的结果：没有阻塞，做不了就回写执行出错。 */
    public static final List<String> AGENT_RESULTS = List.of(PASS, FAIL, SKIPPED, ERROR);

    public static final String HUMAN = "HUMAN";
    public static final String AGENT = "AGENT";

    private Long id;
    private Long roundId;
    private Long caseId;
    private Long intakeId;
    private String assigneeUserName;
    private String result;
    private String resultSource;
    /** 员工回写时给的理由，或执行出错的原因；人工改了结果也留着。 */
    private String aiReason;
    private String agentRunId;
    private Long ticketId;
    private String remark;
    private String testedBy;
    private LocalDateTime testedAt;
    private String createdBy;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;
    private Long version;

    public boolean pending() {
        return PENDING.equals(result);
    }

    /** 没出结果，或者已经出了结果。 */
    public static boolean isResultSet(String result) {
        return result != null && !PENDING.equals(result);
    }

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public Long getRoundId() { return roundId; }
    public void setRoundId(Long roundId) { this.roundId = roundId; }
    public Long getCaseId() { return caseId; }
    public void setCaseId(Long caseId) { this.caseId = caseId; }
    public Long getIntakeId() { return intakeId; }
    public void setIntakeId(Long intakeId) { this.intakeId = intakeId; }
    public String getAssigneeUserName() { return assigneeUserName; }
    public void setAssigneeUserName(String assigneeUserName) { this.assigneeUserName = assigneeUserName; }
    public String getResult() { return result; }
    public void setResult(String result) { this.result = result; }
    public String getResultSource() { return resultSource; }
    public void setResultSource(String resultSource) { this.resultSource = resultSource; }
    public String getAiReason() { return aiReason; }
    public void setAiReason(String aiReason) { this.aiReason = aiReason; }
    public String getAgentRunId() { return agentRunId; }
    public void setAgentRunId(String agentRunId) { this.agentRunId = agentRunId; }
    public Long getTicketId() { return ticketId; }
    public void setTicketId(Long ticketId) { this.ticketId = ticketId; }
    public String getRemark() { return remark; }
    public void setRemark(String remark) { this.remark = remark; }
    public String getTestedBy() { return testedBy; }
    public void setTestedBy(String testedBy) { this.testedBy = testedBy; }
    public LocalDateTime getTestedAt() { return testedAt; }
    public void setTestedAt(LocalDateTime testedAt) { this.testedAt = testedAt; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
    public Long getVersion() { return version; }
    public void setVersion(Long version) { this.version = version; }
}
