package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.model.ops.signal.SignalModels;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;

/**
 * REQ-8537152e 信号归并与分发的全局默认值。每条业务线可以在信号配置里覆盖其中大部分（globalSlots、maxDispatchPerIncident、
 * cardinalityLimit、scanMaxRows 只有全局值）。初值来自 T-00 对最近 7 天真实信号的回放（见需求目录的验证证据/回放）。
 */
@Component
public record SignalDefaults(
        @Value("${workhub.patrol.signal.defaults.new-window-hours:24}") int newWindowHours,
        @Value("${workhub.patrol.signal.defaults.spike-window-minutes:10}") int spikeWindowMinutes,
        /** 回放里各指纹 10 分钟内出现次数的 P99 为 35，之上的都是批量作业的真实爆发。 */
        @Value("${workhub.patrol.signal.defaults.spike-threshold:50}") int spikeThreshold,
        @Value("${workhub.patrol.signal.defaults.recurrent-quiet-days:7}") int recurrentQuietDays,
        @Value("${workhub.patrol.signal.defaults.chronic-days:7}") int chronicDays,
        /** 慢性判定的稳定倍数（百分比）：各天次数里最多的是最少的不超过这个倍数才算“数量没有变化”。 */
        @Value("${workhub.patrol.signal.defaults.chronic-stable-ratio:200}") int chronicStableRatio,
        @Value("${workhub.patrol.signal.defaults.stop-minutes:30}") int stopMinutes,
        @Value("${workhub.patrol.signal.defaults.batch-window-seconds:60}") int batchWindowSeconds,
        @Value("${workhub.patrol.signal.defaults.batch-size:10}") int batchSize,
        @Value("${workhub.patrol.signal.defaults.line-slots:1}") int lineSlots,
        @Value("${workhub.patrol.signal.defaults.redispatch-minutes:60}") int redispatchMinutes,
        @Value("${workhub.patrol.signal.defaults.shift-hours:24}") int shiftHours,
        @Value("${workhub.patrol.signal.defaults.shift-max-batches:20}") int shiftMaxBatches,
        /** 等待派发的事件超过这个数就通报“巡检积压”。 */
        @Value("${workhub.patrol.signal.defaults.backlog-threshold:50}") int backlogThreshold,
        @Value("${workhub.patrol.signal.defaults.fallback-minutes:10}") int fallbackMinutes,
        @Value("${workhub.patrol.signal.defaults.global-slots:10}") int globalSlots,
        /** 一个事件核实后仍没有结论时，最多派几次；超过后转人工，不再自动派。 */
        @Value("${workhub.patrol.signal.defaults.max-dispatch-per-incident:3}") int maxDispatchPerIncident,
        @Value("${workhub.patrol.signal.defaults.hard-signal-types:XXL_JOB}") String hardSignalTypes,
        /** 单个服务 10 分钟内新出现的指纹数超过它就降级归并；回放里的峰值是 74。 */
        @Value("${workhub.patrol.signal.cardinality-limit:200}") int cardinalityLimit,
        @Value("${workhub.patrol.signal.scan-max-rows:20000}") int scanMaxRows,
        /** 信号核实轮次是否允许数字员工开子代理；放开前先小范围实测。 */
        @Value("${workhub.patrol.signal.subagent-enabled:false}") boolean subagentEnabled,
        /**
         * 回来的问题不再按停止时间切碎（v1.14）：同一个指纹在这个时长内刚结束过一段，下一段就按这个时长判断停止，
         * 不按「事件停止时间」；0 表示关闭。只有全局值。
         */
        @Value("${workhub.patrol.signal.defaults.recurring-stop-minutes:1440}") int recurringStopMinutes) {

    /** 全局默认的一套参数。 */
    public SignalModels.SignalParams params() {
        return new SignalModels.SignalParams(newWindowHours, spikeWindowMinutes, spikeThreshold, recurrentQuietDays, chronicDays,
                chronicStableRatio, stopMinutes, batchWindowSeconds, batchSize, lineSlots, redispatchMinutes, shiftHours,
                shiftMaxBatches, backlogThreshold, fallbackMinutes, globalSlots, splitTypes(hardSignalTypes));
    }

    /** 逗号分隔的类型清单，去空、去重、大写。 */
    public static List<String> splitTypes(String value) {
        if (value == null || value.isBlank()) return List.of();
        return Arrays.stream(value.split(",")).map(String::strip).filter(s -> !s.isEmpty()).distinct().map(String::toUpperCase).toList();
    }
}
