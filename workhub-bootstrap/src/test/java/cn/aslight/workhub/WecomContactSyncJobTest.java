package cn.aslight.workhub;

import cn.aslight.workhub.dao.system.SysJobMapper;
import cn.aslight.workhub.job.WecomContactSyncJob;
import cn.aslight.workhub.service.system.DynamicJobScheduler;
import cn.aslight.workhub.service.system.WorkhubJob;
import cn.aslight.workhub.service.system.WecomContactSyncService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/** REQ-1c3cc2f0：企微通讯录同步任务的登记信息与委派。 */
class WecomContactSyncJobTest {
    private final WecomContactSyncService syncService = mock(WecomContactSyncService.class);
    private final WecomContactSyncJob job = new WecomContactSyncJob(syncService);

    @Test
    void registersWithDefaultScheduleAcceptedByTheScheduler() {
        assertEquals("WECOM_CONTACT_SYNC", job.code());
        assertEquals("企微通讯录同步", job.name());
        assertEquals(WorkhubJob.ScheduleType.FIXED_DELAY, job.scheduleType());
        assertEquals("600000", job.defaultScheduleValue());
        assertNotNull(job.paramDescription());
        assertFalse(job.requiresDedicatedScheduler());

        var scheduler = new DynamicJobScheduler(mock(SysJobMapper.class), List.of(job));
        scheduler.shutdown();
    }

    @Test
    void runDelegatesToTheScheduledEntry() throws Exception {
        job.run(null);

        verify(syncService).runScheduled();
    }
}
