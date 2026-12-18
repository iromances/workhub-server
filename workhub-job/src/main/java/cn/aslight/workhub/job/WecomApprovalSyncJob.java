package cn.aslight.workhub.job;

import cn.aslight.workhub.service.intake.WecomApprovalSyncService;
import cn.aslight.workhub.service.system.WorkhubJob;
import org.springframework.stereotype.Component;

/**
 * REQ-1a5980f6：企微审批单同步。把启用模板下的审批单及审批人定时同步进本地表，供需求收录的企微审批选择器查询。
 * 企微审批收录未启用时任务空跑。
 */
@Component
public class WecomApprovalSyncJob implements WorkhubJob {
    private final WecomApprovalSyncService syncService;

    public WecomApprovalSyncJob(WecomApprovalSyncService syncService) {
        this.syncService = syncService;
    }

    @Override
    public String code() {
        return "WECOM_APPROVAL_SYNC";
    }

    @Override
    public String name() {
        return "企微审批单同步";
    }

    @Override
    public ScheduleType scheduleType() {
        return ScheduleType.FIXED_DELAY;
    }

    @Override
    public String defaultScheduleValue() {
        return "120000";
    }

    /** 补读存量单据的正文与附件时一轮可能持续较长时间（REQ-47e72fa4 v1.3），用独立调度线程，不占公共线程池。 */
    @Override
    public boolean requiresDedicatedScheduler() {
        return true;
    }

    @Override
    public String paramDescription() {
        return "无参数；手动触发即同步一轮（含历史回溯，幂等）";
    }

    @Override
    public void run(String params) {
        syncService.runScheduled();
    }
}
