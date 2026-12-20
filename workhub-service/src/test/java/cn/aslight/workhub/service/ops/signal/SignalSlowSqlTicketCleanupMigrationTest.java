package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.model.ops.signal.PatrolRequiredCheckEntity;
import cn.aslight.workhub.model.ops.signal.SignalIncidentEntity;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * v1.15 的迁移（T-31）：应用启动时物理删除还没开始任何环节的慢 SQL 工单，连同之后找不到工单的流转日志与回执。
 * 在 H2 上按真实迁移建出来的工单、日志、复查、应检清单、协作平台的回执与交接、原始行与事件表上验证。
 * 动过的工单留下；别的签名的、混了错误日志的事件的工单不碰；没有慢 SQL 指纹时什么都不删；重复执行不再改变任何数据。
 */
class SignalSlowSqlTicketCleanupMigrationTest extends PatrolSignalTestBase {
    private static final String SLOW = "a".repeat(64);
    private static final String MIXED = "b".repeat(64);
    private static final String ERROR = "c".repeat(64);
    private static final String UNMERGED = "d".repeat(64);

    @Test
    void deletesOnlyUntouchedSlowSqlTicketsWithWhatIsLeftOfThem() throws Exception {
        seed();
        assertCounts(12, 15, 5);
        long first = id("TK-1");
        long second = id("TK-2");
        long fifth = id("TK-5");
        long sixth = id("TK-6");
        long seventh = id("TK-7");

        applyCleanup();

        // 工单 1 与 7 删除；其余十张留下
        assertEquals(0L, count("pm_iteration_ticket WHERE ticket_no IN ('TK-1', 'TK-7')"), "没动过的慢 SQL 工单删除，两条业务线都覆盖");
        for (int number : List.of(2, 3, 4, 5, 6, 8, 9, 10, 11, 12)) {
            assertEquals(1L, count("pm_iteration_ticket WHERE ticket_no = 'TK-" + number + "'"), "TK-" + number + " 留下");
        }
        // 工单 1 与 7 的两条建单日志、工单 1 的回执删除，本来就找不到工单的一条日志与一条回执一并删除；其余原样保留
        assertCounts(10, 12, 3);
        assertEquals(0L, count("pm_iteration_ticket_log WHERE ticket_id IN (" + first + ", " + seventh + ")"), "它们的建单日志删除");
        assertEquals(0L, count("pm_collab_disposition WHERE ticket_id = " + first), "它们的回执删除");
        assertEquals(0L, count("pm_iteration_ticket_log WHERE ticket_id = 999999"), "找不到工单的日志一并删除");
        assertEquals(0L, count("pm_collab_disposition WHERE ticket_id = 999999"), "找不到工单的回执一并删除");
        assertEquals(1L, count("pm_collab_disposition WHERE ticket_id IS NULL"), "没有指向工单的回执不动");
        assertEquals(2L, count("pm_iteration_ticket_log WHERE ticket_id = " + second), "动过的工单的日志不动");
        assertEquals(1L, count("pm_collab_disposition WHERE ticket_id = " + second), "留下的工单的回执不动");
        assertEquals(1L, count("ops_ticket_recheck WHERE ticket_id = " + fifth));
        assertEquals(1L, count("ops_patrol_required_check WHERE source_ticket_id = " + sixth));
        assertEquals(1L, count("pm_collab_handoff"), "有交接记录的工单留下，交接记录不动");
    }

    @Test
    void cleanupCanBeAppliedAgainWithoutChangingAnything() throws Exception {
        seed();
        applyCleanup();

        applyCleanup();

        assertCounts(10, 12, 3);
        assertEquals(1L, count("pm_collab_handoff"));
    }

    @Test
    void nothingIsDeletedWithoutSlowSqlRows() throws Exception {
        // 原始行被系统预警的清理任务删掉了（没有归并过慢 SQL 的环境里也是这个形状）：没有指纹可对照
        seed();
        jdbc.update("DELETE FROM ops_system_alert_event WHERE event_category = 'SLOW_SQL'");

        applyCleanup();

        assertCounts(12, 15, 5);
        assertEquals(1L, count("pm_collab_handoff"));
    }

    // ---- 测试数据 ----

