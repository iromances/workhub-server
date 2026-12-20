package cn.aslight.workhub.maintenance;

import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.core.internal.parser.ParsingContext;
import org.flywaydb.core.internal.resource.StringResource;
import org.flywaydb.database.mysql.MySQLParser;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * REQ-8537152e v1.11：物理删除存量的慢 SQL 事件及其关联数据，清掉慢 SQL 原始行上的归并结果。
 * 五条带条件的 DELETE、两条带条件的 UPDATE，不改表结构。在 H2 上的实际执行、删除范围与重复执行由服务层的测试覆盖
 * （SignalSlowSqlCleanupMigrationTest），这里只验证 Flyway 的 MySQL 解析器能解析、结构与约定一致。
 */
class PatrolSignalSlowSqlIncidentCleanupMigrationTest {
    private static final String MIGRATION = "/db/schema/mysql/V20261220_220000__patrol_signal_slow_sql_incident_cleanup.sql";
    /** 慢 SQL 事件的识别：按原始行回填的事件汇总，名下的行都是慢 SQL 的才删。 */
    private static final String SLOW_SQL_INCIDENTS = """
            SELECT slow.incident_id FROM (
              SELECT e.incident_id FROM ops_system_alert_event e WHERE e.incident_id IS NOT NULL
               GROUP BY e.incident_id HAVING SUM(CASE WHEN e.event_category = 'SLOW_SQL' THEN 1 ELSE 0 END) = COUNT(*)
            ) slow""";
    /** 只核实过慢 SQL 的批次：删掉慢 SQL 明细之后一个明细都不剩的批次。 */
    private static final String SLOW_SQL_ONLY_BATCHES = """
            SELECT b.id FROM ops_signal_batch b WHERE NOT EXISTS (SELECT 1 FROM ops_signal_batch_item i WHERE i.batch_id = b.id)""";

    private static List<String> statements() throws Exception {
        String sql;
        try (var input = PatrolSignalSlowSqlIncidentCleanupMigrationTest.class.getResourceAsStream(MIGRATION)) {
            sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        var parser = new MySQLParser(new FluentConfiguration().placeholderReplacement(false), new ParsingContext());
        List<String> statements = new ArrayList<>();
        try (var it = parser.parse(new StringResource(sql))) { while (it.hasNext()) statements.add(it.next().getSql()); }
        return statements;
    }

    private static String withoutComments(String sql) {
        return sql.replaceAll("--[^\\n]*", "");
    }

    /** 去掉注释与全部空白：断言不受脚本里换行位置的影响。 */
    private static String tight(String sql) {
        return withoutComments(sql).replaceAll("\\s+", "");
    }

    @Test
    void deletesOnlySlowSqlIncidentsAndTheirOwnRows() throws Exception {
        List<String> statements = statements();
        assertEquals(7, statements.size(), statements.toString());

        assertEquals(tight("DELETE FROM ops_signal_batch_item WHERE incident_id IN ( %s )".formatted(SLOW_SQL_INCIDENTS)),
                tight(statements.get(0)), "1. 批次里指向慢 SQL 事件的明细");
        assertEquals(tight("""
                UPDATE ops_signal_batch b SET b.incident_count = (SELECT COUNT(*) FROM ops_signal_batch_item i WHERE i.batch_id = b.id)
                 WHERE b.incident_count <> (SELECT COUNT(*) FROM ops_signal_batch_item i WHERE i.batch_id = b.id)
                """), tight(statements.get(1)), "2. 留下来的批次的事件数按剩余明细重算");
        assertEquals(tight("DELETE FROM ops_patrol_task WHERE batch_id IN ( %s )".formatted(SLOW_SQL_ONLY_BATCHES)),
                tight(statements.get(2)), "3. 只核实过慢 SQL 的批次的巡检任务");
        assertEquals(tight("""
                DELETE FROM ops_signal_batch WHERE NOT EXISTS (SELECT 1 FROM ops_signal_batch_item i WHERE i.batch_id = ops_signal_batch.id)
                """), tight(statements.get(3)), "4. 只核实过慢 SQL 的批次");
        assertEquals(tight("""
                DELETE FROM ops_signal_fingerprint WHERE EXISTS (
                  SELECT 1 FROM (
                    SELECT i.business_line_code, i.environment_code, i.service_name, i.fingerprint FROM ops_signal_incident i
                     WHERE i.id IN ( %s )
                  ) d
                   WHERE d.business_line_code = ops_signal_fingerprint.business_line_code
                     AND d.environment_code = ops_signal_fingerprint.environment_code
                     AND d.service_name = ops_signal_fingerprint.service_name
                     AND d.fingerprint = ops_signal_fingerprint.fingerprint
                )
                """.formatted(SLOW_SQL_INCIDENTS)), tight(statements.get(4)), "5. 指纹字典里这些事件的条目");
        assertEquals(tight("DELETE FROM ops_signal_incident WHERE id IN ( %s )".formatted(SLOW_SQL_INCIDENTS)), tight(statements.get(5)),
                "6. 慢 SQL 事件");
        // 原始行不删，只清掉挂的事件，而且只清事件已经不在了的；指纹留着，SlowSqlTicketCleanupCli 靠它认出慢 SQL 的工单
        assertEquals(tight("""
                UPDATE ops_system_alert_event e SET e.incident_id = NULL
                 WHERE e.event_category = 'SLOW_SQL' AND e.incident_id IS NOT NULL
                   AND NOT EXISTS (SELECT 1 FROM ops_signal_incident i WHERE i.id = e.incident_id)
                """), tight(statements.get(6)), "7. 清掉慢 SQL 原始行上挂的事件");

        String keywords = withoutComments(String.join(" ; ", statements)).replaceAll("\\s+", " ").toUpperCase(Locale.ROOT);
        for (String forbidden : List.of("DROP", "MODIFY", "CHANGE", "RENAME", "TRUNCATE", "CREATE", "ALTER", "INSERT")) {
            assertFalse(Pattern.compile("\\b" + forbidden + "\\b").matcher(keywords).find(), "不改表结构、不新增数据：" + forbidden);
        }
        // DELETE 只落在这五张信号与巡检的表上：系统预警的原始行、数字员工的会话/轮次/报告、工单都不删
        Matcher deletes = Pattern.compile("DELETE FROM ([A-Z_]+) WHERE").matcher(keywords);
        Set<String> deleted = new HashSet<>();
        while (deletes.find()) deleted.add(deletes.group(1));
        assertEquals(Set.of("OPS_SIGNAL_BATCH_ITEM", "OPS_PATROL_TASK", "OPS_SIGNAL_BATCH", "OPS_SIGNAL_FINGERPRINT", "OPS_SIGNAL_INCIDENT"),
                deleted);
        assertEquals(5, keywords.split("DELETE FROM", -1).length - 1, "只有五条 DELETE");
    }
}
