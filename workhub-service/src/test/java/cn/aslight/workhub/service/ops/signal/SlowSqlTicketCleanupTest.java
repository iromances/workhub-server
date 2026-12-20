package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.model.ops.signal.PatrolRequiredCheckEntity;
import cn.aslight.workhub.model.ops.signal.SignalIncidentEntity;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 删慢 SQL 工单的一次性清理（v1.11，T-27）：在 H2 上按真实迁移建出来的工单、日志、复查、应检清单、原始行与事件表上验证。
 * 演练不写库；写库只删没动过的慢 SQL 工单及其日志与回执；迁移执行之后照样认得出；原始行没有了就什么都不删。
 */
class SlowSqlTicketCleanupTest extends PatrolSignalTestBase {
    private static final String SLOW = "a".repeat(64);
    private static final String MIXED = "b".repeat(64);
    private static final String ERROR = "c".repeat(64);
    /** 协作平台的回执表：测试基座没有建，这里按 V20261216_180501 的列建。 */
    private static final String RECEIPTS_TABLE = """
            CREATE TABLE pm_collab_disposition (
              run_id VARCHAR(64) NOT NULL, finding_key VARCHAR(128) NOT NULL, channel VARCHAR(24) NOT NULL,
              outcome VARCHAR(24) NOT NULL, ticket_id BIGINT NULL, recorded_at TIMESTAMP NOT NULL,
              PRIMARY KEY (run_id, finding_key, channel))
            """;

    @BeforeEach
    void receiptsTable() {
        jdbc.execute(RECEIPTS_TABLE);
    }

    @Test
    void dryRunListsWhatWouldBeDeletedAndWritesNothing() throws Exception {
        seed();
        ByteArrayOutputStream output = new ByteArrayOutputStream();

        SlowSqlTicketCleanup.CleanupResult result = run(false, output);

        assertFalse(result.apply());
        assertEquals(2, result.fingerprintCount(), "本线与另一条业务线各一个慢 SQL 指纹");
        assertEquals(7, result.candidateCount(), "TK-1 到 TK-7 的签名都是慢 SQL 指纹");
        assertEquals(2, result.deletableCount(), "只有两张没动过的慢 SQL 工单可删");
        assertEquals(5, result.keptCount());
        assertEquals(0, result.deletedCount());
        assertCounts(9, 11, 3);
        String text = output.toString();
        assertTrue(text.contains("mode=DRY_RUN"), text);
        assertTrue(text.contains("DELETE ticket=TK-1 "), text);
        assertTrue(text.contains("DELETE ticket=TK-7 "), text);
        for (String reason : List.of("状态已流转", "已有开发会话", "有人工或自动化操作记录", "有复查记录", "有回流提议")) {
            assertTrue(text.contains("reason=" + reason), text);
        }
        assertFalse(text.contains("DELETE ticket=TK-8 "), "混了错误日志的事件的工单不是候选：" + text);
        assertFalse(text.contains("DELETE ticket=TK-9 "), "别的签名的工单不是候选：" + text);
    }

    @Test
    void applyDeletesOnlyUntouchedSlowSqlTicketsWithTheirLogsAndReceipts() throws Exception {
        seed();
        ByteArrayOutputStream output = new ByteArrayOutputStream();

        SlowSqlTicketCleanup.CleanupResult result = run(true, output);

        assertTrue(result.apply());
        assertEquals(2, result.deletableCount());
        assertEquals(2, result.deletedCount());
        assertEquals(5, result.keptCount());
        assertEquals(2, result.deletedLogCount(), "两张工单各一条建单日志");
        assertEquals(1, result.deletedReceiptCount(), "只有 TK-1 有回执");
        // 工单 1 与 7 连同日志、回执删除；其余 7 张连同日志、回执、复查与提议原样保留
        assertCounts(7, 9, 2);
        assertEquals(0L, count("pm_iteration_ticket WHERE ticket_no IN ('TK-1', 'TK-7')"));
        assertEquals(0L, count("pm_iteration_ticket_log WHERE ticket_id IN (1, 7)"));
        assertEquals(0L, count("pm_collab_disposition WHERE ticket_id = 1"));
        assertEquals(1L, count("pm_collab_disposition WHERE ticket_id = 2"));
        assertEquals(1L, count("ops_ticket_recheck WHERE ticket_id = 5"));
        assertEquals(1L, count("ops_patrol_required_check WHERE source_ticket_id = 6"));
        assertEquals(2L, count("pm_iteration_ticket_log WHERE ticket_id = 2"), "动过的工单日志不动");
        String text = output.toString();
        assertTrue(text.contains("summary deletedTickets=2 deletedLogs=2 deletedReceipts=1"), text);
        assertTrue(text.contains("summary mode=APPLY fingerprints=2 candidates=7 delete=2 keep=5"), text);
    }

