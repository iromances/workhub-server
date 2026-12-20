package cn.aslight.workhub.service.ops.signal;

import java.io.PrintStream;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 一次性清理（REQ-8537152e v1.11，T-27）：物理删除信号核实为慢 SQL 建的、还没有开始任何环节的迭代工单。
 * 入口是启动模块的 {@code SlowSqlTicketCleanupCli}；只用 JDBC，不依赖 Spring，所以能在应用之外对着库跑。
 *
 * <p>默认只演练，把要删的工单和留下的工单连同原因列出来；{@code apply} 为真才写数据库，整个过程在一个事务里。</p>
 *
 * <p>慢 SQL 工单的认定：工单的业务线与签名等于某个慢 SQL 原始行的业务线与指纹（归并时行上的指纹就是事件的指纹，
 * 巡检建单时签名取的也是它）。行上还挂着事件时，只取名下都是慢 SQL 的事件，与迁移 {@code V20261220_220000} 的口径一致；
 * 那条迁移清掉行上挂的事件但留下指纹，所以本清理在它之前或之后运行都认得出。原始行被系统预警的清理任务删掉之后就认不出了，
 * 所以要在那之前运行。</p>
 *
 * <p>「还没有开始任何环节」：状态仍是待开发；没有开发、验收、上线检查的会话；流转日志只有建单那一条（确认、改信息、流转、
 * 起自动化都会写别的日志）；没有复查记录，也没有以它为来源的应检清单回流提议。其余的留下并列出原因。
 * 随工单删除：它的流转日志与协作平台的回执。站内通知不动。</p>
 */
public final class SlowSqlTicketCleanup {
    /** 慢 SQL 的指纹：类别为慢 SQL 的原始行上的指纹。行上还挂着事件时，只取名下都是慢 SQL 的事件。 */
    static final String SLOW_SQL_FINGERPRINTS_SQL = """
            SELECT DISTINCT e.business_line_code, e.fingerprint
              FROM ops_system_alert_event e
             WHERE e.event_category = 'SLOW_SQL'
               AND e.fingerprint IS NOT NULL
               AND (e.incident_id IS NULL OR e.incident_id IN (
                 SELECT slow.incident_id FROM (
                   SELECT x.incident_id
                     FROM ops_system_alert_event x
                    WHERE x.incident_id IS NOT NULL
                    GROUP BY x.incident_id
                   HAVING SUM(CASE WHEN x.event_category = 'SLOW_SQL' THEN 1 ELSE 0 END) = COUNT(*)
                 ) slow
               ))
            """;
    /** 签名等于慢 SQL 指纹的工单，连同判断「有没有动过」要用的计数。 */
    static final String CANDIDATE_SQL = """
            SELECT t.id, t.ticket_no, t.title, t.status, t.source_type, t.dev_owner, t.created_at, t.version,
                   t.dev_conversation_id, t.acceptance_conversation_id, t.release_check_conversation_id,
                   (SELECT COUNT(*) FROM pm_iteration_ticket_log l WHERE l.ticket_id = t.id AND l.action_type <> 'CREATE') AS other_logs,
                   (SELECT COUNT(*) FROM ops_ticket_recheck r WHERE r.ticket_id = t.id) AS rechecks,
                   (SELECT COUNT(*) FROM ops_patrol_required_check c WHERE c.source_ticket_id = t.id) AS proposals
              FROM pm_iteration_ticket t
             WHERE t.business_line_code = ? AND t.signature = ?
            """;
    /** 删除时带上读到的状态与版本号：列举之后到删除之前被改过的工单删不掉，按留下处理。 */
    static final String DELETE_TICKET_SQL = "DELETE FROM pm_iteration_ticket WHERE id = ? AND status = ? AND version = ?";
    static final String DELETE_LOGS_SQL = "DELETE FROM pm_iteration_ticket_log WHERE ticket_id = ?";
    static final String DELETE_RECEIPTS_SQL = "DELETE FROM pm_collab_disposition WHERE ticket_id = ?";

    static final String UNTOUCHED_STATUS = "PENDING_DEV";

    private SlowSqlTicketCleanup() {
    }

