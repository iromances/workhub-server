package cn.aslight.workhub.job;

import cn.aslight.workhub.service.ops.signal.XxlJobTaskSignalCollector;
import cn.aslight.workhub.service.system.WorkhubJob;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * xxl-job 任务失败采集（REQ-c7c6b289）：按日志 ID 增量读各 xxl-job 库的新失败，经统一信号入口写成日志类信号，
 * 归并任务再按「系统 × 任务 × 异常」归成事件。默认每 60 秒一次，调度值以 sys_job_config 为准。
 * 信号源 XXL_JOB_TASK 停用时不采集、水位不前进。卡死与静默任务在「XXL-JOB失败巡检」里采集，不在这里。
 */
@Component
public class XxlJobTaskSignalCollectJob implements WorkhubJob {
    private static final Logger log = LoggerFactory.getLogger(XxlJobTaskSignalCollectJob.class);

    private final XxlJobTaskSignalCollector collector;

    public XxlJobTaskSignalCollectJob(XxlJobTaskSignalCollector collector) {
        this.collector = collector;
    }

    @Override
    public String code() {
        return "OPS_XXL_JOB_SIGNAL_COLLECT";
    }

    @Override
    public String name() {
        return "XXL-JOB任务失败采集";
    }

    @Override
    public ScheduleType scheduleType() {
        return ScheduleType.FIXED_DELAY;
    }

    @Override
    public String defaultScheduleValue() {
        return "60000";
    }

    @Override
    public String paramDescription() {
        return "无参数；间隔是新失败的采集周期（毫秒）。信号源 XXL_JOB_TASK 停用时不采集、水位不前进";
    }

    @Override
    public void run(String params) {
        XxlJobTaskSignalCollector.Scan scan = collector.collect();
        log.debug("XXL-JOB task signal job finished: monitors={}, rows={}, written={}, duplicates={}, rejected={}", scan.monitors(),
                scan.rows(), scan.written(), scan.duplicates(), scan.rejected());
    }
}
