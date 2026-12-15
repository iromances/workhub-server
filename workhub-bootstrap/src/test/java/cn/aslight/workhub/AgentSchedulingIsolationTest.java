package cn.aslight.workhub;

import cn.aslight.workhub.dao.system.SysJobMapper;
import cn.aslight.workhub.job.AgentExecutionJob;
import cn.aslight.workhub.model.system.SysJobConfigEntity;
import cn.aslight.workhub.service.agent.AgentExecutionCoordinator;
import cn.aslight.workhub.service.system.DynamicJobScheduler;
import cn.aslight.workhub.service.system.WorkhubJob;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

class AgentSchedulingIsolationTest {
    @Test
    void configChangesOutsideSchedulerLifetimeDoNotScheduleDispatch() {
        var mapper = mock(SysJobMapper.class);
        var dispatch = new AgentExecutionJob(mock(AgentExecutionCoordinator.class));
        var scheduler = new DynamicJobScheduler(mapper, List.of(dispatch));
        try {
            scheduler.reschedule(dispatch.code());
            verifyNoInteractions(mapper);
        } finally {
            scheduler.shutdown();
        }
        scheduler.reschedule(dispatch.code());
        scheduler.start();
        verifyNoInteractions(mapper);
    }

    @Test
    void dispatchCanBeEnabledWhileAllSharedThreadsAreBlocked() throws Exception {
        var mapper = mock(SysJobMapper.class);
        var coordinator = mock(AgentExecutionCoordinator.class);
        var dispatch = new AgentExecutionJob(coordinator);
        var config = new SysJobConfigEntity();
        config.setEnabled(false);
        config.setScheduleType(dispatch.scheduleType().name());
        config.setScheduleValue(dispatch.defaultScheduleValue());
        when(mapper.findConfigByCode(dispatch.code())).thenReturn(config);

        var occupied = new CountDownLatch(4);
        var release = new CountDownLatch(1);
        var resumed = new CountDownLatch(4);
        var jobs = new ArrayList<WorkhubJob>();
        for (int i = 0; i < 4; i++) {
            var monitor = mock(WorkhubJob.class);
            when(monitor.code()).thenReturn("MONITOR_" + i);
            when(monitor.scheduleType()).thenReturn(WorkhubJob.ScheduleType.FIXED_DELAY);
            when(monitor.defaultScheduleValue()).thenReturn("5000");
            when(monitor.defaultEnabled()).thenReturn(true);
            doAnswer(invocation -> {
                occupied.countDown();
                release.await(15, TimeUnit.SECONDS);
                resumed.countDown();
                return null;
            }).when(monitor).run(null);
            jobs.add(monitor);
        }
        jobs.add(dispatch);
        var scheduler = new DynamicJobScheduler(mapper, jobs);
        try {
            scheduler.start();
            assertTrue(occupied.await(5, TimeUnit.SECONDS));
            verifyNoInteractions(coordinator);
            config.setEnabled(true);
            scheduler.reschedule(dispatch.code());
            verify(coordinator, timeout(3000)).tick();
            release.countDown();
            assertTrue(resumed.await(5, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            scheduler.shutdown();
        }
    }
}
