package cn.aslight.workhub.maintenance;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static cn.aslight.workhub.maintenance.MigrationScripts.normalized;
import static cn.aslight.workhub.maintenance.MigrationScripts.statements;
import static cn.aslight.workhub.maintenance.MigrationScripts.tight;
import static org.junit.jupiter.api.Assertions.*;

/**
 * REQ-8537152e v1.15：启动时删除还没开始任何环节的慢 SQL 工单及其找不到工单的流转日志与回执。
 * 三条带条件的 DELETE，不改表结构。在 H2 上的实际执行、删除范围与重复执行由服务层的测试覆盖
 * （SignalSlowSqlTicketCleanupMigrationTest），这里只验证 Flyway 的 MySQL 解析器能解析、结构与约定一致。
 */
class PatrolSignalSlowSqlTicketCleanupMigrationTest {
    private static final String MIGRATION = "/db/schema/mysql/V20261221_010000__patrol_signal_slow_sql_ticket_cleanup.sql";
    /** 已删的慢 SQL 事件留下的指纹：类别为慢 SQL、指纹还在、事件已清空的原始行。 */
    private static final String SLOW_SQL_FINGERPRINTS =
            "e.event_category = 'SLOW_SQL' AND e.fingerprint IS NOT NULL AND e.incident_id IS NULL";
    /** 慢 SQL 工单的认定：业务线与签名等于其中某一行的业务线与指纹。 */
    private static final String IS_SLOW_SQL_TICKET = """
            EXISTS ( SELECT 1 FROM ops_system_alert_event e WHERE %s
                      AND e.business_line_code = pm_iteration_ticket.business_line_code
                      AND e.fingerprint = pm_iteration_ticket.signature )""".formatted(SLOW_SQL_FINGERPRINTS);
    /** 第 2、3 条的「有慢 SQL 指纹」条件：没有归并过慢 SQL 的环境里不删任何日志与回执。 */
    private static final String HAS_SLOW_SQL_FINGERPRINT =
            "EXISTS ( SELECT 1 FROM ops_system_alert_event e WHERE %s )".formatted(SLOW_SQL_FINGERPRINTS);

    @Test
    void deletesOnlyUntouchedSlowSqlTicketsAndWhatIsLeftOfThem() throws Exception {
        List<String> statements = statements(MIGRATION);
        assertEquals(3, statements.size(), statements.toString());

        // 没动过：状态仍是待开发，没有环节的会话，流转日志只有建单那一条，没有复查、回流提议与协作平台的交接记录
        assertEquals(tight("""
                DELETE FROM pm_iteration_ticket
                 WHERE status = 'PENDING_DEV'
                   AND dev_conversation_id IS NULL AND acceptance_conversation_id IS NULL AND release_check_conversation_id IS NULL
                   AND %s
                   AND NOT EXISTS (
                     SELECT 1 FROM pm_iteration_ticket_log l
                      WHERE l.ticket_id = pm_iteration_ticket.id AND l.action_type <> 'CREATE'
                   )
                   AND NOT EXISTS (SELECT 1 FROM ops_ticket_recheck r WHERE r.ticket_id = pm_iteration_ticket.id)
                   AND NOT EXISTS (SELECT 1 FROM ops_patrol_required_check c WHERE c.source_ticket_id = pm_iteration_ticket.id)
                   AND NOT EXISTS (
                     SELECT 1 FROM pm_collab_handoff h WHERE CAST(h.ticket_id AS DECIMAL(32, 0)) = pm_iteration_ticket.id
                   )
                """.formatted(IS_SLOW_SQL_TICKET)), tight(statements.get(0)), "1. 没动过的慢 SQL 工单");
        // 工单删了之后找不到工单的日志与回执
        assertEquals(tight("""
                DELETE FROM pm_iteration_ticket_log
                 WHERE %s
                   AND NOT EXISTS (SELECT 1 FROM pm_iteration_ticket t WHERE t.id = pm_iteration_ticket_log.ticket_id)
                """.formatted(HAS_SLOW_SQL_FINGERPRINT)), tight(statements.get(1)), "2. 它们的流转日志");
        assertEquals(tight("""
                DELETE FROM pm_collab_disposition
                 WHERE %s
                   AND ticket_id IS NOT NULL
                   AND NOT EXISTS (SELECT 1 FROM pm_iteration_ticket t WHERE t.id = pm_collab_disposition.ticket_id)
                """.formatted(HAS_SLOW_SQL_FINGERPRINT)), tight(statements.get(2)), "3. 它们的回执");

        String keywords = normalized(String.join(" ; ", statements)).replaceAll("'[^']*'", "''");
        for (String forbidden : List.of("DROP", "MODIFY", "CHANGE", "RENAME", "TRUNCATE", "CREATE", "ALTER", "INSERT", "UPDATE")) {
            assertFalse(Pattern.compile("\\b" + forbidden + "\\b").matcher(keywords).find(), "不改表结构、不新增数据：" + forbidden);
        }
        // DELETE 只落在工单、工单的流转日志与协作平台的回执三张表上：原始行、事件、数字员工的会话/轮次/报告、复查与提议都不删
        Set<String> deleted = new HashSet<>();
        for (String statement : statements) {
            String text = normalized(statement);
            Matcher delete = Pattern.compile("DELETE FROM ([A-Z_]+) WHERE").matcher(text);
            assertTrue(delete.find(), "每条语句都是带条件的 DELETE：" + text);
            String target = delete.group(1);
            deleted.add(target);
            // MySQL 不允许在 DELETE 的子查询里读正在删的那张表（错误 1093）：每条语句里这张表只出现在自己的 FROM 之后
            assertEquals(1, Pattern.compile("\\bFROM " + target + "\\b").matcher(text).results().count(),
                    target + " 不能出现在自己的子查询里：" + text);
        }
        assertEquals(Set.of("PM_ITERATION_TICKET_LOG", "PM_COLLAB_DISPOSITION", "PM_ITERATION_TICKET"), deleted);
        assertEquals(3, keywords.split("DELETE FROM", -1).length - 1, "只有三条 DELETE");
    }
}
