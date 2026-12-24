package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.model.ops.ElkSystemAlertLog;

import java.time.Instant;
import java.util.List;

/**
 * {@code search_business_logs} 用到的三类查询。ELK 与华为云 LTS 各有一个实现，按范围的来源类型选（REQ-ac608c0d）。
 * 第一个参数都是读取目标的表达式，由实现自己解析，调用方不接触索引或日志流。
 */
public interface LogSearchPort {

    /** 本实现读取的来源类型，取值见 {@link cn.aslight.workhub.model.ops.SystemAlertLogSourceType}。 */
    String sourceType();

    /** 按时间倒序返回最多 {@code limit} 条，带查询回执。 */
    SearchResult searchLogs(String targetExpression, List<String> serviceNames, String environmentCode, List<String> levels,
                            Instant from, Instant to, String phrase, String traceId, String requestId, int limit);

    /** 精确总数与每个「服务加级别」的条数；来源给不出精确条数时抛 {@link CountUnavailableException}。 */
    CountSummary countLogs(String targetExpression, List<String> serviceNames, String environmentCode, List<String> levels,
                           Instant from, Instant to, String phrase, String traceId, String requestId, String errorType)
            throws CountUnavailableException;

    /** 按时间倒序一次取回归并所需的样本；{@code truncated} 表示命中数多于取回的条数。 */
    Samples fetchLogSamples(String targetExpression, List<String> serviceNames, String environmentCode, List<String> levels,
                            Instant from, Instant to, String phrase, String traceId, String requestId, String errorType, int size);

    record ServiceLevelCount(String service, String level, long count) {
    }

    /** {@code servicesTruncated} 表示服务种类超过了桶上限，分组条数不完整。 */
    record CountSummary(long totalHits, List<ServiceLevelCount> byServiceLevel, boolean servicesTruncated) {
    }

    record Samples(List<ElkSystemAlertLog> items, boolean truncated) {
    }

    record SearchResult(List<ElkSystemAlertLog> items, boolean truncated, LogQueryReceipt receipt) {
    }

    class CountUnavailableException extends IllegalStateException {
        public CountUnavailableException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
