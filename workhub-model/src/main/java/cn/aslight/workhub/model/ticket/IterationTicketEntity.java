package cn.aslight.workhub.model.ticket;

import java.time.LocalDateTime;

/**
 * 需求管理 · 迭代工单主表实体（REQ-2c66af44）。
 * 统一承接数字员工会话按需建单与页面手工建单，管理开发、测试、验收、上线全生命周期。
 */
public class IterationTicketEntity {
    private Long id;
    private String ticketNo;
    private String title;
    private String severity;
    private String status;
    private String businessLineCode;
    private String environmentCode;
    /** 所属系统：取自项目管理「涉及系统」清单的 system_name（同名系统可挂多条业务线，与 businessLineCode 共同确定）。 */
    private String systemName;
    private String sourceType;
    private String sourceAgentId;
    private String sourceAgentName;
    private String sourceConversationId;
    private String sourceRunId;
    private String sourceReportId;
    private String signature;
    private String problemSummary;
    private String evidenceSummary;
    private String rootCause;
    private String fixSuggestion;
    /** 巡检自动建单（v2.2）：同一签名被巡检发现的累计次数、最近一次发现时间、「问题引入人」线索与核实结果（JSON 文本）。 */
    private int occurrenceCount;
    private LocalDateTime firstSeenAt;
    private String firstSeenSource;
    private String initialSeverity;
    private String peakSeverity;
    private Long assessmentId;

    public Long getAssessmentId() { return assessmentId; }
    public void setAssessmentId(Long assessmentId) { this.assessmentId = assessmentId; }
    private LocalDateTime lastSeenAt;
    private String introducerJson;

    private String devOwner;
    private String testOwner;
    private String acceptanceOwner;
    private String releaseOwner;

    private boolean autoDevEnabled;
    private String repoName;
    private String branchName;
    private String commitSha;
    private String mrUrl;
    private String devSummary;
    private String devAgentId;
    private String devConversationId;
    private String devAiStatus;
    private LocalDateTime devCompletedAt;

    private String testEnvCode;
    private boolean autoTestReviewEnabled;
    private String aiReviewStatus;
    private String aiReviewSummary;
    private String aiReviewFindingsJson;
    private boolean autoZentaoEnabled;
    private String zentaoTestTaskNo;
    private String zentaoTestTaskUrl;
    private boolean autoJenkinsEnabled;
    private String jenkinsJobName;
    private String jenkinsBuildUrl;
    private String jenkinsBuildStatus;
    private String testResult;
    private String testSummary;
    private LocalDateTime testedAt;

    private boolean autoAcceptanceEnabled;
    private String acceptanceAgentId;
    private String acceptanceConversationId;
    private String acceptanceResult;
    private String acceptanceSummary;
    private LocalDateTime acceptedAt;

    private boolean autoReleaseCheckEnabled;
    private String releaseVersion;
    private String releaseSummary;
    private LocalDateTime releasedAt;
    private String releaseCheckAgentId;
    private String releaseCheckConversationId;

