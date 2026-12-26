package cn.aslight.workhub.service.ops.signal;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REQ-c7c6b289 的来源迁移，在 H2 上真实执行：登记任务失败的日志类来源并默认启用，停用整库状态来源 XXL_JOB，
 * 其余来源不动，重复执行结果不变。脚本结构另由 workhub-bootstrap 的解析测试覆盖。
 */
class XxlJobTaskSignalSourceMigrationTest extends PatrolSignalTestBase {

    @Test
    void registersTheTaskSourceEnabledAndStopsTheWholeDatabaseStateSource() throws Exception {
        assertTrue(sourceMapper.find("XXL_JOB").getEnabled(), "迁移前整库状态来源是启用的");

        applyXxlJobTaskSourceMigration();

        var task = sourceMapper.find("XXL_JOB_TASK");
        assertEquals("xxljob 任务失败", task.getSourceName());
        assertEquals("LOG", task.getSignalType());
        assertEquals("SCHEDULED", task.getCollectMode());
        assertEquals(60, task.getDefaultIntervalSeconds());
        assertTrue(task.getEnabled());
        assertEquals("XXL_JOB_TASK", sources.requireWritable("XXL_JOB_TASK", SignalSourceService.LOG).getSourceCode());
        assertFalse(sourceMapper.find("XXL_JOB").getEnabled(), "整库状态来源停用");
        assertTrue(sourceMapper.find("ELK").getEnabled(), "ELK 不变");
        assertFalse(sourceMapper.find("ELK_SLOW_SQL").getEnabled(), "慢 SQL 仍是停用");
        assertFalse(sourceMapper.find("MQ").getEnabled(), "只登记未接入的来源不变");
        assertFalse(sources.enabledStateCodes().contains("XXL_JOB"), "归并任务从此跳过整库状态的翻转流水");
        assertTrue(sources.enabledLogCodes().contains("XXL_JOB_TASK"));
    }

    @Test
    void repeatedRunsAndCustomSourcesAreLeftAlone() throws Exception {
        jdbc.update("INSERT INTO ops_signal_source(source_code, source_name, signal_type, collect_mode, enabled, created_at, updated_at) "
                + "VALUES ('CUSTOM_APP', '自定义应用', 'LOG', 'SCHEDULED', 1, NOW(), NOW())");
        applyXxlJobTaskSourceMigration();
        var before = sourceMapper.find("XXL_JOB_TASK");

        applyXxlJobTaskSourceMigration();
        applyXxlJobTaskSourceMigration();

        var after = sourceMapper.find("XXL_JOB_TASK");
        assertEquals(before.getCreatedAt(), after.getCreatedAt(), "来源行不重复插入");
        assertEquals(before.getUpdatedAt(), after.getUpdatedAt(), "也不被改写");
        assertEquals(before.getEnabled(), after.getEnabled());
        assertTrue(sourceMapper.find("CUSTOM_APP").getEnabled());
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM ops_signal_source WHERE source_code = 'XXL_JOB_TASK'", Long.class));
    }
}