    public static CleanupResult run(Connection connection, boolean apply, PrintStream output) throws SQLException {
        boolean previousAutoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try {
            Set<String> fingerprints = slowSqlFingerprints(connection);
            output.printf("mode=%s slowSqlFingerprints=%d%n", apply ? "APPLY" : "DRY_RUN", fingerprints.size());
            if (fingerprints.isEmpty()) {
                output.println("NO_FINGERPRINT 没有找到带指纹的慢 SQL 原始行，认不出慢 SQL 的工单，什么都没删。"
                        + "原始行可能已经被系统预警的清理任务删掉了");
                connection.rollback();
                return new CleanupResult(apply, 0, 0, 0, 0, 0, 0, 0);
            }

            List<Candidate> candidates = candidates(connection, fingerprints, apply);
            int deletable = 0;
            int deleted = 0;
            int kept = 0;
            int deletedLogs = 0;
            int deletedReceipts = 0;
            try (PreparedStatement deleteTicket = connection.prepareStatement(DELETE_TICKET_SQL);
                 PreparedStatement deleteLogs = connection.prepareStatement(DELETE_LOGS_SQL);
                 PreparedStatement deleteReceipts = connection.prepareStatement(DELETE_RECEIPTS_SQL)) {
                for (Candidate candidate : candidates) {
                    String reason = candidate.keepReason();
                    if (reason != null) {
                        kept++;
                        output.printf("KEEP ticket=%s id=%d reason=%s %s%n", candidate.ticketNo(), candidate.id(), reason, candidate.title());
                        continue;
                    }
                    deletable++;
                    output.printf("DELETE ticket=%s id=%d status=%s owner=%s created=%s source=%s %s%n", candidate.ticketNo(), candidate.id(),
                            candidate.status(), candidate.devOwner() == null ? "-" : candidate.devOwner(), candidate.createdAt(),
                            candidate.sourceType(), candidate.title());
                    if (!apply) continue;

                    deleteTicket.setLong(1, candidate.id());
                    deleteTicket.setString(2, candidate.status());
                    deleteTicket.setLong(3, candidate.version());
                    if (deleteTicket.executeUpdate() != 1) {
                        deletable--;
                        kept++;
                        output.printf("KEEP ticket=%s id=%d reason=列举之后被改动%n", candidate.ticketNo(), candidate.id());
                        continue;
                    }
                    deleteLogs.setLong(1, candidate.id());
                    deletedLogs += deleteLogs.executeUpdate();
                    deleteReceipts.setLong(1, candidate.id());
                    deletedReceipts += deleteReceipts.executeUpdate();
                    deleted++;
                }
            }
            if (apply) {
                connection.commit();
            } else {
                connection.rollback();
            }
            CleanupResult result = new CleanupResult(apply, fingerprints.size(), candidates.size(), deletable, deleted, kept, deletedLogs,
                    deletedReceipts);
            output.printf("summary mode=%s fingerprints=%d candidates=%d delete=%d keep=%d%n", apply ? "APPLY" : "DRY_RUN",
                    result.fingerprintCount(), result.candidateCount(), result.deletableCount(), result.keptCount());
            if (apply) {
                output.printf("summary deletedTickets=%d deletedLogs=%d deletedReceipts=%d%n", deleted, deletedLogs, deletedReceipts);
            }
            return result;
        } catch (SQLException ex) {
            connection.rollback();
            throw ex;
        } finally {
            connection.setAutoCommit(previousAutoCommit);
        }
    }

    private static Set<String> slowSqlFingerprints(Connection connection) throws SQLException {
        Set<String> fingerprints = new LinkedHashSet<>();
        try (PreparedStatement statement = connection.prepareStatement(SLOW_SQL_FINGERPRINTS_SQL);
             ResultSet resultSet = statement.executeQuery()) {
            while (resultSet.next()) {
                fingerprints.add(resultSet.getString("business_line_code") + "\u0001" + resultSet.getString("fingerprint"));
            }
        }
        return fingerprints;
    }

    /** 按业务线与签名逐个指纹查工单。写库模式下加行锁：列举到删除之间，这些工单不会被别的连接流转。 */
    private static List<Candidate> candidates(Connection connection, Set<String> fingerprints, boolean lock) throws SQLException {
        List<Candidate> candidates = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(CANDIDATE_SQL + (lock ? " FOR UPDATE" : ""))) {
            for (String entry : fingerprints) {
                int separator = entry.indexOf('\u0001');
                statement.setString(1, entry.substring(0, separator));
                statement.setString(2, entry.substring(separator + 1));
                try (ResultSet resultSet = statement.executeQuery()) {
                    while (resultSet.next()) {
                        candidates.add(new Candidate(resultSet.getLong("id"), resultSet.getString("ticket_no"), resultSet.getString("title"),
                                resultSet.getString("status"), resultSet.getString("source_type"), resultSet.getString("dev_owner"),
                                resultSet.getTimestamp("created_at").toLocalDateTime().withNano(0).toString().replace('T', ' '),
                                resultSet.getLong("version"), resultSet.getString("dev_conversation_id"),
                                resultSet.getString("acceptance_conversation_id"), resultSet.getString("release_check_conversation_id"),
                                resultSet.getLong("other_logs"), resultSet.getLong("rechecks"), resultSet.getLong("proposals")));
                    }
                }
            }
        }
        return candidates;
    }

    /** 一张签名等于慢 SQL 指纹的工单。{@link #keepReason()} 返回空表示还没有开始任何环节，可以删。 */
    record Candidate(long id, String ticketNo, String title, String status, String sourceType, String devOwner, String createdAt, long version,
                     String devConversationId, String acceptanceConversationId, String releaseCheckConversationId,
                     long otherLogs, long rechecks, long proposals) {
        String keepReason() {
            if (!UNTOUCHED_STATUS.equals(status)) return "状态已流转";
            if (devConversationId != null) return "已有开发会话";
            if (acceptanceConversationId != null) return "已有验收会话";
            if (releaseCheckConversationId != null) return "已有上线检查会话";
            if (otherLogs > 0) return "有人工或自动化操作记录";
            if (rechecks > 0) return "有复查记录";
            if (proposals > 0) return "有回流提议";
            return null;
        }
    }

    /** 一次运行的事实：用到的慢 SQL 指纹数、对上的工单数、可以删的数，以及实际删掉与留下的数。 */
    public record CleanupResult(boolean apply, int fingerprintCount, int candidateCount, int deletableCount, int deletedCount,
                                int keptCount, int deletedLogCount, int deletedReceiptCount) {
    }
}