    @Test
    void ticketsAreStillRecognisedAfterTheMigrationHasRun() throws Exception {
        seed();
        for (String sql : slowSqlIncidentCleanupStatements()) jdbc.execute(sql);
        assertEquals(1, count("ops_signal_incident"), "迁移删掉名下都是慢 SQL 的事件，混了错误日志的留下");
        assertEquals(1, count("ops_system_alert_event WHERE fingerprint = '" + MIXED + "' AND incident_id IS NOT NULL"),
                "混了错误日志的事件还在，它名下的慢 SQL 行仍挂着事件");
        assertEquals(2, count("ops_system_alert_event WHERE fingerprint = '" + SLOW + "' AND incident_id IS NULL"),
                "本线那一行慢 SQL 的事件引用被清掉、指纹留着；另一条业务线那一行本来就没有事件引用");
        ByteArrayOutputStream output = new ByteArrayOutputStream();

        SlowSqlTicketCleanup.CleanupResult result = run(true, output);

        assertEquals(2, result.fingerprintCount());
        assertEquals(2, result.deletedCount(), "迁移之后同样认得出没动过的慢 SQL 工单");
        assertCounts(7, 9, 2);
        assertEquals(1L, count("pm_iteration_ticket WHERE ticket_no = 'TK-8'"), "混了错误日志的事件还在，它的工单不是候选");
        assertEquals(1L, count("pm_collab_disposition WHERE ticket_id = 2"), "留下的工单的回执不动");
    }

    @Test
    void nothingIsDeletedWhenSlowSqlRowsAreGone() throws Exception {
        seed();
        for (String sql : slowSqlIncidentCleanupStatements()) jdbc.execute(sql);
        // 原始行被系统预警的清理任务删掉了：没有指纹可对照
        jdbc.update("DELETE FROM ops_system_alert_event WHERE event_category = 'SLOW_SQL'");
        ByteArrayOutputStream output = new ByteArrayOutputStream();

        SlowSqlTicketCleanup.CleanupResult result = run(true, output);

        assertEquals(0, result.fingerprintCount());
        assertEquals(0, result.candidateCount());
        assertEquals(0, result.deletedCount());
        assertCounts(9, 11, 3);
        assertTrue(output.toString().contains("NO_FINGERPRINT"), output.toString());
    }

    // ---- 测试数据 ----

    /** 迁移之前的形状：事件 1 名下只有慢 SQL，事件 2 混了错误日志；另一条业务线有一行慢 SQL，事件已经不在了；还有一行没有归并过。 */
    private void seed() {
        long pureIncident = incident(SLOW);
        long mixedIncident = incident(MIXED);
        link(slowSql(LINE, SERVICE, "slow sql 1200 millis. select 1"), SLOW, pureIncident);
        link(slowSql(LINE, SERVICE + "-api", "slow sql 900 millis. select 2"), MIXED, mixedIncident);
        link(signal(LINE, SERVICE + "-api", "cn.demo.PayService", "订单 1 扣款失败", STACK, null), ERROR, mixedIncident);
        link(slowSql(OTHER_LINE, SERVICE, "slow sql 800 millis. select 3"), SLOW, null);
        slowSql(LINE, SERVICE + "-web", "slow sql 700 millis. select 4");
        // 工单：1 没动过；2 改过信息；3 有开发会话；4 已流转；5 有复查；6 有回流提议；7 另一条业务线上没动过；
        //      8 属于混了错误日志的事件；9 是别的签名
        ticket("TK-1", LINE, SLOW, "PENDING_DEV", null);
        ticket("TK-2", LINE, SLOW, "PENDING_DEV", null);
        ticket("TK-3", LINE, SLOW, "PENDING_DEV", "dev-conv");
        ticket("TK-4", LINE, SLOW, "DEVELOPING", null);
        ticket("TK-5", LINE, SLOW, "PENDING_DEV", null);
        ticket("TK-6", LINE, SLOW, "PENDING_DEV", null);
        ticket("TK-7", OTHER_LINE, SLOW, "PENDING_DEV", null);
        ticket("TK-8", LINE, MIXED, "PENDING_DEV", null);
        ticket("TK-9", LINE, ERROR, "PENDING_DEV", null);
        for (int id = 1; id <= 9; id++) log(id, "CREATE");
        log(2, "UPDATE");
        log(4, "START_DEV");
        receipt("run-1", "K-1", 1L);
        receipt("run-2", "K-2", 2L);
        receipt("run-9", "K-9", 9L);
        jdbc.update("INSERT INTO ops_ticket_recheck(ticket_id, trigger_status, status, started_at, created_at) "
                + "VALUES (5, 'PENDING_RELEASE', 'PENDING', ?, ?)", nowUtc(), nowUtc());
        PatrolRequiredCheckEntity proposal = requiredCheck(LINE, ENV, "T-6", true);
        jdbc.update("UPDATE ops_patrol_required_check SET source_ticket_id = 6 WHERE id = ?", proposal.getId());
    }

