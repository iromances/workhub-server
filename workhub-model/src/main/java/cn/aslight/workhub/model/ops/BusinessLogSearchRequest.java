package cn.aslight.workhub.model.ops;

import java.util.List;

/**
 * 业务日志搜索入参。{@code view} 为 {@code clustered} 时返回聚类视图，不传或为 {@code raw} 时返回原始视图；
 * {@code errorType} 与 {@code sampleLimit} 只对聚类视图生效（REQ-a365eca5）。
 */
public record BusinessLogSearchRequest(String businessLineCode,
                                       String environmentCode,
                                       List<String> serviceNames,
                                       List<String> levels,
                                       String from,
                                       String to,
                                       String phrase,
                                       String traceId,
                                       String requestId,
                                       Integer limit,
                                       String view,
                                       String errorType,
                                       Integer sampleLimit) {

    /** 原始视图的入参，等价于不传 {@code view}。 */
    public BusinessLogSearchRequest(String businessLineCode, String environmentCode, List<String> serviceNames,
                                    List<String> levels, String from, String to, String phrase, String traceId,
                                    String requestId, Integer limit) {
        this(businessLineCode, environmentCode, serviceNames, levels, from, to, phrase, traceId, requestId, limit,
                null, null, null);
    }
}
