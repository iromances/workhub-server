package cn.aslight.workhub.model.ops;

import java.time.Instant;
import java.util.List;

/**
 * 业务日志的聚类视图（REQ-a365eca5）。{@code countKind} 为 {@code EXACT} 表示样本覆盖了全部命中，
 * 各类条数精确；为 {@code SAMPLE} 表示只取到一部分，各类条数是样本内的条数，覆盖率见 {@code coverage}。
 * {@code totalHits} 与 {@code byServiceLevel} 来自聚合，聚合被拒绝时为空，原因见 {@code note}。
 */
public record BusinessLogClusterResponse(String businessLineCode,
                                         String environmentCode,
                                         List<String> serviceNames,
                                         List<String> levels,
                                         Instant from,
                                         Instant to,
                                         boolean dataMasked,
                                         String view,
                                         Long totalHits,
                                         String countKind,
                                         int sampleSize,
                                         Double coverage,
                                         List<BusinessLogServiceLevelCount> byServiceLevel,
                                         List<BusinessLogCluster> clusters,
                                         int clusterCount,
                                         boolean truncated,
                                         String note) {
}
