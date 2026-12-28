package cn.aslight.workhub.maintenance;

import org.flywaydb.core.api.configuration.FluentConfiguration;
import org.flywaydb.core.internal.parser.ParsingContext;
import org.flywaydb.core.internal.resource.StringResource;
import org.flywaydb.database.mysql.MySQLParser;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * REQ-79894896：A2A 双向接入的迁移。九张 pm_a2a_ 新表与连接表的两列变更，每条语句都显式声明引擎与字符集，
 * 唯一键与 Design §3.2 一致；不删不改任何既有数据，既有表里只动 pm_collab_peer。
 */
class A2aMigrationTest {
    private static final String MIGRATION = "/db/schema/mysql/V20261224_120000__agent_a2a_access.sql";
    private static final String CHARSET = "ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin";
    private static final List<String> TABLES = List.of("pm_a2a_service", "pm_a2a_skill", "pm_a2a_credential",
            "pm_a2a_credential_service", "pm_a2a_task", "pm_a2a_slot", "pm_a2a_delegation_grant", "pm_a2a_delegation",
            "pm_a2a_event");

    @Test
    void createsNineNewTablesAndOnlyAddsTwoColumnsToThePeerTable() throws Exception {
        String sql;
        try (var input = getClass().getResourceAsStream(MIGRATION)) {
            sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        var parser = new MySQLParser(new FluentConfiguration().placeholderReplacement(false), new ParsingContext());
        List<String> statements = new ArrayList<>();
        try (var it = parser.parse(new StringResource(sql))) { while (it.hasNext()) statements.add(it.next().getSql()); }
        // 九条建表加一条变更。
        assertEquals(10, statements.size());
        // 解析结果保留注释行，核对可执行语句前先去掉。
        String normalized = statements.stream().map(statement -> statement.replaceAll("--[^\\n]*", ""))
                .reduce("", (left, right) -> left + right).replaceAll("\\s+", " ");
        for (String table : TABLES) assertTrue(normalized.contains("CREATE TABLE " + table + " ("), table);
        assertEquals(TABLES.size(), normalized.split("CREATE TABLE ", -1).length - 1, normalized);
        // 唯一键：服务按员工与按服务码各一个，任务按服务、凭据、消息号三列，任务的首轮运行唯一。
        assertTrue(normalized.contains("UNIQUE (agent_id), UNIQUE (service_code)"), normalized);
        assertTrue(normalized.contains("UNIQUE (service_id, skill_id)"), normalized);
        assertTrue(normalized.contains("UNIQUE (token_hash)"), normalized);
        assertTrue(normalized.contains("PRIMARY KEY (credential_id, service_id)"), normalized);
        assertTrue(normalized.contains("UNIQUE (service_id, credential_id, message_id), UNIQUE (run_id)"), normalized);
        assertTrue(normalized.contains("UNIQUE (peer_id, agent_id)"), normalized);
        // 每条建表与变更语句都声明引擎、字符集与排序规则。
        assertEquals(statements.size(), normalized.split(CHARSET, -1).length - 1, normalized);
        // 既有表只加两列，不给默认授权，不回填。
        assertTrue(normalized.contains("ALTER TABLE pm_collab_peer ADD COLUMN skills_json TEXT"), normalized);
        assertTrue(normalized.contains("ADD COLUMN delegation_enabled BOOLEAN NOT NULL DEFAULT FALSE"), normalized);
        assertEquals(1, normalized.split("pm_collab_peer", -1).length - 1, normalized);
        for (String forbidden : List.of("DROP ", "MODIFY ", "CHANGE ", "RENAME ", "DELETE FROM", "INSERT INTO", "UPDATE ",
                "TRUNCATE")) {
            assertFalse(normalized.toUpperCase().contains(forbidden), forbidden);
        }
        for (String untouched : List.of("pm_collab_team", "pm_collab_item", "pm_agent_run", "pm_agent_conversation")) {
            assertFalse(normalized.contains(untouched), untouched);
        }
    }
}
