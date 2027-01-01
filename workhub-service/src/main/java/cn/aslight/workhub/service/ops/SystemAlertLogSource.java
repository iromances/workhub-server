package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.model.ops.ElkSystemAlertLog;
import cn.aslight.workhub.model.ops.SystemAlertScopeEntity;

import java.time.Instant;
import java.util.List;
import java.util.function.Consumer;

/**
 * 系统预警采集读取日志的来源。REQ-ac608c0d 起不只 ES：采集、存储、核实只认这个接口，按范围自己的来源类型选实现，
 * 见 {@link LogSourceRouter}。
 */
public interface SystemAlertLogSource {
    /** ES毫秒级date字段对range边界按包含方向取整；该偏差内的边界文档视为区间内，超出仍按越界失败。 */
    long BOUNDARY_TOLERANCE_MS = 1L;

    /** 本实现读取的来源类型，取值见 {@link cn.aslight.workhub.model.ops.SystemAlertLogSourceType}。 */
    String sourceType();

    /**
     * 该来源对一个范围的运行参数。来源未启用时 {@link Runtime#enabled()} 为 false；配置缺失时抛异常，由调用方决定怎么呈现。
     * 这里不校验范围自己的目标（索引模式、日志流）：目标不合法由 {@link #readErrorPage} 报出来，与原先一致。
     */
    Runtime runtime(SystemAlertScopeEntity scope);

    /** 不分页的旧读法，只有 ES 实现它；主代码已无调用。 */
    SyncResult readErrors(String indexPattern, List<String> serviceNames, String environmentCode, Instant fromInclusive,
                          Consumer<ElkSystemAlertLog> consumer);

    /**
     * 读固定区间里的一页。第一个参数是读取目标的表达式（见 {@link SystemAlertScopeEntity#targetExpression()}），由实现自己解析。
     * 返回页的 {@code next} 为空表示区间已读完。
     */
    default ErrorPage readErrorPage(String targetExpression, List<String> services, String environment, Instant from,
                                    Instant to, Position position) {
        throw new IllegalStateException("日志来源尚未提供持久分页协议");
    }

    record Runtime(boolean enabled, int lookbackMinutes, int requestTimeoutSeconds, String targetBindingHash) { }

    /** 续读位置：游标内容对存储层不透明，由来源实现自己解释；{@code targetHash} 是读取目标的绑定摘要，变化后不能拼接区间。 */
    record Position(String cursorJson, String targetHash) { }

    record ErrorPage(List<ElkSystemAlertLog> events, Position next, boolean complete, boolean contentTruncated,
                     LogQueryReceipt execution) { }

    class RestartRequired extends IllegalStateException {
        public RestartRequired(String message) { super(message); }
    }

    record SyncResult(int fetchedCount, Instant latestOccurredAt, boolean complete) {
        public SyncResult(int fetchedCount, Instant latestOccurredAt) { this(fetchedCount, latestOccurredAt, false); }
    }
}
