package cn.aslight.workhub.dao.ops;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ResultSetExtractor;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.sql.ResultSet;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SystemAlertReceiptPartitionsTest {
    private final JdbcTemplate db = mock(JdbcTemplate.class);
    private final SystemAlertReceiptPartitions.Session session = new SystemAlertReceiptPartitions.Session(db);

    private static SingleConnectionDataSource memoryDatabase() {
        return new SingleConnectionDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL", true);
    }

    private static JdbcTemplate mysqlMetadata(SingleConnectionDataSource source) {
        // H2 保留了 information_schema。只替换库名前缀，直接执行生产查询和结果映射。
        var metadata = new JdbcTemplate(source) {
            @Override
            public <T> T query(String sql, ResultSetExtractor<T> extractor) {
                return super.query(sql.replace("information_schema.", "mysql_meta."), extractor);
            }
        };
        metadata.execute("CREATE SCHEMA mysql_meta");
        metadata.execute("CREATE TABLE mysql_meta.tables (table_schema VARCHAR, table_name VARCHAR, engine VARCHAR)");
        metadata.execute("""
                CREATE TABLE mysql_meta.partitions (
                    table_schema VARCHAR, table_name VARCHAR, partition_name VARCHAR,
                    partition_method VARCHAR, partition_expression VARCHAR, partition_description VARCHAR,
                    subpartition_name VARCHAR, partition_ordinal_position INT)
                """);
        metadata.execute("""
                INSERT INTO mysql_meta.tables VALUES
                    (DATABASE(), 'ops_system_alert_collection_page', 'InnoDB'),
                    ('other_db', 'ops_system_alert_collection_page', 'MyISAM'),
                    (DATABASE(), 'ops_system_alert_collection_page_prior', 'MyISAM')
                """);
        metadata.execute("""
                INSERT INTO mysql_meta.partitions VALUES
                    (DATABASE(), 'ops_system_alert_collection_page', 'p20261221', 'RANGE COLUMNS', 'partition_date', '2026-12-22', NULL, 2),
                    (DATABASE(), 'ops_system_alert_collection_page', 'p20261220', 'RANGE COLUMNS', 'partition_date', '2026-12-21', NULL, 1),
                    ('other_db', 'ops_system_alert_collection_page', NULL, NULL, NULL, NULL, NULL, NULL),
                    (DATABASE(), 'ops_system_alert_collection_page_prior', NULL, NULL, NULL, NULL, NULL, NULL)
                """);
        return metadata;
    }

    @Test
    void readsEngineFromCurrentTableAndOrdersPartitionsByPosition() {
        try (var source = memoryDatabase()) {
            var layout = new SystemAlertReceiptPartitions.Session(mysqlMetadata(source)).layout();
            assertEquals(List.of("p20261220", "p20261221"), layout.stream()
                    .map(SystemAlertReceiptPartitions.Partition::name).toList());
            assertEquals(LocalDate.of(2026, 12, 21), layout.getLast().lower());
        }
    }

    @Test
    void rejectsWrongEngineAndMissingCurrentTableMetadata() {
        try (var source = memoryDatabase()) {
            var metadata = mysqlMetadata(source);
            var target = new SystemAlertReceiptPartitions.Session(metadata);
            String current = " WHERE table_schema = DATABASE() AND table_name = 'ops_system_alert_collection_page'";
            assertEquals(1, metadata.update("UPDATE mysql_meta.tables SET engine = 'MyISAM'" + current));
            assertThrows(IllegalStateException.class, target::layout);
            assertEquals(1, metadata.update("DELETE FROM mysql_meta.tables" + current));
            assertThrows(IllegalStateException.class, target::layout);
        }
    }

    @ParameterizedTest
    @CsvSource({
            "RANGE, partition_date,",
            "RANGE COLUMNS, created_at,",
            "RANGE COLUMNS, partition_date, sub0"
    })
    void rejectsUnexpectedPartitionDefinitions(String method, String expression, String subpartition) {
        try (var source = memoryDatabase()) {
            var metadata = mysqlMetadata(source);
            var target = new SystemAlertReceiptPartitions.Session(metadata);
            assertEquals(1, metadata.update("""
                    UPDATE mysql_meta.partitions
                    SET partition_method = ?, partition_expression = ?, subpartition_name = ?
                    WHERE partition_name = 'p20261221'
                    """, method, expression, subpartition));
            assertThrows(IllegalStateException.class, target::layout);
        }
    }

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
