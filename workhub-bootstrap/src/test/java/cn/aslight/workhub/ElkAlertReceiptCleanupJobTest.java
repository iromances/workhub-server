package cn.aslight.workhub;

import cn.aslight.workhub.job.ElkAlertReceiptCleanupJob;
import cn.aslight.workhub.service.ops.SystemAlertReceiptCleanupService;
import cn.aslight.workhub.service.system.WorkhubJob;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.support.CronExpression;

import java.time.LocalDateTime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ElkAlertReceiptCleanupJobTest {
    @Test
    void dailyRunAndManualPreviewAreDistinctAndUnknownModesAreRejected() {
        var service = mock(SystemAlertReceiptCleanupService.class);
        var job = new ElkAlertReceiptCleanupJob(service);
        assertEquals("OPS_ELK_ALERT_RECEIPT_CLEANUP", job.code());
        assertTrue(job.defaultEnabled());
        assertTrue(job.requiresDedicatedScheduler());
        assertEquals(WorkhubJob.ScheduleType.CRON, job.scheduleType());
        var cron = CronExpression.parse(job.defaultScheduleValue());
        var first = cron.next(LocalDateTime.of(2026, 12, 27, 12, 0));
        assertEquals(first.plusDays(1), cron.next(first));
        assertThrows(IllegalArgumentException.class, () -> job.run("preveiw"));
        verifyNoInteractions(service);
        job.run("manifest");
        verify(service).migrationManifest();
        job.run("extend");
        verify(service).extend();
        job.run("preview");
        verify(service).cleanup(true);
        job.run(null);
        verify(service).cleanup(false);
        verifyNoMoreInteractions(service);
    }
}
