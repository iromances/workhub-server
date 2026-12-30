package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.dao.ops.OpsMonitorMapper;
import cn.aslight.workhub.model.ops.OpsMonitorEntity;
import cn.aslight.workhub.model.ops.XxlJobDashboardResponse;
import cn.aslight.workhub.model.ops.XxlJobFailedJobResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.List;

/** REQ-172f8541：失败告警站内信已删除（改由数字员工巡检通知）；本服务保留扫描与监测状态落库，供巡检读取，并按任务写卡死与静默任务的信号（REQ-c7c6b289）。 */
@Service
public class XxlJobFailureAlertService {

    private static final Logger log = LoggerFactory.getLogger(XxlJobFailureAlertService.class);
    private static final String XXL_JOB = "XXL_JOB";

    private final OpsMonitorMapper opsMonitorMapper;
    private final OpsMonitorSchemaInitializer schemaInitializer;
    private final XxlJobMonitorCollector xxlJobMonitorCollector;
    /** REQ-8537152e：状态变化时写翻转流水；延迟注入，未配置时按原样只落状态。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private cn.aslight.workhub.service.ops.signal.MonitorStatusService monitorStatus;
    /** REQ-c7c6b289：卡死与静默任务没有“已结束的失败日志”，只能在这轮巡检里按时间窗口查；延迟注入，未配置时只做整库统计。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private cn.aslight.workhub.service.ops.signal.XxlJobTaskSignalCollector taskSignals;

    public XxlJobFailureAlertService(OpsMonitorMapper opsMonitorMapper,
                                     OpsMonitorSchemaInitializer schemaInitializer,
                                     XxlJobMonitorCollector xxlJobMonitorCollector) {
        this.opsMonitorMapper = opsMonitorMapper;
        this.schemaInitializer = schemaInitializer;
        this.xxlJobMonitorCollector = xxlJobMonitorCollector;
    }

    /** 测试里注入任务失败采集器。 */
    void wireTaskSignals(cn.aslight.workhub.service.ops.signal.XxlJobTaskSignalCollector taskSignals) {
        this.taskSignals = taskSignals;
    }

    public void scanAndAlert() {
        schemaInitializer.ensureInitialized();
        List<OpsMonitorEntity> monitors = opsMonitorMapper.findAll(XXL_JOB, null, null, null, true, null, null);
        int failureCount = 0;
        int stuck = 0;
        int silent = 0;
        for (OpsMonitorEntity monitor : monitors) {
            try {
                XxlJobDashboardResponse dashboard = xxlJobMonitorCollector.collect(monitor);
                recordResult(monitor, dashboard.status(), dashboard.message(), false);
                failureCount += dashboard.failedJobs().size();
                // 整库统计成功才查卡死与静默任务；它们出错只记日志，不影响监测状态
                if (taskSignals != null) {
                    try {
                        stuck += taskSignals.ingestStuck(monitor);
                        silent += taskSignals.ingestSilent(monitor);
                    } catch (RuntimeException ex) {
                        log.warn("XXL-JOB stuck/silent task signal collection failed. monitorId={}, errorType={}, reason={}",
                                monitor.getId(), ex.getClass().getSimpleName(), ex.getMessage());
                    }
                }
            } catch (Exception ex) {
                String message = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
                recordResult(monitor, "ERROR", message, true);
                log.warn("XXL-JOB failure alert scan failed. monitorId={}, message={}", monitor.getId(), message, ex);
            }
        }
        log.info("XXL-JOB failure alert scan finished. monitorCount={}, failureCandidateCount={}, stuckTaskSignals={}, silentTaskSignals={}",
                monitors.size(), failureCount, stuck, silent);
    }

    /** 落监测状态；配置了翻转流水服务时由它锁行、比较旧状态并写流水。 */
    private void recordResult(OpsMonitorEntity monitor, String status, String message, boolean checkFailed) {
        if (monitorStatus != null) {
            monitorStatus.recordResult(monitor.getId(), monitor.getMonitorType(), monitor.getMonitorKey(),
                    monitor.getBusinessLineCode(), monitor.getEnvironmentCode(), status, message, checkFailed);
            return;
        }
        opsMonitorMapper.updateCheckResult(monitor.getId(), status, message);
    }
}