    private long incident(String fingerprint) {
        SignalIncidentEntity entity = new SignalIncidentEntity();
        entity.setSignalType(SignalSupport.LOG);
        entity.setFingerprint(fingerprint);
        entity.setBusinessLineCode(LINE);
        entity.setEnvironmentCode(ENV);
        entity.setServiceName(SERVICE);
        entity.setStatus(SignalSupport.ACTIVE);
        entity.setReason(SignalSupport.REASON_NONE);
        entity.setActiveKey(0L);
        entity.setFirstSeenAt(nowUtc());
        entity.setLastSeenAt(nowUtc());
        entity.setSignalCount(1L);
        entity.setPeakPerMinute(1);
        entity.setCreatedAt(nowUtc());
        entity.setUpdatedAt(nowUtc());
        incidentMapper.insert(entity);
        return entity.getId();
    }

    /** 归并时写回原始行的结果：指纹与事件。 */
    private void link(long rowId, String fingerprint, Long incidentId) {
        jdbc.update("UPDATE ops_system_alert_event SET fingerprint = ?, incident_id = ? WHERE id = ?", fingerprint, incidentId, rowId);
    }

    private void ticket(String ticketNo, String line, String signature, String status, String devConversationId) {
        jdbc.update("""
                INSERT INTO pm_iteration_ticket(ticket_no, title, status, business_line_code, source_type, signature, dev_owner,
                                                dev_conversation_id, created_by)
                VALUES (?, ?, ?, ?, 'AGENT_PATROL', ?, 'dev-a', ?, 'agent')
                """, ticketNo, "慢 SQL " + ticketNo, status, line, signature, devConversationId);
        assertEquals(ticketNo, jdbc.queryForObject("SELECT ticket_no FROM pm_iteration_ticket WHERE ticket_no = ?", String.class, ticketNo));
    }

    private void log(long ticketId, String actionType) {
        jdbc.update("INSERT INTO pm_iteration_ticket_log(ticket_id, action_type, operator_user_name) VALUES (?, ?, 'agent')", ticketId,
                actionType);
    }

    private void receipt(String runId, String findingKey, long ticketId) {
        jdbc.update("INSERT INTO pm_collab_disposition(run_id, finding_key, channel, outcome, ticket_id, recorded_at) "
                + "VALUES (?, ?, 'TICKET', 'CREATED', ?, ?)", runId, findingKey, ticketId, nowUtc());
    }

    private SlowSqlTicketCleanup.CleanupResult run(boolean apply, ByteArrayOutputStream output) throws SQLException {
        try (Connection connection = manager.getDataSource().getConnection()) {
            return SlowSqlTicketCleanup.run(connection, apply, new PrintStream(output));
        }
    }

    /** 工单、日志、回执三张表的行数。 */
    private void assertCounts(long tickets, long logs, long receipts) {
        assertEquals(tickets, count("pm_iteration_ticket"));
        assertEquals(logs, count("pm_iteration_ticket_log"));
        assertEquals(receipts, count("pm_collab_disposition"));
    }
}
