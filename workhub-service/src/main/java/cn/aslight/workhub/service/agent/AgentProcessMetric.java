package cn.aslight.workhub.service.agent;

import org.slf4j.LoggerFactory;
import java.util.LinkedHashMap;
import java.util.concurrent.atomic.LongAdder;

/** 只汇总有限种事件，不以会话、账号、工具名称或业务数据作维度。 */
enum AgentProcessMetric {
    MCP, CLI, SUMMARY, FILTERED, INCOMPLETE, UNKNOWN, DENIED,
    COLLECT_FAILURE, WRITE_FAILURE, NOTIFY_FAILURE, READ_FAILURE, POLL_RECOVERY;

    private final LongAdder count = new LongAdder();

    void increment() { count.increment(); }

    static void report() {
        var result = new LinkedHashMap<String, Long>();
        for (var metric : values()) {
            long value = metric.count.sumThenReset();
            if (value > 0) result.put(metric.name(), value);
        }
        if (!result.isEmpty()) LoggerFactory.getLogger(AgentProcessMetric.class).info("会话过程每分钟汇总 {}", result);
    }
}