    private String closedReason;
    /** REQ-8537152e 闭环：确认时间与人、响应与解决到期时间（来自通报策略）、升级级别（0 未升级，1 响应超时，2 解决超时）与时间、关闭时间。 */
    private LocalDateTime acknowledgedAt;
    private String acknowledgedBy;
    private LocalDateTime respondDueAt;
    private LocalDateTime resolveDueAt;
    private int escalationLevel;
    private LocalDateTime lastEscalatedAt;
    private LocalDateTime closedAt;
    private String createdBy;
    private long version;
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    public Long getId() { return id; }
    public void setId(Long id) { this.id = id; }
    public String getTicketNo() { return ticketNo; }
    public void setTicketNo(String ticketNo) { this.ticketNo = ticketNo; }
    public String getTitle() { return title; }
    public void setTitle(String title) { this.title = title; }
    public String getSeverity() { return severity; }
    public void setSeverity(String severity) { this.severity = severity; }
    public String getStatus() { return status; }
    public void setStatus(String status) { this.status = status; }
    public String getBusinessLineCode() { return businessLineCode; }
    public void setBusinessLineCode(String businessLineCode) { this.businessLineCode = businessLineCode; }
    public String getEnvironmentCode() { return environmentCode; }
    public void setEnvironmentCode(String environmentCode) { this.environmentCode = environmentCode; }
    public String getSystemName() { return systemName; }
    public void setSystemName(String systemName) { this.systemName = systemName; }
    public String getSourceType() { return sourceType; }
    public void setSourceType(String sourceType) { this.sourceType = sourceType; }
    public String getSourceAgentId() { return sourceAgentId; }
    public void setSourceAgentId(String sourceAgentId) { this.sourceAgentId = sourceAgentId; }
    public String getSourceAgentName() { return sourceAgentName; }
    public void setSourceAgentName(String sourceAgentName) { this.sourceAgentName = sourceAgentName; }
    public String getSourceConversationId() { return sourceConversationId; }
    public void setSourceConversationId(String sourceConversationId) { this.sourceConversationId = sourceConversationId; }
    public String getSourceRunId() { return sourceRunId; }
    public void setSourceRunId(String sourceRunId) { this.sourceRunId = sourceRunId; }
    public String getSourceReportId() { return sourceReportId; }
    public void setSourceReportId(String sourceReportId) { this.sourceReportId = sourceReportId; }
    public String getSignature() { return signature; }
    public void setSignature(String signature) { this.signature = signature; }
    public String getProblemSummary() { return problemSummary; }
    public void setProblemSummary(String problemSummary) { this.problemSummary = problemSummary; }
    public String getEvidenceSummary() { return evidenceSummary; }
    public void setEvidenceSummary(String evidenceSummary) { this.evidenceSummary = evidenceSummary; }
    public String getRootCause() { return rootCause; }
    public void setRootCause(String rootCause) { this.rootCause = rootCause; }
    public String getFixSuggestion() { return fixSuggestion; }
    public void setFixSuggestion(String fixSuggestion) { this.fixSuggestion = fixSuggestion; }
    public int getOccurrenceCount() { return occurrenceCount; }
    public void setOccurrenceCount(int occurrenceCount) { this.occurrenceCount = occurrenceCount; }
    /** 通知只认来源，历史巡检单即使缺签名或环境也不能按普通工单另行发信。 */
    public boolean patrolOrigin() {
        return assessmentId != null || "AGENT_PATROL".equals(sourceType);
    }

    public boolean trackedPatrol() {
        return "AGENT_PATROL".equals(sourceType) && signature != null && !signature.isBlank()
                && businessLineCode != null && !businessLineCode.isBlank()
                && environmentCode != null && !environmentCode.isBlank();
    }

    public LocalDateTime getFirstSeenAt() { return firstSeenAt; }
    public void setFirstSeenAt(LocalDateTime firstSeenAt) { this.firstSeenAt = firstSeenAt; }
    public String getFirstSeenSource() { return firstSeenSource; }
    public void setFirstSeenSource(String firstSeenSource) { this.firstSeenSource = firstSeenSource; }
    public String getInitialSeverity() { return initialSeverity; }
    public void setInitialSeverity(String initialSeverity) { this.initialSeverity = initialSeverity; }
    public String getPeakSeverity() { return peakSeverity; }
    public void setPeakSeverity(String peakSeverity) { this.peakSeverity = peakSeverity; }
    public LocalDateTime getLastSeenAt() { return lastSeenAt; }
    public void setLastSeenAt(LocalDateTime lastSeenAt) { this.lastSeenAt = lastSeenAt; }
    public String getIntroducerJson() { return introducerJson; }
    public void setIntroducerJson(String introducerJson) { this.introducerJson = introducerJson; }

    public String getDevOwner() { return devOwner; }
    public void setDevOwner(String devOwner) { this.devOwner = devOwner; }
    public String getTestOwner() { return testOwner; }
    public void setTestOwner(String testOwner) { this.testOwner = testOwner; }
    public String getAcceptanceOwner() { return acceptanceOwner; }
    public void setAcceptanceOwner(String acceptanceOwner) { this.acceptanceOwner = acceptanceOwner; }
    public String getReleaseOwner() { return releaseOwner; }
    public void setReleaseOwner(String releaseOwner) { this.releaseOwner = releaseOwner; }

