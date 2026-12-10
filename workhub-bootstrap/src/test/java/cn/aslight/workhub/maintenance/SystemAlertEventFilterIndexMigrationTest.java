package cn.aslight.workhub.maintenance;

import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.core.internal.parser.ParsingContext;
import org.flywaydb.core.internal.resource.StringResource;
import org.flywaydb.database.mysql.MySQLParser;
import org.junit.jupiter.api.Test;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import static org.junit.jupiter.api.Assertions.*;

class SystemAlertEventFilterIndexMigrationTest {
    @Test void addsCoveringIndexForDefaultDashboardFilter() throws Exception {
        String sql;
        try (var input = getClass().getResourceAsStream("/db/schema/mysql/V20261210_223000__add_ops_system_alert_event_filter_index.sql")) {
            sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        var parser = new MySQLParser(new FluentConfiguration().placeholderReplacement(false), new ParsingContext());
        var statements = new ArrayList<String>();
        try (var it = parser.parse(new StringResource(sql))) { while (it.hasNext()) statements.add(it.next().getSql()); }
        assertEquals(1, statements.size());
        assertTrue(statements.get(0).contains("ALTER TABLE `ops_system_alert_event`"));
        assertTrue(statements.get(0).contains("ADD KEY `idx_ops_system_alert_event_env_level_category_time` (`environment_code`, `log_level`, `event_category`, `occurred_at`)"));
        assertFalse(sql.contains("DROP"));
        assertFalse(sql.contains("DELETE"));
    }
}
