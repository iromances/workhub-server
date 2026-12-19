package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.service.ops.ClosedLoopSwitches;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 平台监控的一轮（REQ-8537152e）：读增量并归并成事件、分流、攒批派发、对未结束的批次对账。
 * 由归并任务每 30 秒调用一次，也可以手动触发。业务开关关闭时直接返回；任何一步失败都写审计并向上抛，
 * 由任务框架记为失败，水位不前进，下一轮重试。
 */
@Service
public class SignalMonitorRunner {
    private static final Logger log = LoggerFactory.getLogger(SignalMonitorRunner.class);

    private final ClosedLoopSwitches switches;
    private final SignalMergeService merge;
    private final SignalDispatchService dispatch;
    private final SignalBatchService batches;
    private final SignalNotifier notifier;

    public SignalMonitorRunner(ClosedLoopSwitches switches, SignalMergeService merge, SignalDispatchService dispatch,
                               SignalBatchService batches, SignalNotifier notifier) {
        this.switches = switches;
        this.merge = merge;
        this.dispatch = dispatch;
        this.batches = batches;
        this.notifier = notifier;
    }

    /** @return 本轮的摘要，供任务执行记录使用。 */
    public String runOnce() {
        if (!switches.signal()) return "disabled";
        try {
            SignalMergeService.Scan scan = merge.ingest();
            SignalDispatchService.Dispatched dispatched = dispatch.dispatch();
            batches.reconcile();
            String summary = "rows=" + scan.rows() + ", transitions=" + scan.transitions() + ", incidents=" + scan.created()
                    + ", batches=" + dispatched.batches();
            if (scan.rows() > 0 || dispatched.batches() > 0) log.info("Signal monitor scan: {}", summary);
            return summary;
        } catch (RuntimeException ex) {
            notifier.auditFailure("SIGNAL_MERGE_FAILED", "SIGNAL_JOB", "OPS_SIGNAL_MERGE",
                    ex.getClass().getSimpleName() + ": " + ex.getMessage());
            throw ex;
        }
    }
}
