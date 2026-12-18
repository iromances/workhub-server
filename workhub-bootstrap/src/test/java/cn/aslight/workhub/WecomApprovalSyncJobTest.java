package cn.aslight.workhub;

import cn.aslight.workhub.dao.system.SysJobMapper;
import cn.aslight.workhub.job.WecomApprovalSyncJob;
import cn.aslight.workhub.service.intake.WecomApprovalSyncService;
import cn.aslight.workhub.service.system.DynamicJobScheduler;
import cn.aslight.workhub.service.system.WorkhubJob;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** REQ-1a5980f6：企微审批单同步任务的登记信息与委派。 */
class WecomApprovalSyncJobTest {
    private final WecomApprovalSyncService syncService = mock(WecomApprovalSyncService.class);
    private final WecomApprovalSyncJob job = new WecomApprovalSyncJob(syncService);

    @Test
    void registersWithDefaultScheduleAcceptedByTheScheduler() {
        assertEquals("WECOM_APPROVAL_SYNC", job.code());
        assertEquals("企微审批单同步", job.name());
        assertEquals(WorkhubJob.ScheduleType.FIXED_DELAY, job.scheduleType());
        assertEquals("120000", job.defaultScheduleValue());
        assertTrue(job.defaultEnabled());
        assertNotNull(job.paramDescription());
        // REQ-47e72fa4 v1.3：补读存量单据时一轮可能持续较长时间，用独立调度线程
        assertTrue(job.requiresDedicatedScheduler());

        var scheduler = new DynamicJobScheduler(mock(SysJobMapper.class), List.of(job));
        scheduler.shutdown();
        assertEquals("120000", scheduler.validateScheduleValue(job.scheduleType(), job.defaultScheduleValue()));
    }

    @Test
    void delegatesToTheScheduledRunAndLetsFailuresReachTheScheduler() {
        job.run(null);
        verify(syncService).runScheduled();

        IllegalStateException failure = new IllegalStateException("企微应用凭据无效，请联系管理员");
        when(syncService.runScheduled()).thenThrow(failure);
        assertSame(failure, assertThrows(IllegalStateException.class, () -> job.run("ignored")));
    }
}
