package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.model.ops.SystemAlertLogSourceType;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;

/** 让 ES 客户端满足检索接口：只做类型转换，查询逻辑全在 {@link ElasticsearchSystemAlertClient} 里（REQ-ac608c0d）。 */
@Component
public class ElasticsearchLogSearchAdapter implements LogSearchPort {

    private final ElasticsearchSystemAlertClient client;

    public ElasticsearchLogSearchAdapter(ElasticsearchSystemAlertClient client) {
        this.client = client;
    }

    /** 这个适配器只包 ELK 客户端，来源类型写死，免得被包装对象的返回值左右。 */
    @Override
    public String sourceType() {
        return SystemAlertLogSourceType.ELK.name();
    }

    @Override
    public SearchResult searchLogs(String targetExpression, List<String> serviceNames, String environmentCode,
                                   List<String> levels, Instant from, Instant to, String phrase, String traceId,
                                   String requestId, int limit) {
        ElasticsearchSystemAlertClient.LogSearchResult result =
                client.searchLogs(targetExpression, serviceNames, environmentCode, levels, from, to, phrase, traceId, requestId, limit);
        return new SearchResult(result.items(), result.truncated(), result.receipt());
    }

    @Override
    public CountSummary countLogs(String targetExpression, List<String> serviceNames, String environmentCode,
                                  List<String> levels, Instant from, Instant to, String phrase, String traceId,
                                  String requestId, String errorType) throws CountUnavailableException {
        try {
            ElasticsearchSystemAlertClient.LogCountSummary summary =
                    client.countLogs(targetExpression, serviceNames, environmentCode, levels, from, to, phrase, traceId, requestId, errorType);
            return new CountSummary(summary.totalHits(),
                    summary.byServiceLevel().stream()
                            .map(item -> new ServiceLevelCount(item.service(), item.level(), item.count())).toList(),
                    summary.servicesTruncated());
        } catch (ElasticsearchSystemAlertClient.LogCountUnavailableException ex) {
            throw new CountUnavailableException(ex.getMessage(), ex);
        }
    }

    @Override
    public Samples fetchLogSamples(String targetExpression, List<String> serviceNames, String environmentCode,
                                   List<String> levels, Instant from, Instant to, String phrase, String traceId,
                                   String requestId, String errorType, int size) {
        ElasticsearchSystemAlertClient.LogSamples samples =
                client.fetchLogSamples(targetExpression, serviceNames, environmentCode, levels, from, to, phrase, traceId, requestId, errorType, size);
        return new Samples(samples.items(), samples.truncated());
    }
}
