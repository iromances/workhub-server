package cn.aslight.workhub.service.ticket;

import cn.aslight.workhub.service.ai.AiUseCaseDefinitions;
import cn.aslight.workhub.service.ai.TestPromptTemplates;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/** 验证 V20261214_100000__iteration_tickets.sql 迁移结构、幂等权限初始化与 agent.chat.context v4 模板。 */
class IterationTicketMigrationTest {
    private static final Pattern PLACEHOLDER = Pattern.compile("\\$\\{([A-Za-z0-9_.-]+)}");

    @Test
    void agentChatContextV4MatchesWhitelistedVariablesAndGuidesCreateIssue() {
        String template = TestPromptTemplates.template(AiUseCaseDefinitions.AGENT_CHAT_CONTEXT);
        Set<String> vars = new LinkedHashSet<>();
        Matcher matcher = PLACEHOLDER.matcher(template);
        while (matcher.find()) {
            vars.add(matcher.group(1));
        }
        assertEquals(AiUseCaseDefinitions.require(AiUseCaseDefinitions.AGENT_CHAT_CONTEXT).allowedPromptVariables(), vars);
        assertTrue(template.contains("create_issue"), "模板应引导调用 create_issue");
        assertTrue(template.contains("list_issues"), "模板应引导调用 list_issues");
        assertTrue(template.contains("工单中心"), "模板应明确指向需求管理-工单中心");
        assertTrue(template.contains("已核实、未解决的 P0–P2 问题，会在本轮结束后自动在「需求管理 → 工单中心」建单"),
                "v2.2：模板应说明巡检报告里已核实、未解决的 P0–P2 问题自动建单");
        assertTrue(template.contains("introducer") && template.contains("repository_blame") && template.contains("search_intakes"),
                "v2.2：模板应引导填写问题引入人，并用 repository_blame 与 search_intakes 核实");
        assertFalse(template.contains("正式报告不会自动创建工单"), "v2.2 起巡检报告自动建单，旧说法应移除");
    }

    @Test
    void migrationSqlCreatesTablesAndGrantsPermissionsIdempotently() throws Exception {
        String sql = migrationSql();
        assertFalse(sql.toUpperCase().contains("DROP TABLE"), "迁移脚本不得包含删表语句");

        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        try (var conn = ds.getConnection()) {
            var jdbc = new JdbcTemplate(ds);
            createPermissionTables(jdbc);
            jdbc.execute("INSERT INTO sys_role VALUES (1, 'SUPER_ADMIN'), (2, 'SYSTEM_ADMIN'), (17, 'DEV')");
            jdbc.execute("INSERT INTO sys_role_permission VALUES (17, 'intake:record:view'), (17, 'intake:record:create')");

            runDdlAndPermissions(sql, jdbc);
            // 幂等重跑一次
            runDdlAndPermissions(sql, jdbc);

            assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM sys_permission WHERE permission_code LIKE 'demand:ticket:%'", Integer.class));
            assertEquals("工单中心", jdbc.queryForObject("SELECT permission_name FROM sys_permission WHERE permission_code = 'demand:ticket:view'", String.class));
            assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM sys_role_permission WHERE role_id = 1 AND permission_code LIKE 'demand:ticket:%'", Integer.class));
            // DEV 已有需求管理查看与需求录入：查看随需求管理菜单推导，新建与流转随需求录入推导
            assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM sys_role_permission WHERE role_id = 17 AND permission_code LIKE 'demand:ticket:%'", Integer.class));
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pm_iteration_ticket", Integer.class));
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pm_iteration_ticket WHERE system_name = 'workhub-server'", Integer.class));
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM pm_iteration_ticket_log", Integer.class));
            // v2.2：巡检发现次数、最近发现时间与问题引入人线索
            assertEquals(3, jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns WHERE table_name = 'pm_iteration_ticket'"
                    + " AND column_name IN ('occurrence_count', 'last_seen_at', 'introducer_json')", Integer.class));
            jdbc.update("INSERT INTO pm_iteration_ticket(ticket_no, title, business_line_code, created_by) VALUES ('TK-TEST-001', '默认值', 'BL000001', 'tester')");
            assertEquals(Integer.valueOf(1), jdbc.queryForObject("SELECT occurrence_count FROM pm_iteration_ticket WHERE ticket_no = 'TK-TEST-001'", Integer.class),
                    "occurrence_count 默认为 1");
        }
    }

    @Test
    void migrationGrantsTicketCenterMenuToDeveloperRoleWithoutInheritedDemandPermissions() throws Exception {
        // 2026-12-15 用户要求「菜单权限开放给开发角色」：DEV 即使没有需求管理相关权限，也明确拿到工单中心菜单（仅查看）
        String sql = migrationSql();
        var ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DATABASE_TO_LOWER=TRUE");
        try (var conn = ds.getConnection()) {
            var jdbc = new JdbcTemplate(ds);
            createPermissionTables(jdbc);
            jdbc.execute("INSERT INTO sys_role VALUES (17, 'DEV'), (18, 'DEMAND_HANDLER')");

            runDdlAndPermissions(sql, jdbc);
            runDdlAndPermissions(sql, jdbc);

            assertEquals(List.of("demand:ticket:view"),
                    jdbc.queryForList("SELECT permission_code FROM sys_role_permission WHERE role_id = 17 ORDER BY permission_code", String.class));
            assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM sys_role_permission WHERE role_id = 18", Integer.class));
        }
    }

    private static String migrationSql() throws Exception {
        Path migration = Path.of("..", "workhub-bootstrap", "src", "main", "resources", "db", "schema", "mysql",
                "V20261214_100000__iteration_tickets.sql");
        if (!Files.isRegularFile(migration)) {
            migration = Path.of("workhub-bootstrap", "src", "main", "resources", "db", "schema", "mysql",
                    "V20261214_100000__iteration_tickets.sql");
        }
        return Files.readString(migration);
    }

    private static void createPermissionTables(JdbcTemplate jdbc) {
        jdbc.execute("CREATE TABLE sys_permission (permission_code VARCHAR(128) PRIMARY KEY, permission_name VARCHAR(128), permission_type VARCHAR(32), parent_code VARCHAR(128), route_path VARCHAR(255), sort_order INT, enabled TINYINT, remark VARCHAR(255))");
        jdbc.execute("CREATE TABLE sys_role (id BIGINT PRIMARY KEY, role_code VARCHAR(64))");
        jdbc.execute("CREATE TABLE sys_role_permission (role_id BIGINT, permission_code VARCHAR(128))");
    }

    /** 执行迁移中除 MySQL 专有 SET @tpl / SHA2 外的所有建表与权限语句。 */
    private static void runDdlAndPermissions(String sql, JdbcTemplate jdbc) {
        String ddlAndPerms = sql.substring(0, sql.indexOf("-- agent.chat.context v4"));
        for (String stmt : ddlAndPerms.split(";")) {
            String trimmed = stmt.replaceAll("(?m)^--.*$", "").trim();
            if (!trimmed.isEmpty()) {
                jdbc.execute(trimmed);
            }
        }
    }
}
