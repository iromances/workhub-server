package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.service.ops.ClosedLoopSwitches;
import cn.aslight.workhub.service.ops.patrol.PatrolReconcileService;
import cn.aslight.workhub.service.ops.patrol.PatrolTaskService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * 平台监控的一轮（REQ-8537152e）：读增量并归并成事件、分流、攒批派发、对未结束的批次对账，
 * 然后给巡检任务对账并把例外回报给巡检负责人。由归并任务每 30 秒调用一次，也可以手动触发。
 * 业务开关关闭时直接返回；扫描与分发任何一步失败都写审计并向上抛，由任务框架记为失败，水位不前进，下一轮重试。
 * 巡检任务的对账与回报排在后面单独兜住：它们出错不影响水位，下一轮再来。
 */
@Service
public class SignalMonitorRunner {
    private static final Logger log = LoggerFactory.getLogger(SignalMonitorRunner.class);

    private final ClosedLoopSwitches switches;
    private final SignalMergeService merge;
    private final SignalDispatchService dispatch;
    private final SignalBatchService batches;
    private final SignalNotifier notifier;
    private final PatrolTaskService patrolTasks;
    private final PatrolReconcileService patrolReconcile;

    public SignalMonitorRunner(ClosedLoopSwitches switches, SignalMergeService merge, SignalDispatchService dispatch,
                               SignalBatchService batches, SignalNotifier notifier, PatrolTaskService patrolTasks,
                               PatrolReconcileService patrolReconcile) {
        this.switches = switches;
        this.merge = merge;
        this.dispatch = dispatch;
        this.batches = batches;
        this.notifier = notifier;
        this.patrolTasks = patrolTasks;
        this.patrolReconcile = patrolReconcile;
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
            return summary + patrol();
        } catch (RuntimeException ex) {
            notifier.auditFailure("SIGNAL_MERGE_FAILED", "SIGNAL_JOB", "OPS_SIGNAL_MERGE",
                    ex.getClass().getSimpleName() + ": " + ex.getMessage());
            throw ex;
        }
    }

    /** 巡检任务对账与例外回报：失败只写审计，不向上抛，免得挡住信号扫描的水位。 */
    private String patrol() {
        try {
            patrolTasks.reconcile();
            PatrolReconcileService.Exceptions reported = patrolReconcile.reportExceptions();
            return reported.immediate() + reported.digests() > 0
                    ? ", patrolReports=" + (reported.immediate() + reported.digests()) : "";
        } catch (RuntimeException ex) {
            log.warn("Patrol reconcile failed. errorType={}, reason={}", ex.getClass().getSimpleName(), ex.getMessage());
            notifier.auditFailure("PATROL_RECONCILE_FAILED", "PATROL_TASK", "OPS_SIGNAL_MERGE",
                    ex.getClass().getSimpleName() + ": " + ex.getMessage());
            return "";
        }
    }
}
