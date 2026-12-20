package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.model.ops.signal.SignalBatchEntity;
import cn.aslight.workhub.model.ops.signal.SignalBatchItemEntity;
import cn.aslight.workhub.model.ops.signal.SignalIncidentEntity;
import cn.aslight.workhub.model.ops.signal.SignalModels;
import cn.aslight.workhub.model.ops.signal.SignalRowEntity;
import cn.aslight.workhub.service.ops.patrol.PatrolTaskService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * v1.11 的迁移（T-27）：物理删除存量的慢 SQL 事件及其关联数据——指纹字典条目、批次里指向它们的明细、只核实过慢 SQL 的批次及其巡检任务，
 * 并清掉慢 SQL 原始行上的归并结果。错误日志的事件与原始行、核实过错误日志事件的批次及其任务与明细、定时巡检的任务都不动；
 * 重复执行不再改变任何数据。
 */
class SignalSlowSqlCleanupMigrationTest extends PatrolSignalTestBase {

    private static SignalModels.SignalSourceRequest slowSqlSource(boolean enabled) {
        return new SignalModels.SignalSourceRequest("慢 SQL", "LOG", "SCHEDULED", 60, enabled, null);
    }

    private SignalBatchEntity reportedBatch(String line, SignalIncidentEntity... incidents) {
        SignalBatchEntity batch = new SignalBatchEntity();
        batch.setBusinessLineCode(line);
        batch.setEnvironmentCode(ENV);
        batch.setAgentId("agent-1");
        batch.setSourceRef("SIGNAL:" + line + ":" + ENV + ":1:1");
        batch.setIncidentCount(incidents.length);
        batch.setStatus(SignalSupport.BATCH_REPORTED);
        batch.setHasHardSignal(false);
        batch.setCreatedAt(nowUtc());
        batch.setUpdatedAt(nowUtc());
        batchMapper.insert(batch);
        int position = 0;
        for (SignalIncidentEntity incident : incidents) {
            SignalBatchItemEntity item = new SignalBatchItemEntity();
            item.setBatchId(batch.getId());
            item.setIncidentId(incident.getId());
            item.setPosition(++position);
            batchMapper.insertItem(item);
        }
        // 批次对应的巡检任务记录，与分发时建的一样
        patrolTasks.create(PatrolTaskService.SIGNAL, line, ENV, "agent-1", batch.getId(), null, null, null, nowUtc().plusMinutes(30));
        return batch;
    }

