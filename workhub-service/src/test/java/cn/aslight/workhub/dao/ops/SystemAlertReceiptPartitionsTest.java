package cn.aslight.workhub.dao.ops;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;

import java.sql.ResultSet;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SystemAlertReceiptPartitionsTest {
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final SystemAlertReceiptPartitions.Session session = new SystemAlertReceiptPartitions.Session(db);

    @Test
    void leapMonthInOneOnlineStatementAndNoCopyFallback() {
        session.appendMonth(LocalDate.of(2028, 2, 1));
        var sql = ArgumentCaptor.forClass(String.class);
        verify(db, only()).execute(sql.capture());
        String ddl = sql.getValue();
        assertTrue(ddl.startsWith("ALTER TABLE ops_system_alert_collection_page ALGORITHM=INPLACE, LOCK=NONE, ADD PARTITION ("));
        assertEquals(29, ddl.split("VALUES LESS THAN").length - 1);
        assertTrue(ddl.endsWith("PARTITION p20280229 VALUES LESS THAN ('2028-03-01'))"));
    }

    @Test
    void newYearAndPartialMonthUseOnlyMissingDays() {
        session.appendMonth(LocalDate.of(2026, 12, 31));
        verify(db, only()).execute("ALTER TABLE ops_system_alert_collection_page ALGORITHM=INPLACE, LOCK=NONE, "
                + "ADD PARTITION (PARTITION p20261231 VALUES LESS THAN ('2027-01-01'))");
    }

    @Test
    void actualRangeBoundariesAndPartitionNamesMustAgree() throws Exception {
        var rs = mock(ResultSet.class);
        when(rs.next()).thenReturn(true, true, false, true);
        when(rs.getString(1)).thenReturn("p20261221", "p20261225", "p20200101");
        when(rs.getString(2)).thenReturn("RANGE COLUMNS");
        when(rs.getString(3)).thenReturn("`partition_date`");
        when(rs.getString(4)).thenReturn("'2026-12-22'", "'2026-12-26'", "'2026-12-26'");
        when(rs.getString(6)).thenReturn("InnoDB");
        when(db.query(anyString(), any(ResultSetExtractor.class))).thenAnswer(a ->
                a.<ResultSetExtractor<?>>getArgument(1).extractData(rs));
        var layout = session.layout();
        assertTrue(layout.getFirst().contains(LocalDate.of(2025, 1, 1)));
        assertTrue(layout.getLast().contains(LocalDate.of(2026, 12, 23)));
        assertFalse(layout.getLast().contains(LocalDate.of(2026, 12, 26)));
        session.drop(layout.getFirst());
        verify(db).execute("ALTER TABLE ops_system_alert_collection_page ALGORITHM=INPLACE, LOCK=NONE, DROP PARTITION p20261221");
        assertThrows(IllegalStateException.class, session::layout);
    }
}
