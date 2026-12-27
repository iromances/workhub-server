package cn.aslight.workhub.model.ops.signal;

import cn.aslight.workhub.model.agent.AgentScope;
import cn.aslight.workhub.model.ops.PatrolConfigOptions;

import java.time.LocalDateTime;
import java.util.List;

/** 信号归并与事件分发（REQ-8537152e）的请求与响应。实体类直接作为行模型，这里只放带派生字段的结构。 */
public final class SignalModels {
    private SignalModels() {
    }

    /** 分页结果；控制器把它转成统一的 PageResponse。 */
    public record Page<T>(long total, List<T> items) {
    }

    /** 字典归类的写入内容：category 取 UNKNOWN、NOISE、KNOWN_ISSUE。 */
    public record SignalCategoryRequest(String category, String handlingNote) {
    }

    /** 标噪声的可选原因。 */
    public record SignalResolveRequest(String reason) { }

    public record SignalDismissRequest(String reason) {
    }

    /** 信号源登记的写入内容；来源编码由调用方在路径里给出。 */
    public record SignalSourceRequest(String sourceName, String signalType, String collectMode,
                                      Integer defaultIntervalSeconds, Boolean enabled, String description) {
    }

    /** 信号配置的写入内容：数值传空表示沿用全局默认。businessLineCode、environmentCode 只在新建时使用，创建后不可改。 */
    public record SignalConfigRequest(String businessLineCode, String environmentCode, Boolean enabled, String agentId,
                                      Boolean directNotifyEnabled, String hardSignalTypes,
                                      Integer newWindowHours, Integer spikeWindowMinutes, Integer spikeThreshold,
                                      Integer recurrentQuietDays, Integer chronicDays, Integer chronicStableRatio, Integer stopMinutes,
                                      Integer batchWindowSeconds, Integer batchSize, Integer lineSlots, Integer redispatchMinutes,
                                      Integer shiftHours, Integer shiftMaxBatches, Integer backlogThreshold, Integer fallbackMinutes,
                                      String remark) {
    }

    /**
     * 一条业务线实际生效的判定与分发参数（业务线单独设置的值优先于全局默认值）。
     * 时间类的参数都是正整数；chronicStableRatio 是慢性判定的稳定倍数（按百分比，200 表示最多是最少的 2 倍）。
     */
    public record SignalParams(int newWindowHours, int spikeWindowMinutes, int spikeThreshold, int recurrentQuietDays,
                               int chronicDays, int chronicStableRatio, int stopMinutes, int batchWindowSeconds, int batchSize,
                               int lineSlots, int redispatchMinutes, int shiftHours, int shiftMaxBatches, int backlogThreshold,
                               int fallbackMinutes, int globalSlots, List<String> hardSignalTypes) {
    }

    public record SignalConfigResponse(Long id, String businessLineCode, String businessLineName, String environmentCode,
                                       Boolean enabled, String agentId, String agentName, Boolean directNotifyEnabled,
                                       String hardSignalTypes, Integer newWindowHours, Integer spikeWindowMinutes, Integer spikeThreshold,
                                       Integer recurrentQuietDays, Integer chronicDays, Integer chronicStableRatio, Integer stopMinutes,
                                       Integer batchWindowSeconds, Integer batchSize, Integer lineSlots, Integer redispatchMinutes,
                                       Integer shiftHours, Integer shiftMaxBatches, Integer backlogThreshold, Integer fallbackMinutes,
                                       String remark, SignalParams effective, LocalDateTime createdAt, LocalDateTime updatedAt) {
    }

    /** 信号配置表单的下拉：启用的业务线及其环境、可接收批次的数字员工、全局默认值。 */
    public record SignalConfigOptions(List<PatrolConfigOptions.BusinessLineOption> businessLines, List<AgentOption> agents,
                                      SignalParams defaults) {
        public record AgentOption(String id, String name, String ownerName, boolean enabled, List<AgentScope> scopes) {
        }
    }

    /** eventId 固定，latestIncidentId 指向可操作的最新轮次。历史并入的副本保留证据，不增加发生轮数。 */
    public record SignalEventSummary(Long eventId, Long latestIncidentId, Long roundCount, Long mergedCount,
                                     Long totalSignalCount, Long ticketCount, LocalDateTime firstSeenAt) {
    }

    public record IncidentTrend(LocalDateTime start, LocalDateTime end, long intervalSeconds,
                                List<Long> counts, long expectedCount) {}

    public record SignalIncidentResponse(Long id, SignalEventSummary summary, String signalType, String sourceCode,
                                         String monitorType, String objectKey,
                                         String fingerprint, String businessLineCode, String environmentCode, String serviceName,
                                         String status, String reason, LocalDateTime firstSeenAt, LocalDateTime lastSeenAt,
                                         Long signalCount, Integer peakPerMinute, Long representativeSignalId, String representativeMessage,
                                         String exceptionClass, String appFrame, String loggerName, String messageTemplate,
                                         Long previousIncidentId, Long relatedTicketId, Long currentBatchId, Long lastBatchId,
                                         LocalDateTime lastDispatchedAt, LocalDateTime nextDispatchAt, Boolean pendingDispatch,
                                         Integer dispatchCount, LocalDateTime directNotifiedAt, String verificationResult,
                                         String verificationSummary, LocalDateTime verifiedAt, String dismissedBy,
                                         LocalDateTime dismissedAt, String dismissReason, LocalDateTime createdAt,
                                         String phase, Integer recurrenceCount, Integer spikeCount, LocalDateTime spikedAt,
                                         LocalDateTime fellAt, LocalDateTime stoppedAt, String stoppedBy, String stopReason, String disposition) {
    }

    /** 事件详情：原始信号行、同指纹的前序轮次与并入记录、同指纹在其他业务线的出现、当前批次。 */
    public record SignalIncidentDetail(SignalIncidentResponse incident, List<SignalRow> signals,
                                       List<SignalIncidentResponse> history, List<SignalIncidentResponse> otherLines,
                                       SignalBatchResponse currentBatch, Long historyTotal) {
    }

    public record SignalRow(Long id, String sourceType, String serviceName, String title, String message, String errorType,
                            String eventCategory, LocalDateTime occurredAt, LocalDateTime createdAt, String traceId, String requestId) {
    }

    public record SignalBatchResponse(Long id, String businessLineCode, String environmentCode, String agentId, String agentName,
                                      String conversationId, String sourceRef, Integer incidentCount, String status,
                                      boolean hasHardSignal, LocalDateTime createdAt, LocalDateTime startedAt, LocalDateTime endedAt,
                                      String runId, String reportId, LocalDateTime fallbackNotifiedAt, String fallbackReason,
                                      String resultSummary, String failureReason, List<SignalBatchItem> items) {
        public record SignalBatchItem(Long id, Long incidentId, Integer position, String findingKey, String fingerprint,
                                      String serviceName, String status, String verificationResult, String summary, String phase) {
        }
    }

    /** 归并特例的写入内容。extraReplacements 是 [[正则, 替换], ...] 的 JSON 字符串。 */
    public record SignalMergeRuleRequest(String matchType, String matchValue, String extraReplacements, String fixedTemplate,
                                         Boolean enabled, String remark) {
    }

    /** 人工反馈：这两个事件是同一个问题（MERGE），或这个事件里混了两个问题（SPLIT）；反馈落到归并特例表。 */
    public record SignalFeedback(String action, Long targetIncidentId, String note) {
    }
}
