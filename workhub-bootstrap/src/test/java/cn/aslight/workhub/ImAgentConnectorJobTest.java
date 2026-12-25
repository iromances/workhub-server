package cn.aslight.workhub;

import cn.aslight.workhub.dao.system.SysJobMapper;
import cn.aslight.workhub.job.ImAgentConnectorJob;
import cn.aslight.workhub.service.im.ImTaskService;
import cn.aslight.workhub.service.system.DynamicJobScheduler;
import cn.aslight.workhub.service.system.WorkhubJob;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** REQ-f28567e3 T-08：连接器任务的登记信息与委派。开关（agent.integration.enabled）在服务里判断，见 ImTaskServiceTest。 */
class ImAgentConnectorJobTest {
    private final ImTaskService taskService = mock(ImTaskService.class);
    private final ImAgentConnectorJob job = new ImAgentConnectorJob(taskService);

    @Test
    void registersAsAOneSecondFixedDelayJobOnItsOwnSchedulerAndIsPickedUpByTheScheduler() {
        assertEquals("AGENT_CONNECTOR", job.code());
        assertEquals("平台 Agent 连接器", job.name());
        assertEquals(WorkhubJob.ScheduleType.FIXED_DELAY, job.scheduleType());
        assertEquals("1000", job.defaultScheduleValue(), "平台给任务的接单窗口只有 5 分钟，每秒一轮");
        assertTrue(job.defaultEnabled());
        assertNotNull(job.paramDescription());
        // 平台调不通时一轮可能等到超时，用独立调度线程，不占公共线程池
        assertTrue(job.requiresDedicatedScheduler());

        // 不需要迁移写行：调度器启动时按代码里的默认值播种 sys_job_config
        var scheduler = new DynamicJobScheduler(mock(SysJobMapper.class), List.of(job));
        try {
            assertEquals("1000", scheduler.validateScheduleValue(job.scheduleType(), job.defaultScheduleValue()));
            assertSame(job, scheduler.requireJob(job.code()));
        } finally {
            scheduler.shutdown();
        }
    }

    @Test
    void delegatesEveryRunToTheConnectorAndLetsFailuresReachTheScheduler() {
        job.run(null);
        job.run("ignored");
        verify(taskService, times(2)).tick();

        IllegalStateException failure = new IllegalStateException("数据库连不上");
        doThrow(failure).when(taskService).tick();
        assertSame(failure, assertThrows(IllegalStateException.class, () -> job.run(null)));
    }
}
