package cn.aslight.workhub.model.test;

import cn.aslight.workhub.model.attachment.AttachmentResponse;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

/** 测试轮次的模型类合集（REQ-e28a2785）：请求、响应、报告。都是简单数据，放在一起省得一个类一个文件。 */
public final class TestRoundModels {
    private TestRoundModels() {
    }

    /** 一轮里各种结果的条数。{@code pending} 是还没出结果的；{@code openTickets} 是这一轮提出来、还没关闭的缺陷。 */
    public record Counts(int total, int pass, int fail, int blocked, int skipped, int error, int pending, int openTickets) {
    }

    public record Summary(Long id, String roundNo, Long intakeId, String businessLineCode, Integer seqNo, String title, String roundType,
                          String environmentCode, String status, boolean autoExecuteEnabled, String executeStatus,
                          String executeAgentId, String executeRunId, String executeSummary, String waiverReason, String closedBy,
                          LocalDateTime closedAt, String createdBy, LocalDateTime createdAt, Long version, Counts counts) {
    }

    /** 轮次用例：结果字段加用例本身的只读内容，页面不用再逐条去查用例。 */
    public record RoundCase(Long id, Long roundId, Long caseId, String caseNo, String caseTitle, String priority, String caseType,
                            String preconditions, List<TestCaseStep> steps, String expectedResult, String ownership,
                            String assigneeUserName, String result, String resultSource, String aiReason, String agentRunId,
                            Long ticketId, String ticketNo, String remark, String testedBy, LocalDateTime testedAt,
                            List<AttachmentResponse> evidence, Long version) {
    }

    public record ReportItem(String caseNo, String title, String remark) {
    }

    /** 缺陷按严重程度的计数。 */
    public record Tickets(int total, int open, Map<String, Integer> bySeverity) {
    }

    /** 测试报告（Design 3.4）。{@code passRate} = 通过 ÷（通过 + 失败），分母为 0 时是 null。 */
    public record Report(String roundNo, String title, String roundType, String environmentCode, LocalDateTime startedAt,
                         LocalDateTime closedAt, int total, int pass, int fail, int blocked, int skipped, int error, int notRun,
                         Double passRate, Tickets tickets, List<ReportItem> failures, List<ReportItem> errors, String summary) {
    }

    /** 轮次详情：列表字段加用例、报告和这次执行加选的技能。字段和 {@link Summary} 一一对应。 */
    public record Detail(Long id, String roundNo, Long intakeId, String businessLineCode, Integer seqNo, String title, String roundType,
                         String environmentCode, String status, boolean autoExecuteEnabled, String executeStatus,
                         String executeAgentId, String executeRunId, String executeSummary, String waiverReason, String closedBy,
                         LocalDateTime closedAt, String createdBy, LocalDateTime createdAt, Long version, Counts counts,
                         List<RoundCase> cases, Report report, List<Long> skillIds) {

        public static Detail of(Summary summary, List<RoundCase> cases, Report report, List<Long> skillIds) {
            return new Detail(summary.id(), summary.roundNo(), summary.intakeId(), summary.businessLineCode(), summary.seqNo(),
                    summary.title(), summary.roundType(), summary.environmentCode(), summary.status(), summary.autoExecuteEnabled(),
                    summary.executeStatus(), summary.executeAgentId(), summary.executeRunId(), summary.executeSummary(),
                    summary.waiverReason(), summary.closedBy(), summary.closedAt(), summary.createdBy(), summary.createdAt(),
                    summary.version(), summary.counts(), cases, report, skillIds);
        }
    }

    public record CreateRequest(@NotNull Long intakeId,
                                @NotBlank @Size(max = 128) String title,
                                @NotBlank @Size(max = 16) String roundType,
                                @Size(max = 64) String environmentCode,
                                Boolean autoExecuteEnabled) {
    }

    /** 加用例。{@code bringPrevious} 为真时带入该需求上一轮没通过的用例；{@code caseIds} 可以不给。 */
    public record CaseAddRequest(@Size(max = 500) List<Long> caseIds, boolean bringPrevious) {
    }

    /** 记结果。人工改了员工回写的结果时，来源变成人工，员工给的理由留着。 */
    public record ResultRequest(@NotBlank @Size(max = 16) String result,
                                @Size(max = 2000) String remark,
                                @NotNull Long expectedVersion) {
    }

    /** 指派；{@code assigneeUserName} 为空是取消指派。 */
    public record AssigneeRequest(@Size(max = 64) String assigneeUserName,
                                  @NotNull Long expectedVersion) {
    }

    public record AutoExecuteSwitchRequest(boolean enabled,
                                           @NotNull Long expectedVersion) {
    }

    /** 启动自动执行：交给哪个员工，临时加选哪些技能。 */
    public record AutoExecuteRequest(@NotBlank @Size(max = 64) String agentId,
                                     @Size(max = 20) List<Long> skillIds) {
    }

    public record DefectResponse(Long ticketId, String ticketNo) {
    }

    /** 可以交给她执行的数字员工。 */
    public record ExecuteAgent(String id, String name) {
    }

    /**
     * 自动执行的进度。{@code globallyEnabled} 是平台总开关，关着时所有轮次都不能启动。
     * {@code agents} 是这个人能交给她执行的员工；一个都没有时 {@code hint} 说明原因。
     */
    public record ExecutionProgress(String executeStatus, int totalCount, int reportedCount, int pendingCount, String agentId,
                                    String summary, boolean roundEnabled, boolean globallyEnabled, List<ExecuteAgent> agents,
                                    String hint) {
    }

    /**
     * 「测试通过」门禁的预检结果（Design 3.4）。{@code waiverAllowed} 表示被拦的原因能不能靠填理由放行；
     * {@code waived} 表示最近一轮已经记过放行理由。
     */
    public record GateResult(boolean allowed, int roundCount, boolean latestRoundOpen, List<String> blockingTickets,
                             List<String> reasons, boolean waiverAllowed, boolean waived, String waiverReason) {
    }

    /** 轮次用到的迭代工单的只读字段：编号、严重程度、状态。 */
    public static class TicketRef {
        private Long id;
        private String ticketNo;
        private String severity;
        private String status;

        public Long getId() { return id; }
        public void setId(Long id) { this.id = id; }
        public String getTicketNo() { return ticketNo; }
        public void setTicketNo(String ticketNo) { this.ticketNo = ticketNo; }
        public String getSeverity() { return severity; }
        public void setSeverity(String severity) { this.severity = severity; }
        public String getStatus() { return status; }
        public void setStatus(String status) { this.status = status; }
    }
}
