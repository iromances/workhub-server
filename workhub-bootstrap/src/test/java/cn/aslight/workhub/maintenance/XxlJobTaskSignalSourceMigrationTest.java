package cn.aslight.workhub.maintenance;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REQ-c7c6b289：登记任务失败的日志类来源 XXL_JOB_TASK（默认启用），并停用整库状态来源 XXL_JOB。
 * 两条带条件的定值写入，不改表结构。在 H2 上的实际执行与重复执行由服务层的测试覆盖
 * （XxlJobTaskSignalSourceMigrationTest），这里只验证 Flyway 的 MySQL 解析器能解析、结构与约定一致。
 */
class XxlJobTaskSignalSourceMigrationTest {
    private static final String MIGRATION = "/db/schema/mysql/V20261226_180000__patrol_xxl_job_task_signal_source.sql";

    @Test
    void insertsTheTaskSourceOnlyWhenMissingAndDisablesTheStateSource() throws Exception {
        List<String> statements = MigrationScripts.statements(MIGRATION);
        assertEquals(2, statements.size(), statements.toString());

        String insert = statements.getFirst().replaceAll("--[^\\n]*", "").replaceAll("\\s+", " ").strip();
        assertTrue(insert.startsWith("INSERT INTO ops_signal_source (source_code, source_name, signal_type, collect_mode, "
                + "default_interval_seconds, enabled, description, created_at, updated_at)"), insert);
        assertTrue(insert.contains("SELECT 'XXL_JOB_TASK' AS source_code, 'xxljob 任务失败' AS source_name, 'LOG' AS signal_type, "
                + "'SCHEDULED' AS collect_mode, 60 AS default_interval_seconds, 1 AS enabled,"), insert);
        assertTrue(insert.endsWith("WHERE NOT EXISTS ( SELECT 1 FROM ops_signal_source existing WHERE existing.source_code = s.source_code )"),
                insert);

        String update = MigrationScripts.normalized(statements.get(1)).strip();
        assertEquals("UPDATE OPS_SIGNAL_SOURCE SET ENABLED = 0, UPDATED_AT = NOW() WHERE SOURCE_CODE = 'XXL_JOB' AND ENABLED = 1", update,
                "只停用仍然启用的整库状态来源");

        for (String forbidden : List.of("DROP ", "MODIFY ", "CHANGE ", "RENAME ", "DELETE FROM", "TRUNCATE", "CREATE ", "ALTER ")) {
            assertFalse(MigrationScripts.normalized(statements.getFirst()).contains(forbidden), "只登记一行：" + forbidden);
        }
    }
}