    public boolean isAutoDevEnabled() { return autoDevEnabled; }
    public void setAutoDevEnabled(boolean autoDevEnabled) { this.autoDevEnabled = autoDevEnabled; }
    public String getRepoName() { return repoName; }
    public void setRepoName(String repoName) { this.repoName = repoName; }
    public String getBranchName() { return branchName; }
    public void setBranchName(String branchName) { this.branchName = branchName; }
    public String getCommitSha() { return commitSha; }
    public void setCommitSha(String commitSha) { this.commitSha = commitSha; }
    public String getMrUrl() { return mrUrl; }
    public void setMrUrl(String mrUrl) { this.mrUrl = mrUrl; }
    public String getDevSummary() { return devSummary; }
    public void setDevSummary(String devSummary) { this.devSummary = devSummary; }
    public String getDevAgentId() { return devAgentId; }
    public void setDevAgentId(String devAgentId) { this.devAgentId = devAgentId; }
    public String getDevConversationId() { return devConversationId; }
    public void setDevConversationId(String devConversationId) { this.devConversationId = devConversationId; }
    public String getDevAiStatus() { return devAiStatus; }
    public void setDevAiStatus(String devAiStatus) { this.devAiStatus = devAiStatus; }
    public LocalDateTime getDevCompletedAt() { return devCompletedAt; }
    public void setDevCompletedAt(LocalDateTime devCompletedAt) { this.devCompletedAt = devCompletedAt; }

    public String getTestEnvCode() { return testEnvCode; }
    public void setTestEnvCode(String testEnvCode) { this.testEnvCode = testEnvCode; }
    public boolean isAutoTestReviewEnabled() { return autoTestReviewEnabled; }
    public void setAutoTestReviewEnabled(boolean autoTestReviewEnabled) { this.autoTestReviewEnabled = autoTestReviewEnabled; }
    public String getAiReviewStatus() { return aiReviewStatus; }
    public void setAiReviewStatus(String aiReviewStatus) { this.aiReviewStatus = aiReviewStatus; }
    public String getAiReviewSummary() { return aiReviewSummary; }
    public void setAiReviewSummary(String aiReviewSummary) { this.aiReviewSummary = aiReviewSummary; }
    public String getAiReviewFindingsJson() { return aiReviewFindingsJson; }
    public void setAiReviewFindingsJson(String aiReviewFindingsJson) { this.aiReviewFindingsJson = aiReviewFindingsJson; }
    public boolean isAutoZentaoEnabled() { return autoZentaoEnabled; }
    public void setAutoZentaoEnabled(boolean autoZentaoEnabled) { this.autoZentaoEnabled = autoZentaoEnabled; }
    public String getZentaoTestTaskNo() { return zentaoTestTaskNo; }
    public void setZentaoTestTaskNo(String zentaoTestTaskNo) { this.zentaoTestTaskNo = zentaoTestTaskNo; }
    public String getZentaoTestTaskUrl() { return zentaoTestTaskUrl; }
    public void setZentaoTestTaskUrl(String zentaoTestTaskUrl) { this.zentaoTestTaskUrl = zentaoTestTaskUrl; }
    public boolean isAutoJenkinsEnabled() { return autoJenkinsEnabled; }
    public void setAutoJenkinsEnabled(boolean autoJenkinsEnabled) { this.autoJenkinsEnabled = autoJenkinsEnabled; }
    public String getJenkinsJobName() { return jenkinsJobName; }
    public void setJenkinsJobName(String jenkinsJobName) { this.jenkinsJobName = jenkinsJobName; }
    public String getJenkinsBuildUrl() { return jenkinsBuildUrl; }
    public void setJenkinsBuildUrl(String jenkinsBuildUrl) { this.jenkinsBuildUrl = jenkinsBuildUrl; }
    public String getJenkinsBuildStatus() { return jenkinsBuildStatus; }
    public void setJenkinsBuildStatus(String jenkinsBuildStatus) { this.jenkinsBuildStatus = jenkinsBuildStatus; }
    public String getTestResult() { return testResult; }
    public void setTestResult(String testResult) { this.testResult = testResult; }
    public String getTestSummary() { return testSummary; }
    public void setTestSummary(String testSummary) { this.testSummary = testSummary; }
    public LocalDateTime getTestedAt() { return testedAt; }
    public void setTestedAt(LocalDateTime testedAt) { this.testedAt = testedAt; }

