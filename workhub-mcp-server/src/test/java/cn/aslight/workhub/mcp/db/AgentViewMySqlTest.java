package cn.aslight.workhub.mcp.db;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** 仅对本机预置的隔离 MySQL 夹具执行只读验收。默认不连库，不创建账号或对象，不打印返回的值。 */
@EnabledIfSystemProperty(named = "workhub.test.agentMysqlPort", matches = "[0-9]{4,5}")
class AgentViewMySqlTest {
    private static final String SCHEMA = "agent_safe";
    private static final String VIEW = "v_card_binding_v1";
    private static final List<String> COLUMNS = List.of("serial_no", "acct_name_masked", "phone_masked",
            "id_no_masked", "card_no_masked");
    private static final AgentViewPolicy POLICY = new AgentViewPolicy(SCHEMA, "fixture-v1",
            List.of(new AgentViewPolicy.View(VIEW, COLUMNS, List.of("serial_no"), List.of("serial_no"))));

    @Test
    void verifyRealViewAndGeneratedSqlBeforeApplicationMasking() {
        int port = Integer.parseInt(System.getProperty("workhub.test.agentMysqlPort"));
        assertTrue(port >= 1024 && port <= 65535);
        String password = System.getenv("WORKHUB_AGENT_DB_FIXTURE");
        assertTrue(password != null && !password.isBlank(), "夹具查询账号未配置");
        try (var connection = DriverManager.getConnection(DatabaseDiagnosticService.jdbcUrl("127.0.0.1", port, SCHEMA),
                "wh_mask_fixture_reader", password)) {
            connection.setReadOnly(true);
            try (var statement = connection.createStatement()) {
                statement.setQueryTimeout(5);
                SQLException denied = assertThrows(SQLException.class, () ->
                        statement.executeQuery("SELECT serial_no FROM scf_self_payment.card_binding WHERE 1=0"));
                assertTrue(denied.getErrorCode() == 1142 || denied.getErrorCode() == 1143,
                        "未得到预期的 MySQL 基表权限拒绝");
                try (var row = statement.executeQuery("SELECT TABLE_TYPE FROM information_schema.TABLES "
                        + "WHERE TABLE_SCHEMA='agent_safe' AND TABLE_NAME='v_card_binding_v1'")) {
                    assertTrue(row.next() && "VIEW".equals(row.getString(1)) && !row.next());
                }
            }
            String sql = "SELECT " + String.join(",", COLUMNS) + " FROM " + SCHEMA + "." + VIEW
                    + " WHERE serial_no >= 'WH-FIXTURE-1' AND serial_no <= 'WH-FIXTURE-2' ORDER BY serial_no";
            verify(connection, sql, List.of());
            var compiled = AgentViewQuery.compile(sql, POLICY, 3);
            verify(connection, compiled.sql(), compiled.parameters());
        } catch (SQLException failure) {
            fail("MySQL 夹具验收失败，错误码 " + failure.getErrorCode());
        }
    }

    private void verify(Connection connection, String sql, List<Object> values) throws SQLException {
        try (var statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(5);
            statement.setMaxRows(3);
            for (int i = 0; i < values.size(); i++) statement.setObject(i + 1, values.get(i));
            try (var rows = statement.executeQuery()) {
                assertEquals(COLUMNS.size(), rows.getMetaData().getColumnCount());
                assertTrue(rows.next());
                var expected = List.of("WH-FIXTURE-1", "刘**", "138****5678", "110***********1234", "************8888");
                for (int i = 0; i < COLUMNS.size(); i++) {
                    assertTrue(expected.get(i).equals(rows.getString(i + 1)), "展示列不符合约定 " + COLUMNS.get(i));
                }
                assertTrue(rows.next() && "WH-FIXTURE-2".equals(rows.getString(1)));
                for (int i = 2; i <= COLUMNS.size(); i++) assertTrue(rows.getObject(i) == null, "脏数据未在库内拦截");
                assertFalse(rows.next());
            }
        }
    }
}
