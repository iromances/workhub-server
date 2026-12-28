package cn.aslight.workhub.maintenance;

import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.core.internal.parser.ParsingContext;
import org.flywaydb.core.internal.resolver.ChecksumCalculator;
import org.flywaydb.core.internal.resource.StringResource;
import org.flywaydb.database.mysql.MySQLParser;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import static org.junit.jupiter.api.Assertions.*;

class SystemAlertReceiptPartitionMigrationTest {
    @Test
    void deployedReceiptMigrationsRemainAvailableWithOriginalChecksums() throws Exception {
        assertMigrationChecksum("V20261227_223000__alert_receipt_retention_index.sql", -1856712567);
        assertMigrationChecksum("V20261227_233000__alert_receipt_partitions.sql", -1934265994);
    }

    private void assertMigrationChecksum(String file, int expected) throws Exception {
        try (var in = getClass().getResourceAsStream("/db/schema/mysql/" + file)) {
            assertNotNull(in, file);
            var sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(expected, ChecksumCalculator.calculate(new StringResource(sql)), file);
        }
    }

    @Test
    void partitionOnlyEmptyTableAndLeaveExistingReceiptsForPlannedMigration() throws Exception {
        String sql;
        try (var in = getClass().getResourceAsStream("/db/schema/mysql/V20261227_233000__alert_receipt_partitions.sql")) {
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        var parser = new MySQLParser(new FluentConfiguration().placeholderReplacement(false), new ParsingContext());
        var statements = new ArrayList<String>();
        try (var it = parser.parse(new StringResource(sql))) {
            while (it.hasNext()) statements.add(it.next().getSql());
        }
        assertEquals(8, statements.size());
        assertTrue(statements.getFirst().contains("NOT EXISTS (SELECT 1 FROM ops_system_alert_collection_page LIMIT 1)"));
        assertTrue(sql.contains("IF(@receipt_empty, CONCAT("));
        assertTrue(sql.contains("DEFAULT (DATE(to_time))"));
        assertTrue(sql.contains("PRIMARY KEY (id, partition_date)"));
        assertTrue(sql.contains("uk_alert_collection_page (window_id, page_number, partition_date)"));
        assertTrue(sql.contains("PARTITION BY RANGE COLUMNS(partition_date)"));
        assertFalse(sql.contains("DROP TABLE"));
        assertFalse(sql.contains("DROP PARTITION"));
        assertFalse(sql.contains("DELETE FROM"));
    }
}