    private long dictionaryEntries(String fingerprint) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM ops_signal_fingerprint WHERE fingerprint = ?", Long.class, fingerprint);
    }

    private void applyCleanup() throws Exception {
        for (String sql : slowSqlIncidentCleanupStatements()) jdbc.execute(sql);
    }

    @BeforeEach
    void baseline() {
        // 第一次运行以当前最大 ID 为水位，历史行不回填；先让它跑过一次，之后写的行才会被归并
        signal(LINE, SERVICE, "log", "历史行", null, null);
        assertEquals(0, merge.ingest().rows());
    }

    @Test
    void cleanupDeletesSlowSqlIncidentsWithTheirDictionaryEntriesAndBatchItemsOnly() throws Exception {
        // v1.9 之前的形状：慢 SQL 来源开着，两条业务线的慢 SQL 行都被归并成事件，行上回填了指纹与事件，事件的来源仍记 ELK
        enableLine(LINE, ENV, "agent-1", false);
        enableLine(OTHER_LINE, ENV, "agent-1", false);
        sources.update("ELK_SLOW_SQL", slowSqlSource(true), "ops");
        long slow = slowSql(LINE, SERVICE, "slow sql 1200 millis. select * from t where a = ?");
        long slowOnOtherLine = slowSql(OTHER_LINE, SERVICE, "slow sql 900 millis. select * from t where b = ?");
        long error = signal(LINE, SERVICE, "cn.demo.PayService", "订单 123 扣款失败", STACK, null);
        merge.ingest();
        // v1.9 之后的形状：来源停用，新入库的慢 SQL 不归并；另有一行慢 SQL 挂在错误日志的事件上（混了类别的事件）
        sources.update("ELK_SLOW_SQL", slowSqlSource(false), "ops");
        long skipped = slowSql(LINE, SERVICE + "-web", "slow sql 800 millis. select * from t where c = ?");
        long mixed = slowSql(LINE, SERVICE + "-api", "slow sql 700 millis. select * from t where d = ?");
        merge.ingest();
        SignalIncidentEntity slowIncident = incidentMapper.findById(rowMapper.findById(slow).getIncidentId());
        SignalIncidentEntity slowIncidentOnOtherLine = incidentMapper.findById(rowMapper.findById(slowOnOtherLine).getIncidentId());
        SignalIncidentEntity errorIncident = incidentMapper.findById(rowMapper.findById(error).getIncidentId());
        String slowFingerprint = rowMapper.findById(slow).getFingerprint();
        String errorFingerprint = rowMapper.findById(error).getFingerprint();
        jdbc.update("UPDATE ops_system_alert_event SET incident_id = ?, fingerprint = ? WHERE id = ?", errorIncident.getId(), errorFingerprint, mixed);
        // 一个批次同时核实过慢 SQL 事件与错误日志的事件，另一个批次只核实过慢 SQL 事件；另有一条定时巡检的任务，与批次无关
        SignalBatchEntity mixedBatch = reportedBatch(LINE, slowIncident, errorIncident);
        SignalBatchEntity slowOnlyBatch = reportedBatch(OTHER_LINE, slowIncidentOnOtherLine);
        patrolTasks.create(PatrolTaskService.SCHEDULE, LINE, ENV, "agent-1", null, null, nowUtc().minusHours(1), nowUtc(), nowUtc());
        assertEquals("ELK", slowIncident.getSourceCode(), "前提：事件记的是行上的物理来源，不能按来源删");
        assertEquals(3, count("ops_signal_incident"));
        assertEquals(3, count("ops_signal_fingerprint"));
        assertEquals(2, count("ops_signal_batch"));
        assertEquals(3, count("ops_signal_batch_item"));
        assertEquals(3, count("ops_patrol_task"));

        applyCleanup();

        // 事件
        assertNull(incidentMapper.findById(slowIncident.getId()), "本线的慢 SQL 事件删除");
        assertNull(incidentMapper.findById(slowIncidentOnOtherLine.getId()), "其他业务线的慢 SQL 事件删除");
        assertNotNull(incidentMapper.findById(errorIncident.getId()), "错误日志的事件不动");
        assertEquals(1, count("ops_signal_incident"));
        // 指纹字典
        assertEquals(0, dictionaryEntries(slowFingerprint), "慢 SQL 事件的字典条目删除");
        assertEquals(1, dictionaryEntries(errorFingerprint), "错误日志的字典条目不动");
        assertEquals(1, count("ops_signal_fingerprint"));
        // 批次、明细与巡检任务
        assertNotNull(batchMapper.findById(mixedBatch.getId()), "核实过错误日志事件的批次不动");
        assertEquals(1, batchMapper.findById(mixedBatch.getId()).getIncidentCount(), "事件数按剩余明细重算");
        assertNotNull(taskMapper.findByBatchId(mixedBatch.getId()), "它的巡检任务不动");
        assertNull(batchMapper.findById(slowOnlyBatch.getId()), "只核实过慢 SQL 的批次删除");
        assertNull(taskMapper.findByBatchId(slowOnlyBatch.getId()), "它的巡检任务删除");
        assertEquals(1, count("ops_signal_batch"));
        assertEquals(1, count("ops_signal_batch_item"), "指向慢 SQL 事件的明细删除");
        assertEquals(errorIncident.getId(), batchMapper.listItems(mixedBatch.getId()).getFirst().getIncidentId());
        assertEquals(2, count("ops_patrol_task"), "定时巡检的任务不动");
        assertEquals(1, count("ops_patrol_task WHERE trigger_type = 'SCHEDULE'"));
        // 原始行
        SignalRowEntity slowRow = rowMapper.findById(slow);
        assertNotNull(slowRow, "原始的慢 SQL 行不删，留在系统预警");
        assertNull(slowRow.getIncidentId(), "行上挂的事件清掉");
                assertEquals(slowFingerprint, slowRow.getFingerprint(), "指纹留着：V20261221_010000 的迁移靠它认出慢 SQL 的工单");
        SignalRowEntity otherLineRow = rowMapper.findById(slowOnOtherLine);
        assertNotNull(otherLineRow, "其他业务线的慢 SQL 行也不删");
        assertNull(otherLineRow.getIncidentId(), "行上挂的事件清掉");
        assertNotNull(otherLineRow.getFingerprint(), "指纹同样留着");
        SignalRowEntity skippedRow = rowMapper.findById(skipped);
        assertNull(skippedRow.getIncidentId(), "v1.9 之后新采集的慢 SQL 行原样不动");
        assertEquals(errorIncident.getId(), rowMapper.findById(mixed).getIncidentId(), "事件还在时，挂在它名下的慢 SQL 行不动");
        SignalRowEntity errorRow = rowMapper.findById(error);
        assertEquals(errorIncident.getId(), errorRow.getIncidentId(), "错误日志的行原样不动");
        assertEquals(errorFingerprint, errorRow.getFingerprint());
    }

    @Test
    void cleanupCanBeAppliedAgainWithoutChangingAnything() throws Exception {
        enableLine(LINE, ENV, "agent-1", false);
        sources.update("ELK_SLOW_SQL", slowSqlSource(true), "ops");
        long slow = slowSql(LINE, SERVICE, "slow sql 1200 millis. select * from t where a = ?");
        long error = signal(LINE, SERVICE, "cn.demo.PayService", "订单 123 扣款失败", STACK, null);
        merge.ingest();
        SignalIncidentEntity slowIncident = incidentMapper.findById(rowMapper.findById(slow).getIncidentId());
        SignalIncidentEntity errorIncident = incidentMapper.findById(rowMapper.findById(error).getIncidentId());
        reportedBatch(LINE, slowIncident, errorIncident);
        applyCleanup();

        applyCleanup();

        assertNull(incidentMapper.findById(slowIncident.getId()));
        assertNotNull(incidentMapper.findById(errorIncident.getId()));
        assertNull(rowMapper.findById(slow).getIncidentId());
        assertEquals(errorIncident.getId(), rowMapper.findById(error).getIncidentId());
        assertEquals(1, count("ops_signal_incident"));
        assertEquals(1, count("ops_signal_fingerprint"));
        assertEquals(1, count("ops_signal_batch"));
        assertEquals(1, count("ops_signal_batch_item"));
        assertEquals(1, count("ops_patrol_task"));
    }

    @Test
    void cleanupChangesNothingWhenNoSlowSqlWasEverMerged() throws Exception {
        enableLine(LINE, ENV, "agent-1", false);
        long error = signal(LINE, SERVICE, "cn.demo.PayService", "订单 123 扣款失败", STACK, null);
        long slow = slowSql(LINE, SERVICE, "slow sql 1200 millis. select * from t where a = ?");
        merge.ingest();
        SignalIncidentEntity errorIncident = incidentMapper.findById(rowMapper.findById(error).getIncidentId());
        reportedBatch(LINE, errorIncident);
        String errorFingerprint = rowMapper.findById(error).getFingerprint();

        applyCleanup();

        assertEquals(1, count("ops_signal_incident"));
        assertNotNull(incidentMapper.findById(errorIncident.getId()));
        assertEquals(errorIncident.getId(), rowMapper.findById(error).getIncidentId());
        assertEquals(errorFingerprint, rowMapper.findById(error).getFingerprint());
        assertNull(rowMapper.findById(slow).getIncidentId());
        assertEquals(1, count("ops_signal_fingerprint"));
        assertEquals(1, count("ops_signal_batch"));
        assertEquals(1, count("ops_signal_batch_item"));
        assertEquals(1, count("ops_patrol_task"));
    }
}
