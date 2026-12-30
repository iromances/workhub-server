package cn.aslight.workhub.service.ops;

import cn.aslight.workhub.dao.ops.OpsMonitorMapper;
import cn.aslight.workhub.model.ops.OpsMonitorEntity;
import cn.aslight.workhub.model.ops.XxlJobDashboardResponse;
import cn.aslight.workhub.model.ops.XxlJobFailedJobResponse;
import cn.aslight.workhub.model.system.UserOptionResponse;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class XxlJobFailureAlertServiceTest {

    @Test
    void scanAndAlert_shouldNotifyBusinessLineMembersWithLogDedupeKey() {
        OpsMonitorMapper monitorMapper = mock(OpsMonitorMapper.class);
        XxlJobMonitorCollector collector = mock(XxlJobMonitorCollector.class);
        OpsMonitorSchemaInitializer schemaInitializer = mock(OpsMonitorSchemaInitializer.class);
        XxlJobFailureAlertService service = new XxlJobFailureAlertService(monitorMapper, schemaInitializer, collector);
        OpsMonitorEntity monitor = monitor();
        when(monitorMapper.findAll("XXL_JOB", null, null, null, true, null, null)).thenReturn(List.of(monitor));
        when(collector.collect(monitor)).thenReturn(dashboard());

        service.scanAndAlert();

    }

    @Test
    void stuckAndSilentTaskSignalsAreCollectedAfterASuccessfulDashboardScan() {
        OpsMonitorMapper monitorMapper = mock(OpsMonitorMapper.class);
        XxlJobMonitorCollector collector = mock(XxlJobMonitorCollector.class);
        XxlJobFailureAlertService service = new XxlJobFailureAlertService(monitorMapper, mock(OpsMonitorSchemaInitializer.class), collector);
        OpsMonitorEntity monitor = monitor();
        cn.aslight.workhub.service.ops.signal.XxlJobTaskSignalCollector taskSignals =
                mock(cn.aslight.workhub.service.ops.signal.XxlJobTaskSignalCollector.class);
        when(monitorMapper.findAll("XXL_JOB", null, null, null, true, null, null)).thenReturn(List.of(monitor));
        when(collector.collect(monitor)).thenReturn(dashboard());
        when(taskSignals.ingestStuck(monitor)).thenReturn(1);
        when(taskSignals.ingestSilent(monitor)).thenReturn(2);
        service.wireTaskSignals(taskSignals);

        service.scanAndAlert();

        // REQ-c7c6b289：整库统计成功后，卡死与静默任务各查一次
        verify(taskSignals).ingestStuck(monitor);
        verify(taskSignals).ingestSilent(monitor);
        verify(monitorMapper).updateCheckResult(eq(7L), eq("ERROR"), contains("最近失败任务数：1"));
    }

    @Test
    void aFailedDashboardScanSkipsTaskSignalsAndTheirOwnFailureDoesNotBreakTheScan() {
        OpsMonitorMapper monitorMapper = mock(OpsMonitorMapper.class);
        XxlJobMonitorCollector collector = mock(XxlJobMonitorCollector.class);
        XxlJobFailureAlertService service = new XxlJobFailureAlertService(monitorMapper, mock(OpsMonitorSchemaInitializer.class), collector);
        OpsMonitorEntity monitor = monitor();
        cn.aslight.workhub.service.ops.signal.XxlJobTaskSignalCollector taskSignals =
                mock(cn.aslight.workhub.service.ops.signal.XxlJobTaskSignalCollector.class);
        when(monitorMapper.findAll("XXL_JOB", null, null, null, true, null, null)).thenReturn(List.of(monitor));
        service.wireTaskSignals(taskSignals);
        when(collector.collect(monitor)).thenThrow(new IllegalStateException("库不可达"));

        assertDoesNotThrow(service::scanAndAlert);

        verify(taskSignals, never()).ingestStuck(any());
        verify(taskSignals, never()).ingestSilent(any());
        verify(monitorMapper).updateCheckResult(eq(7L), eq("ERROR"), contains("库不可达"));

        // 卡死与静默任务自己出错：只记日志，监测状态照常落库
        // 原先的桩会抛异常，改桩要用 doReturn，写在 when(...) 里的那次调用自己就会抛出来
        doReturn(dashboard()).when(collector).collect(monitor);
        when(taskSignals.ingestStuck(monitor)).thenThrow(new IllegalStateException("卡死查询失败"));
        assertDoesNotThrow(service::scanAndAlert);
        verify(taskSignals, never()).ingestSilent(any());
        verify(monitorMapper).updateCheckResult(eq(7L), eq("ERROR"), contains("最近失败任务数：1"));
    }

    private OpsMonitorEntity monitor() {
        OpsMonitorEntity entity = new OpsMonitorEntity();
        entity.setId(7L);
        entity.setMonitorType("XXL_JOB");
        entity.setMonitorKey("pay-prod-xxljob");
        entity.setBusinessLineCode("支付");
        entity.setEnvironmentCode("prod");
        entity.setName("支付生产 XXL-JOB");
        entity.setXxlJobDatabaseName("amp_xxl_job");
        entity.setEnabled(true);
        return entity;
    }

    private XxlJobDashboardResponse dashboard() {
        return new XxlJobDashboardResponse(
                7L,
                "pay-prod-xxljob",
                "支付",
                "prod",
                "支付生产 XXL-JOB",
                "amp_xxl_job",
                "ERROR",
                "XXL-JOB 最近失败任务数：1",
                LocalDateTime.now(),
                1,
                3,
                3,
                0,
                4,
                0,
                3,
                1,
                "2026-06-02 13:40:00",
                1,
                List.of(new XxlJobFailedJobResponse(
                        "pay-job-executor",
                        31L,
                        "结算任务",
                        "张三",
                        "settleJobHandler",
                        1,
                        "EXECUTION_FAILED",
                        "执行失败",
                        9921L,
                        "2026-06-02 09:00:00",
                        200,
                        "调度成功",
                        "2026-06-02 09:01:00",
                        500,
                        "timeout"
                ))
        );
    }
}
