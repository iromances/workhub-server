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
 * REQ-2f35ccc2：数字员工组织关系与组织任务两张新表。只有两条建表语句，显式声明字符集，
 * 关系的唯一键是上级、下属、业务线三列，任务的轮次唯一；不碰任何既有表。
 */
class AgentOrgRelationMigrationTest {
    private static final String MIGRATION = "/db/schema/mysql/V20261218_200000__agent_org_relation.sql";

    @Test
    void createsOnlyTheTwoNewTablesWithUniqueKeysAndCharset() throws Exception {
        String sql;
        try (var input = getClass().getResourceAsStream(MIGRATION)) {
            sql = new String(input.readAllBytes(), StandardCharsets.UTF_8);
        }
        var parser = new MySQLParser(new FluentConfiguration().placeholderReplacement(false), new ParsingContext());
        List<String> statements = new ArrayList<>();
        try (var it = parser.parse(new StringResource(sql))) { while (it.hasNext()) statements.add(it.next().getSql()); }
        assertEquals(2, statements.size());
        // 解析结果保留注释行，核对可执行语句前先去掉。
        String normalized = statements.stream().map(statement -> statement.replaceAll("--[^\\n]*", ""))
                .reduce("", (left, right) -> left + right).replaceAll("\\s+", " ");
        assertTrue(normalized.contains("CREATE TABLE pm_agent_org_relation ("), normalized);
        assertTrue(normalized.contains("UNIQUE KEY uk_agent_org_relation (superior_agent_id, subordinate_agent_id, line_code)"), normalized);
        assertTrue(normalized.contains("line_code VARCHAR(32) NOT NULL DEFAULT ''"), normalized);
        assertTrue(normalized.contains("CREATE TABLE pm_agent_org_task ("), normalized);
        assertTrue(normalized.contains("UNIQUE KEY uk_agent_org_task_run (run_id)"), normalized);
        assertEquals(2, normalized.split("ENGINE=InnoDB DEFAULT CHARSET=utf8mb4", -1).length - 1, normalized);
        for (String forbidden : List.of("DROP ", "MODIFY ", "CHANGE ", "RENAME ", "DELETE FROM", "INSERT INTO", "UPDATE ",
                "TRUNCATE", "ALTER TABLE")) {
            assertFalse(normalized.toUpperCase().contains(forbidden), forbidden);
        }
        for (String untouched : List.of("pm_agent_definition", "pm_agent_conversation", "pm_agent_run", "pm_collab_team")) {
            assertFalse(normalized.contains(untouched), untouched);
        }
    }
}
