package cn.aslight.workhub.job;

import cn.aslight.workhub.service.ops.SystemAlertReceiptCleanupService;
import cn.aslight.workhub.service.system.WorkhubJob;
import org.springframework.stereotype.Component;

@Component
public class ElkAlertReceiptCleanupJob implements WorkhubJob {
    private final SystemAlertReceiptCleanupService cleanup;

    public ElkAlertReceiptCleanupJob(SystemAlertReceiptCleanupService cleanup) {
        this.cleanup = cleanup;
    }

    @Override
    public String code() {
        return "OPS_ELK_ALERT_RECEIPT_CLEANUP";
    }

    @Override
    public String name() {
        return "系统预警回执分区维护";
    }

    @Override
    public ScheduleType scheduleType() {
        return ScheduleType.CRON;
    }

    @Override
    public String defaultScheduleValue() {
        return "30 17 3 * * *";
    }

    @Override
    public boolean requiresDedicatedScheduler() {
        return true;
    }

    @Override
    public String paramDescription() {
        return "留空补齐下个自然月的日分区并回收超过7天的安全分区。preview 仅预览，extend 仅补分区，manifest 只读输出迁移保护清单。";
    }

    @Override
    public void run(String params) {
        String mode = params == null ? "" : params.trim();
        if ("manifest".equalsIgnoreCase(mode)) {
            cleanup.migrationManifest();
        } else if ("extend".equalsIgnoreCase(mode)) {
            cleanup.extend();
        } else if (mode.isEmpty() || "preview".equalsIgnoreCase(mode)) {
            cleanup.cleanup(!mode.isEmpty());
        } else {
            throw new IllegalArgumentException("只允许留空、preview、extend 或 manifest");
        }
    }
}
