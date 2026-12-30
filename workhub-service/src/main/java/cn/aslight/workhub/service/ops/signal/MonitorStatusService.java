package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.dao.ops.OpsMonitorMapper;
import cn.aslight.workhub.dao.ops.signal.MonitorStatusTransitionMapper;
import cn.aslight.workhub.model.ops.signal.MonitorStatusTransitionEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

/**
 * 监测状态的落库与翻转流水（REQ-8537152e）。xxljob 监测任务与页面上的手动检查都经这里写结果：
 * 同一事务里先锁行读出上一次状态、再写新状态，状态变化时追加一行翻转流水。归并任务按流水生成状态类事件，
 * 白名单里的类型翻转为 ERROR 时立即通报值班人。翻转流水始终记录，与信号源是否启用无关；
 * 归并任务只处理已启用来源的流水。
 */
@Service
public class MonitorStatusService {
    public static final String ERROR = "ERROR";

    private final OpsMonitorMapper monitors;
    private final MonitorStatusTransitionMapper transitions;

    public MonitorStatusService(OpsMonitorMapper monitors, MonitorStatusTransitionMapper transitions) {
        this.monitors = monitors;
        this.transitions = transitions;
    }

    public static final String CHECK_FAILED = "CHECK_FAILED";

    /** 记录一次检查结果（监测本身执行成功）。@return true 表示状态发生了翻转并写了流水。 */
    @Transactional
    public boolean recordResult(Long monitorId, String monitorType, String monitorKey, String businessLineCode,
                                String environmentCode, String status, String message) {
        return recordResult(monitorId, monitorType, monitorKey, businessLineCode, environmentCode, status, message, false);
    }

    /**
     * 记录一次检查结果。
     *
     * <p>“上一次状态”优先取这个对象最近一行翻转流水；没有流水时（功能刚上线或该监测对象第一次检查）取监测行上原有的状态，
     * 所以长期处于 ERROR 的对象不会在功能上线时被当成一次新的翻转。
     *
     * <p>监测本身执行失败（查不到 xxl-job 库等）时 checkFailed 为 true：监测行仍按原样记 ERROR 供页面显示，
     * 流水里记一行 CHECK_FAILED，归并任务不把它当成任务失败；下一次真实结果到来时状态一定与之不同，会正常翻转。
     *
     * @return true 表示写了翻转流水
     */
    @Transactional
    public boolean recordResult(Long monitorId, String monitorType, String monitorKey, String businessLineCode,
                                String environmentCode, String status, String message, boolean checkFailed) {
        if (monitorId == null || status == null || status.isBlank()) return false;
        String monitorPrevious = monitors.lockLastStatus(monitorId);
        if (monitors.updateCheckResult(monitorId, status, truncate(message, 1000)) == 0) return false;
        String objectKey = truncate(monitorKey == null || monitorKey.isBlank() ? String.valueOf(monitorId) : monitorKey, 200);
        MonitorStatusTransitionEntity latest = monitorType == null ? null : transitions.findLatest(
                truncate(businessLineCode, 32), truncate(environmentCode == null ? "" : environmentCode, 64), monitorType, objectKey);
        String previous = latest == null ? monitorPrevious : latest.getToStatus();
        String toStatus = checkFailed ? CHECK_FAILED : status;
        boolean flipped = previous == null ? ERROR.equals(toStatus) : !previous.equals(toStatus);
        LocalDateTime now = LocalDateTime.now(ZoneOffset.UTC).truncatedTo(java.time.temporal.ChronoUnit.MICROS);
        if (!flipped || monitorType == null) {
            if (latest != null && latest.getConfirmedAt() == null && !checkFailed) transitions.confirm(latest.getId(), now);
            return false;
        }
        MonitorStatusTransitionEntity row = new MonitorStatusTransitionEntity();
        row.setMonitorType(monitorType);
        row.setMonitorId(monitorId);
        row.setObjectKey(objectKey);
        row.setBusinessLineCode(truncate(businessLineCode, 32));
        row.setEnvironmentCode(truncate(environmentCode == null ? "" : environmentCode, 64));
        row.setFromStatus(previous);
        row.setToStatus(toStatus);
        row.setMessage(truncate(message, 1000));
        row.setOccurredAt(now);
        row.setCreatedAt(now);
        transitions.insert(row);
        return true;
    }

    private static String truncate(String value, int max) {
        if (value == null) return null;
        return value.length() <= max ? value : value.substring(0, max);
    }
}
