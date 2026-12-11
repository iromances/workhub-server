package cn.aslight.workhub.maintenance;

import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.core.internal.parser.ParsingContext;
import org.flywaydb.core.internal.resource.StringResource;
import org.flywaydb.database.mysql.MySQLParser;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import static org.junit.jupiter.api.Assertions.*;

/** REQ-20763a6c：续读位置列只能追加在表尾（记录按列位置映射），迁移不改任何数据。 */
class SystemAlertCollectionResumePointMigrationTest {
    @Test void appendsNullableResumePointColumnAsSingleStatement() throws Exception {
        String sql;
        try (var input = getClass().getResourceAsStream("/db/schema/mysql/V20261211_001500__system_alert_collection_resume_point.sql")) {
            sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        var parser = new MySQLParser(new FluentConfiguration().placeholderReplacement(false), new ParsingContext());
        var statements = new ArrayList<String>();
        try (var it = parser.parse(new StringResource(sql))) { while (it.hasNext()) statements.add(it.next().getSql()); }
        assertEquals(1, statements.size());
        // 解析器会把前置行注释并入语句，仅断言语句体。
        var alter = statements.getFirst();
        assertTrue(alter.contains("ALTER TABLE ops_system_alert_collection_state"));
        assertTrue(alter.contains("ADD COLUMN read_down_to DATETIME(6) NULL"));
        assertFalse(alter.contains("AFTER"));
        assertFalse(sql.contains("DROP"));
        assertFalse(sql.contains("DELETE"));
        assertFalse(sql.contains("UPDATE"));
    }
}
