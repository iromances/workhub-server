package cn.aslight.workhub.model.ops.grading;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/**
 * 一次处置的持久化快照。仅由锁定处置的事务修改，不作为客户端写入对象。
 * 只存脱敏依据和引用，不复制报告正文、账号明细或原始日志。
 */
public final class PatrolAssessment {
    public enum Status {
        UNVERIFIED, RECURRENCE, AWAITING_ACK, IMPROVEMENT, PROCESSING, CONTROLLED, SCHEDULED,
        RECHECKING, AWAITING_CONFIRMATION, CLOSED, OBSERVED, TERMINATED
    }
    public record Route(String policyVersion, String matchedScope, List<String> channels, List<String> recipients,
                        List<String> backups, int suppressHours, List<String> gaps, String calendarVersion,
                        String targetType, Integer respondMinutes, Integer resolveMinutes, Integer progressMinutes,
                        Integer overdueReminderMinutes) {}
    public record Change(String type, String requester, String reason, String severity, Instant targetDate,
                         List<String> evidenceRefs, String businessApprover, String systemApprover) {}
    public record Control(String evidence, String remainingRisk, Instant until, String expiryAlert,
                          String permanentOwner, Instant permanentDueAt) {}
    public record Plan(String iteration, String owner, Instant acceptanceAt) {}

    public Long id;
    public String businessLineCode;
    public String environmentCode;
    public String signature;
    public String restrictedKey;
    public long activeKey;
    public int roundNo = 1;
    public Long previousId;
    public Long previousTicketId;
    /** 同一处置内更换当前整改工单，保留原交付关联，不改变处置轮次。 */
    public Long predecessorTicketId;
    public Long ticketId;
    public Long incidentId;
    public String runId;
    public String reportId;
    public String findingKey;
    public String domain;
    public String title;
    public int signalCount;
    public int verificationCount;
    public int recurrenceCount;
    public String verificationStatus = "UNVERIFIED";
    public String suggestedSeverity;
    public String initialSeverity;
    public String currentSeverity;
    public String peakSeverity;
    public String alertSeverity;
    public PatrolRisk.Nature nature;
    public Status handlingStatus = Status.UNVERIFIED;
    public String owner;
    public String nextAction;
    public String detectedSource;
    public Instant detectedAt;
    public Instant firstImpactAt;
    public Instant lastObservedAt;
    public Instant lastAnomalyAt;
    public Instant acknowledgedAt;
    public String acknowledgedBy;
    /** 转派后仍须排除实际参与本轮整改的人员，避免处置人与复核人重合。 */
    public Set<String> handlers = new java.util.LinkedHashSet<>();
    public Instant startedAt;
    public Instant lastProgressAt;
    public Instant nextUpdateAt;
    public Instant nextEvaluateAt;
    public Instant nextDueAt;
    public Instant controlledAt;
    public Instant submittedAt;
    public Instant resolvedAt;
    public Instant closedAt;
    public Instant reviewDueAt;
    public Instant verifyDueAt;
    public Instant extendedUntil;
    public boolean extensionForSubmit;
    public boolean extensionRequestedForSubmit;
    public String terminationType;
    public boolean responseOverdue;
    public boolean actionOverdue;
    public boolean remediationOverdue;
    public boolean overdueOnUpgrade;
    public boolean ticketAllowed;
    public boolean alertAllowed;
    public boolean needsVerification = true;
    public int schemaVersion;
    public PatrolRisk risk;
    public PatrolRisk scheduledRisk;
    public Set<PatrolRisk.Fact> trustedFacts = Set.of();
    public List<String> evidenceRefs = List.of();
    public PatrolGrade grade;
    public PatrolTiming timing = PatrolTiming.NONE;
    public Route route;
    public Change pendingChange;
    public Control control;
    public boolean controlWarned;
    public Plan plan;
    public Long attemptId;
    public boolean retryable;
    public Long restoredId;
    public Long duplicateId;
    public String postmortem;
    public String fixVersion;
    public String acceptanceCriteria;
    public String fixEvidence;
    public String reviewer;
    public String reviewerEvidence;
    public String confirmer;
    public String lastProgress;
    public Instant reminderAt;
    /** 本轮首次确认或上次超时提醒的登记时刻。投递延迟时按实际送达时间顺延。 */
    public Instant lastP0NoticeAt;
    /** 同一时刻只有一个可投递的事件版本。旧快照缺省为 null，尚未登记或继承普通巡检时为 0。 */
    public Long p0NoticeVersion;
    public Instant createdAt;
    public Instant updatedAt;
    public long version;

    public boolean active() { return activeKey == 0; }
    public boolean restricted() { return restrictedKey != null; }
    public String priority() { return PatrolGrade.highest(currentSeverity, alertSeverity); }
    public boolean controlled() {
        return handlingStatus == Status.CONTROLLED || handlingStatus == Status.AWAITING_CONFIRMATION
                || handlingStatus == Status.RECHECKING && control != null;
    }
}
