package cn.aslight.workhub.mcp.db;

import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class AgentViewQueryTest {
    private final AgentViewPolicy policy = new AgentViewPolicy("agent_safe", "v2", List.of(
            new AgentViewPolicy.View("v_event", List.of("event_id", "status", "mobile_masked", "created_at"),
                    List.of("event_id", "status", "created_at"), List.of("created_at"))));

    @Test
    void buildsOneStatementUsingOnlyApprovedIdentifiersAndBoundParameters() {
        var query = AgentViewQuery.compile("""
                SeLeCt `event_id`, mobile_masked FROM agent_safe.v_event
                WHERE event_id >= 12 AND status = 'OK' AND created_at < '2026-12-31 23:59:59'
                ORDER BY created_at DESC LIMIT 200;
                """, policy, 101);
        assertEquals("SELECT `event_id`, CASE WHEN `mobile_masked` REGEXP '^1[3-9][0-9][*]{4}[0-9]{4}$'"
                + " THEN `mobile_masked` END AS `mobile_masked` FROM `agent_safe`.`v_event`"
                + " WHERE `event_id` >= ? AND `status` = ? AND `created_at` < ? ORDER BY `created_at` DESC LIMIT 101", query.sql());
        assertEquals(List.of(new BigDecimal("12"), "OK", "2026-12-31 23:59:59"), query.parameters());
        assertEquals("SELECT COUNT(*) AS total FROM `agent_safe`.`v_event` LIMIT 1",
                AgentViewQuery.compile("select count(*) as total from v_event limit 1", policy, 101).sql());
        assertTrue(AgentViewQuery.compile("select status from v_event", policy, 101).sql().endsWith("LIMIT 101"));
    }

    @Test
    void deniesUnexpectedTablesColumnsExpressionsAndUnsupportedSyntax() {
        for (String sql : List.of("", "SELECT * FROM v_event", "select event_id, event_id from v_event",
                "select mobile from v_event", "select event_id from event_record",
                "select event_id from original.v_event", "select event_id from v_event where mobile_masked = '1'",
                "select event_id from v_event order by status", "select max(event_id) from v_event",
                "select status AS code from v_event", "select event_id from v_event where status = ?",
                "select event_id from v_event limit -1", "select event_id from v_event; show tables",
                "select event_id from v_event where event_id = 1 or status = 'OK'",
                "select status from v_event /* not supported */", "show tables", "select count(*) from v_event order by created_at",
                "select status from v_event where status = '" + "a".repeat(257) + "'")) {
            assertThrows(IllegalArgumentException.class, () -> AgentViewQuery.compile(sql, policy, 101), sql);
        }
    }

    @Test
    void refusesInvalidApprovalManifests() {
        for (String column : List.of("acct_name", "id_no", "agent_ident_no", "card_no_digest", "phoneCipher",
                "customerPhoneHash", "password", "remark", "request_body", "row.value", "*", "status,customer",
                "raw_masked", "cookie_masked", "fail_msg", "request_params", "headers", "notify_content")) {
            assertThrows(IllegalArgumentException.class,
                    () -> new AgentViewPolicy.View("v_test", List.of(column), null, null), column);
        }
        assertThrows(IllegalArgumentException.class, () -> new AgentViewPolicy.View("v_test",
                List.of("status"), List.of("other"), null));
        assertThrows(IllegalArgumentException.class, () -> new AgentViewPolicy.View("v_test",
                List.of("id_no_masked"), List.of("id_no_masked"), null));
        assertThrows(IllegalArgumentException.class, () -> new AgentViewPolicy.View("v_test",
                List.of("acct_name_masked"), null, List.of("acct_name_masked")));
        assertThrows(IllegalArgumentException.class, () -> new AgentViewPolicy("bad.schema", "v2", policy.views()));
    }
}
