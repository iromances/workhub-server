package cn.aslight.workhub.job;

import cn.aslight.workhub.service.ops.signal.SignalMonitorRunner;
import cn.aslight.workhub.service.system.WorkhubJob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * 信号归并与事件分发（REQ-8537152e）：平台持续监控各业务线的错误日志与监测状态翻转，把信号归并成事件、分流、
 * 攒成批次推给值班会话。默认每 30 秒一次（监控间隔）；业务开关 workhub.patrol.signal.enabled 保留在 run 内部，
 * 调度启停以 sys_job_config 为准。
 */
@Component
public class SignalMergeJob implements WorkhubJob {
    private static final Logger log = LoggerFactory.getLogger(SignalMergeJob.class);

    private final SignalMonitorRunner runner;

    public SignalMergeJob(SignalMonitorRunner runner) {
        this.runner = runner;
    }

    @Override
    public String code() {
        return "OPS_SIGNAL_MERGE";
    }

    @Override
    public String name() {
        return "信号归并与事件分发";
    }

    @Override
    public ScheduleType scheduleType() {
        return ScheduleType.FIXED_DELAY;
    }

    @Override
    public String defaultScheduleValue() {
        return "30000";
    }

    @Override
    public String paramDescription() {
        return "无参数；间隔即平台监控的周期（毫秒），实际处理受 workhub.patrol.signal.enabled 业务开关控制";
    }

    @Override
    public void run(String params) {
        String summary = runner.runOnce();
        if (!"disabled".equals(summary)) {
            log.debug("Signal merge job finished: {}", summary);
        }
    }
}
