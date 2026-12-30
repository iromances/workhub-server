package cn.aslight.workhub.service.ops.signal;

import cn.aslight.workhub.model.ops.signal.SignalModels;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SignalEventGroupingTest extends PatrolSignalTestBase {
    @BeforeEach
    void start() {
        enableLine(LINE, ENV, "agent-1", false);
        wireTurnStarter();
        merge.ingest();
    }

    private long submit(int index) {
        long row = distinctSignal(index, "订单 1 扣款失败");
        merge.ingest();
        return rowMapper.findById(row).getIncidentId();
    }

    private SignalModels.Page<SignalModels.SignalIncidentResponse> page(String status) {
        return queries.incidents(LINE, ENV, status, null, null, null, 1, 20);
    }

    @Test
    void oneStableEventReopensAndOldResolutionCannotCloseTheCurrentRound() {
        long first = submit(0);
        assertEquals(first, submit(0));
        queries.resolve(first, "完成修复", "ops");
        assertEquals(1, page("STOPPED").total());
        clock.advance(60);
        long second = submit(0);
        assertNotEquals(first, second);
        assertEquals(1, page(null).total());
        assertEquals(0, page("STOPPED").total());
        assertEquals(0, page("LIVE").total());
        var live = page("RECURRENT").items().getFirst();
        assertEquals(second, live.id());
        assertEquals(first, live.summary().eventId());
        assertEquals(2, live.summary().roundCount());
        assertEquals(3, live.summary().totalSignalCount());
        assertEquals(1, live.signalCount());
        assertEquals(1, live.recurrenceCount());
        var old = queries.incident(first);
        assertEquals("ops", old.incident().stoppedBy());
        assertEquals(second, old.incident().summary().latestIncidentId());
        assertTrue(old.history().isEmpty(), "旧轮次的发生历史不能包含更晚轮次");
        assertEquals(0, old.historyTotal());
        assertEquals(0, queries.history(first, 1).total());
        assertEquals(2, old.signals().size());
        assertThrows(IllegalArgumentException.class, () -> queries.feedback(first,
                new SignalModels.SignalFeedback("MERGE", second, null), "ops"));
        queries.resolve(first, "旧页面", "ops");
        assertEquals("ACTIVE", queries.incident(second).incident().status());
        assertEquals(second, submit(0));
        assertEquals(1, page("LIVE").total());
        assertEquals(0, page("RECURRENT").total());
        assertEquals(4, page("ACTIVE").items().getFirst().summary().totalSignalCount());
        queries.resolve(second, "再次修复", "ops");
        assertEquals(1, page("STOPPED").total());
        assertEquals(second, page("STOPPED").items().getFirst().id());
        assertEquals(0, page("ACTIVE").total());
    }

    @Test
    void mergedEvidenceIsNotARecoveryAndKeepsEachTicketReachable() {
        long old = submit(0);
        long current = submit(1);
        String fp = incidentMapper.findById(current).getFingerprint();
        jdbc.update("UPDATE ops_signal_incident SET active_key=id, status='MERGED', fingerprint=?, related_ticket_id=41, pending_dispatch=0 WHERE id=?", fp, old);
        jdbc.update("UPDATE ops_signal_incident SET related_ticket_id=42 WHERE id=?", current);
        var head = page(null).items().getFirst();
        assertEquals(1, page(null).total());
        assertEquals(current, head.id());
        assertEquals(old, head.summary().eventId());
        assertEquals(2, head.summary().ticketCount());
        assertEquals(1, head.summary().mergedCount());
        assertEquals(1, head.summary().roundCount());
        assertEquals(2, head.summary().totalSignalCount());
        assertEquals(1, page("DISCOVERED").total());
        assertEquals(0, page("STOPPED").total());
        var evidence = queries.incident(current).history().getFirst();
        assertEquals("MERGED", evidence.status());
        assertEquals(41, evidence.relatedTicketId());
        assertNull(evidence.stoppedAt());
        assertThrows(IllegalArgumentException.class, () -> queries.resolve(old, "误操作", "ops"));
        assertThrows(IllegalArgumentException.class, () -> queries.dismiss(old, "误操作", "ops"));
        assertThrows(IllegalArgumentException.class, () -> queries.feedback(current,
                new SignalModels.SignalFeedback("MERGE", old, null), "ops"));
        assertEquals(1, incidentMapper.listRelated(LINE, ENV, fp, Long.MAX_VALUE, 20).size());
    }

    @Test
    void paginationAfterGroupingDoesNotMixEnvironmentsOrLinesAndHistoryIsNotCapped() {
        long first = submit(0);
        long latest = first;
        for (int i = 0; i < 21; i++) {
            queries.resolve(latest, "已处理", "ops");
            clock.advance(60);
            latest = submit(0);
        }
        jdbc.update("UPDATE ops_signal_incident SET related_ticket_id=54");
        var detail = queries.incident(latest);
        assertEquals(1, detail.incident().summary().ticketCount());
        assertEquals(22, detail.incident().summary().roundCount());
        assertEquals(20, detail.history().size());
        var last = queries.history(latest, 2);
        assertEquals(21, last.total());
        assertEquals(List.of(first), last.items().stream().map(SignalModels.SignalIncidentResponse::id).toList());
        assertTrue(queries.history(latest, 3).items().isEmpty());
        assertThrows(IllegalArgumentException.class, () -> queries.history(-1, 1));
        long other = submit(1);
        long otherLine = submit(2);
        String fp = incidentMapper.findById(first).getFingerprint();
        jdbc.update("UPDATE ops_signal_incident SET fingerprint=?,environment_code='ISOLATED' WHERE id=?", fp, other);
        jdbc.update("UPDATE ops_signal_incident SET fingerprint=?,business_line_code=? WHERE id=?", fp, OTHER_LINE, otherLine);
        assertEquals(1, page(null).total());
        assertEquals(21, queries.history(latest, 1).total());
        assertTrue(queries.incident(other).history().isEmpty());
        var ids = new HashSet<Long>();
        for (int page = 1; page <= 3; page++) {
            var result = queries.incidents(null, null, null, null, null, fp.substring(0, 12), page, 1);
            assertEquals(3, result.total());
            ids.add(result.items().getFirst().id());
        }
        assertEquals(java.util.Set.of(latest, other, otherLine), ids);
    }
}
