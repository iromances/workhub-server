package cn.aslight.workhub.model.ops;

import java.time.Instant;
import java.util.List;

/**
 * {@code search_business_logs} 的返回。{@code indexPatterns} 沿用原字段名，实际内容是读取目标清单：
 * ELK 来源是索引模式，LTS 来源是「日志组ID/日志流ID」（REQ-ac608c0d）。
 */
public record BusinessLogSearchResponse(String businessLineCode,
                                        String environmentCode,
                                        List<String> indexPatterns,
                                        List<String> serviceNames,
                                        List<String> levels,
                                        Instant from,
                                        Instant to,
                                        int limit,
                                        int count,
                                        boolean truncated,
                                        boolean dataMasked,
                                        List<ElkSystemAlertLog> items,
                                        BusinessLogQueryEvidence executionEvidence,
                                        String sourceType) {
    public BusinessLogSearchResponse(String businessLineCode, String environmentCode, List<String> indexPatterns,
            List<String> serviceNames, List<String> levels, Instant from, Instant to, int limit, int count,
            boolean truncated, boolean dataMasked, List<ElkSystemAlertLog> items,
            BusinessLogQueryEvidence executionEvidence) {
        this(businessLineCode, environmentCode, indexPatterns, serviceNames, levels, from, to, limit, count, truncated,
                dataMasked, items, executionEvidence, SystemAlertLogSourceType.ELK.name());
    }

    public BusinessLogSearchResponse(String businessLineCode, String environmentCode, List<String> indexPatterns,
            List<String> serviceNames, List<String> levels, Instant from, Instant to, int limit, int count,
            boolean truncated, boolean dataMasked, List<ElkSystemAlertLog> items) {
        this(businessLineCode, environmentCode, indexPatterns, serviceNames, levels, from, to, limit, count, truncated,
                dataMasked, items, null, SystemAlertLogSourceType.ELK.name());
    }
}
