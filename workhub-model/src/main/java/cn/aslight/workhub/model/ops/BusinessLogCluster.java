package cn.aslight.workhub.model.ops;

import java.time.Instant;
import java.util.List;

/**
 * 聚类视图里的一类日志（REQ-a365eca5）：同一服务、同一级别、归一化后相同的消息。
 * {@code count} 在样本覆盖全部命中时是精确条数，否则只是样本内的条数；样例与 traceId 都取自样本。
 */
public record BusinessLogCluster(String service,
                                  String level,
                                  String errorType,
                                  String messageTemplate,
                                  int count,
                                  Instant firstAt,
                                  Instant lastAt,
                                  List<ElkSystemAlertLog> samples,
                                  List<String> traceIds) {
}
