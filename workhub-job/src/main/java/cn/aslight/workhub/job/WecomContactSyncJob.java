package cn.aslight.workhub.job;

import cn.aslight.workhub.service.system.WecomContactSyncService;
import cn.aslight.workhub.service.system.WorkhubJob;
import org.springframework.stereotype.Component;

/**
 * REQ-1c3cc2f0：企微通讯录同步。定时把应用可见范围内的部门和在职成员同步到本地镜像，给未建号的成员自动建号，
 * 给离开的成员停用账号。未配置企微凭据时空跑。通讯录从没同步过时本任务不执行并报出提示：首次同步会成批建号，
 * 必须由管理员在账号管理里预览后确认。
 */
@Component
public class WecomContactSyncJob implements WorkhubJob {
    private final WecomContactSyncService syncService;

    public WecomContactSyncJob(WecomContactSyncService syncService) {
        this.syncService = syncService;
    }

    @Override
    public String code() {
        return "WECOM_CONTACT_SYNC";
    }

    @Override
    public String name() {
        return "企微通讯录同步";
    }

    @Override
    public ScheduleType scheduleType() {
        return ScheduleType.FIXED_DELAY;
    }

    @Override
    public String defaultScheduleValue() {
        return "600000";
    }

    @Override
    public String paramDescription() {
        return "无参数；同步一轮（幂等）。首次同步须在账号管理的「同步企微通讯录」里预览并确认，此前本任务不执行";
    }

    @Override
    public void run(String params) {
        syncService.runScheduled();
    }
}