    /** v1.11 的迁移执行之后的形状：事件 1 名下只有慢 SQL，已经删掉，它的慢 SQL 行上事件已清、指纹还在；事件 2 混了错误日志，还在，挂在它名下的慢 SQL 行也还挂着事件。 */
    private void seed() throws Exception {
        long pureIncident = incident(SLOW);
        long mixedIncident = incident(MIXED);
        link(slowSql(LINE, SERVICE, "slow sql 1200 millis. select 1"), SLOW, pureIncident);
        link(slowSql(LINE, SERVICE + "-api", "slow sql 900 millis. select 2"), MIXED, mixedIncident);
        link(signal(LINE, SERVICE + "-api", "cn.demo.PayService", "订单 1 扣款失败", STACK, null), ERROR, mixedIncident);
        link(slowSql(OTHER_LINE, SERVICE, "slow sql 800 millis. select 3"), SLOW, null);
        slowSql(LINE, SERVICE + "-web", "slow sql 700 millis. select 4");
        for (String sql : slowSqlIncidentCleanupStatements()) jdbc.execute(sql);
        assertEquals(1L, count("ops_signal_incident"), "前提：名下都是慢 SQL 的事件已删，混了错误日志的留下");
        // 工单：1 没动过；2 改过信息；3 有开发会话；4 已流转；5 有复查；6 有回流提议；7 另一条业务线上没动过；
        //      8 属于混了错误日志的事件；9 是错误日志的签名；10 没动过，但有协作平台的交接记录；
        //      11 签名是慢 SQL 指纹，但业务线对不上；12 的签名是没有归并过的慢 SQL
        ticket("TK-1", LINE, SLOW, "PENDING_DEV", null);
        ticket("TK-2", LINE, SLOW, "PENDING_DEV", null);
        ticket("TK-3", LINE, SLOW, "PENDING_DEV", "dev-conv");
        ticket("TK-4", LINE, SLOW, "DEVELOPING", null);
        ticket("TK-5", LINE, SLOW, "PENDING_DEV", null);
        ticket("TK-6", LINE, SLOW, "PENDING_DEV", null);
        ticket("TK-7", OTHER_LINE, SLOW, "PENDING_DEV", null);
        ticket("TK-8", LINE, MIXED, "PENDING_DEV", null);
        ticket("TK-9", LINE, ERROR, "PENDING_DEV", null);
        ticket("TK-10", LINE, SLOW, "PENDING_DEV", null);
        ticket("TK-11", OTHER_LINE, MIXED, "PENDING_DEV", null);
        ticket("TK-12", LINE, UNMERGED, "PENDING_DEV", null);
        for (int number = 1; number <= 12; number++) log(id("TK-" + number), "CREATE");
        log(id("TK-2"), "UPDATE");
        log(id("TK-4"), "START_DEV");
        receipt("run-1", "K-1", id("TK-1"));
        receipt("run-2", "K-2", id("TK-2"));
        receipt("run-9", "K-9", id("TK-9"));
        receipt("run-none", "K-0", null);
        // 本来就找不到工单的一条日志与一条回执
        log(999999L, "CREATE");
        receipt("run-orphan", "K-x", 999999L);
        jdbc.update("INSERT INTO ops_ticket_recheck(ticket_id, trigger_status, status, started_at, created_at) "
                + "VALUES (?, 'PENDING_RELEASE', 'PENDING', ?, ?)", id("TK-5"), nowUtc(), nowUtc());
        PatrolRequiredCheckEntity proposal = requiredCheck(LINE, ENV, "T-6", true);
        jdbc.update("UPDATE ops_patrol_required_check SET source_ticket_id = ? WHERE id = ?", id("TK-6"), proposal.getId());
        jdbc.update("INSERT INTO pm_collab_handoff(id, item_id, ticket_id, phase, baseline_digest, proof, created_at) "
                + "VALUES ('h-1', 'item-1', ?, 'TICKET_DEV', ?, '{}', ?)", Long.toString(id("TK-10")), "e".repeat(64), nowUtc());
    }

    private void applyCleanup() throws Exception {
        for (String sql : slowSqlTicketCleanupStatements()) jdbc.execute(sql);
    }

    private long id(String ticketNo) {
        return jdbc.queryForObject("SELECT id FROM pm_iteration_ticket WHERE ticket_no = ?", Long.class, ticketNo);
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
    }

    private void log(long ticketId, String actionType) {
        jdbc.update("INSERT INTO pm_iteration_ticket_log(ticket_id, action_type, operator_user_name) VALUES (?, ?, 'agent')", ticketId,
                actionType);
    }

    private void receipt(String runId, String findingKey, Long ticketId) {
        jdbc.update("INSERT INTO pm_collab_disposition(run_id, finding_key, channel, outcome, ticket_id, recorded_at) "
                + "VALUES (?, ?, 'TICKET', 'CREATED', ?, ?)", runId, findingKey, ticketId, nowUtc());
    }

    /** 工单、日志、回执三张表的行数。 */
    private void assertCounts(long tickets, long logs, long receipts) {
        assertEquals(tickets, count("pm_iteration_ticket"));
        assertEquals(logs, count("pm_iteration_ticket_log"));
        assertEquals(receipts, count("pm_collab_disposition"));
    }
}