    public boolean isAutoAcceptanceEnabled() { return autoAcceptanceEnabled; }
    public void setAutoAcceptanceEnabled(boolean autoAcceptanceEnabled) { this.autoAcceptanceEnabled = autoAcceptanceEnabled; }
    public String getAcceptanceAgentId() { return acceptanceAgentId; }
    public void setAcceptanceAgentId(String acceptanceAgentId) { this.acceptanceAgentId = acceptanceAgentId; }
    public String getAcceptanceConversationId() { return acceptanceConversationId; }
    public void setAcceptanceConversationId(String acceptanceConversationId) { this.acceptanceConversationId = acceptanceConversationId; }
    public String getAcceptanceResult() { return acceptanceResult; }
    public void setAcceptanceResult(String acceptanceResult) { this.acceptanceResult = acceptanceResult; }
    public String getAcceptanceSummary() { return acceptanceSummary; }
    public void setAcceptanceSummary(String acceptanceSummary) { this.acceptanceSummary = acceptanceSummary; }
    public LocalDateTime getAcceptedAt() { return acceptedAt; }
    public void setAcceptedAt(LocalDateTime acceptedAt) { this.acceptedAt = acceptedAt; }

    public boolean isAutoReleaseCheckEnabled() { return autoReleaseCheckEnabled; }
    public void setAutoReleaseCheckEnabled(boolean autoReleaseCheckEnabled) { this.autoReleaseCheckEnabled = autoReleaseCheckEnabled; }
    public String getReleaseVersion() { return releaseVersion; }
    public void setReleaseVersion(String releaseVersion) { this.releaseVersion = releaseVersion; }
    public String getReleaseSummary() { return releaseSummary; }
    public void setReleaseSummary(String releaseSummary) { this.releaseSummary = releaseSummary; }
    public LocalDateTime getReleasedAt() { return releasedAt; }
    public void setReleasedAt(LocalDateTime releasedAt) { this.releasedAt = releasedAt; }
    public String getReleaseCheckAgentId() { return releaseCheckAgentId; }
    public void setReleaseCheckAgentId(String releaseCheckAgentId) { this.releaseCheckAgentId = releaseCheckAgentId; }
    public String getReleaseCheckConversationId() { return releaseCheckConversationId; }
    public void setReleaseCheckConversationId(String releaseCheckConversationId) { this.releaseCheckConversationId = releaseCheckConversationId; }

    public String getClosedReason() { return closedReason; }
    public void setClosedReason(String closedReason) { this.closedReason = closedReason; }
    public LocalDateTime getAcknowledgedAt() { return acknowledgedAt; }
    public void setAcknowledgedAt(LocalDateTime acknowledgedAt) { this.acknowledgedAt = acknowledgedAt; }
    public String getAcknowledgedBy() { return acknowledgedBy; }
    public void setAcknowledgedBy(String acknowledgedBy) { this.acknowledgedBy = acknowledgedBy; }
    public LocalDateTime getRespondDueAt() { return respondDueAt; }
    public void setRespondDueAt(LocalDateTime respondDueAt) { this.respondDueAt = respondDueAt; }
    public LocalDateTime getResolveDueAt() { return resolveDueAt; }
    public void setResolveDueAt(LocalDateTime resolveDueAt) { this.resolveDueAt = resolveDueAt; }
    public int getEscalationLevel() { return escalationLevel; }
    public void setEscalationLevel(int escalationLevel) { this.escalationLevel = escalationLevel; }
    public LocalDateTime getLastEscalatedAt() { return lastEscalatedAt; }
    public void setLastEscalatedAt(LocalDateTime lastEscalatedAt) { this.lastEscalatedAt = lastEscalatedAt; }
    public LocalDateTime getClosedAt() { return closedAt; }
    public void setClosedAt(LocalDateTime closedAt) { this.closedAt = closedAt; }
    public String getCreatedBy() { return createdBy; }
    public void setCreatedBy(String createdBy) { this.createdBy = createdBy; }
    public long getVersion() { return version; }
    public void setVersion(long version) { this.version = version; }
    public LocalDateTime getCreatedAt() { return createdAt; }
    public void setCreatedAt(LocalDateTime createdAt) { this.createdAt = createdAt; }
    public LocalDateTime getUpdatedAt() { return updatedAt; }
    public void setUpdatedAt(LocalDateTime updatedAt) { this.updatedAt = updatedAt; }
}
