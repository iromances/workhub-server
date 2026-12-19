package cn.aslight.workhub.service.system;

import cn.aslight.workhub.model.auth.MenuNodeResponse;
import cn.aslight.workhub.model.system.SysPermissionEntity;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static cn.aslight.workhub.service.system.PermissionTestSchema.BUTTON;
import static cn.aslight.workhub.service.system.PermissionTestSchema.DIR;
import static cn.aslight.workhub.service.system.PermissionTestSchema.MENU;
import static cn.aslight.workhub.service.system.PermissionTestSchema.intColumn;
import static cn.aslight.workhub.service.system.PermissionTestSchema.stringColumn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REQ-16c4487d T-02：迁移脚本在 H2（MODE=MySQL）下的验收——输入是运行库快照加上 REQ-7d8d38e3 迁移后的状态，
 * 核对目录与菜单节点、侧边栏顺序、授权补齐和数据部分的可重复性。不新增表、不改结构、不触碰其他表。
 * 真实 MySQL 上的执行由发布时的 Flyway 完成；本测试保证迁移文本被改动后数据逻辑不悄悄走样。
 */
class AgentTeamMenuMigrationTest {
    private static final String MIGRATION =
            "../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261219_200000__agent_team_menu.sql";

    private Connection keepAlive;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=5000");
        keepAlive = source.getConnection();
        jdbc = new JdbcTemplate(source);
        PermissionTestSchema.createPreMigrationSchema(jdbc);
        PermissionTestSchema.loadSnapshot(jdbc);
        // 上一轮迁移先执行：本迁移的输入是它之后的状态
        PermissionTestSchema.applyStructure(jdbc);
        PermissionTestSchema.applyData(jdbc);
        // 与迁移无关的表放几行哨兵，迁移前后行数必须一致
        jdbc.update("INSERT INTO sys_user (id, user_name, status, deleted) VALUES (1, 'alice', 'ACTIVE', 0), (2, 'bob', 'DISABLED', 0), (3, 'carol', 'ACTIVE', 1)");
        jdbc.update("INSERT INTO sys_user_role (user_id, role_id) VALUES (1, 1), (1, 17), (2, 19)");
        jdbc.update("INSERT INTO sys_login_log (id) VALUES (1)");
        jdbc.update("INSERT INTO sys_operation_log (id) VALUES (1), (2)");
    }

    @AfterEach
    void close() throws Exception {
        keepAlive.close();
    }

    @Test
    void migrationAddsTheDirectoryAndMenuAndBackfillsGrantsAndIsRepeatable() {
        Map<Long, Set<String>> grantsBefore = PermissionTestSchema.grantsByRole(jdbc);
        List<String> agentChildrenBefore = childrenOf(jdbc, "agent:view");
        Map<String, Integer> untouchedBefore = untouchedCounts();
        int tableCount = tableCount();
        assertEquals(Set.of(1L, 19L, 20L, 22L), rolesHaving(grantsBefore, "agent:view"), "快照里拥有数字员工的角色");

        var statements = PermissionTestSchema.statements(MIGRATION);
        assertEquals(5, statements.size(), "两条权限点插入、一条改挂、两条授权补齐");
        for (String statement : statements) {
            assertFalse(changesStructure(statement), statement);
            assertFalse(statement.toUpperCase(Locale.ROOT).contains("DELETE "), statement);
        }
        statements.forEach(jdbc::execute);

        // 结构与无关数据：表数量不变，其他表的行数不变
        assertEquals(tableCount, tableCount(), "迁移不新增表");
        assertEquals(untouchedBefore, untouchedCounts(), "其他表的行数不变");

        // 权限点：目录 5、菜单 25、按钮 95，全部内置
        assertEquals(125, jdbc.queryForObject("SELECT COUNT(*) FROM sys_permission", Integer.class));
        assertEquals(Map.of("DIR", 5, "MENU", 25, "BUTTON", 95), PermissionTestSchema.countsByType(jdbc));
        assertEquals(125, jdbc.queryForObject("SELECT COUNT(*) FROM sys_permission WHERE built_in = 1", Integer.class));

        // 侧边栏顺序：目录「Agent团队」占数字员工原来的位置，数字员工排在组织关系前面
        assertEquals(List.of("dashboard:view", "agent-team:view", "intake:view", "ops:view", "work-item:view", "project:view", "system:view"),
                roots(jdbc));
        assertEquals(List.of("agent:view", "agent:org:view"), childrenOf(jdbc, "agent-team:view"));

        Map<String, Object> directory = PermissionTestSchema.permission(jdbc, "agent-team:view");
        assertEquals(DIR, stringColumn(directory, "permission_type"));
        assertEquals("Agent团队", stringColumn(directory, "permission_name"));
        assertNull(stringColumn(directory, "route_path"), "目录没有路由");
        assertEquals(15, intColumn(directory, "sort_order"));

        Map<String, Object> agent = PermissionTestSchema.permission(jdbc, "agent:view");
        assertEquals(MENU, stringColumn(agent, "permission_type"), "数字员工仍是菜单");
        assertEquals("数字员工", stringColumn(agent, "permission_name"));
        assertEquals("/agents", stringColumn(agent, "route_path"));
        assertEquals("agent-team:view", stringColumn(agent, "parent_code"), "数字员工挂到目录下");
        assertEquals(11, intColumn(agent, "sort_order"));
        assertEquals(agentChildrenBefore, childrenOf(jdbc, "agent:view"), "数字员工下面的按钮不变");

        Map<String, Object> organization = PermissionTestSchema.permission(jdbc, "agent:org:view");
        assertEquals(MENU, stringColumn(organization, "permission_type"));
        assertEquals("组织关系", stringColumn(organization, "permission_name"));
        assertEquals("/agents/organization", stringColumn(organization, "route_path"));
        assertEquals("agent-team:view", stringColumn(organization, "parent_code"));
        assertEquals(12, intColumn(organization, "sort_order"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM sys_permission WHERE permission_code = 'agent:org:view' AND visible = 1", Integer.class),
                "组织关系进侧边栏");
        assertEquals(List.of("work-item:view"),
                jdbc.queryForList("SELECT permission_code FROM sys_permission WHERE visible = 0", String.class), "不进侧边栏的仍只有工作项");
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM sys_permission WHERE permission_type <> 'MENU' AND route_path IS NOT NULL", Integer.class),
                "目录和按钮没有路由");

        // 授权补齐：拥有数字员工的角色都得到目录与组织关系，没有角色失去原有编码，其余角色不变
        Map<Long, Set<String>> expected = new LinkedHashMap<>();
        grantsBefore.forEach((roleId, codes) -> expected.put(roleId, new LinkedHashSet<>(codes)));
        for (long roleId : new long[]{1L, 19L, 20L, 22L}) {
            expected.get(roleId).addAll(List.of("agent-team:view", "agent:org:view"));
        }
        Map<Long, Set<String>> grantsAfter = PermissionTestSchema.grantsByRole(jdbc);
        assertEquals(expected.keySet(), grantsAfter.keySet());
        expected.forEach((roleId, codes) -> {
            assertTrue(codes.containsAll(grantsBefore.get(roleId)), "角色 " + roleId + " 不能失去原有编码");
            assertEquals(codes, grantsAfter.get(roleId), "角色 " + roleId + " 的授权");
        });
        assertEquals(125, grantsAfter.get(1L).size(), "超级管理员拥有全部权限点");

        // 菜单树：拥有两个菜单的账号看到目录及两个子菜单；只拥有数字员工的账号目录下只有数字员工；都没有时目录不出现
        List<MenuNodeResponse> both = PermissionRules.buildMenus(menuNodes(jdbc), Set.of("agent:view", "agent:org:view"));
        assertEquals(List.of("agent-team:view"), keys(both));
        assertEquals("Agent团队", both.getFirst().label());
        assertNull(both.getFirst().path(), "目录没有路由");
        assertEquals(List.of("agent:view", "agent:org:view"), keys(both.getFirst().children()));
        assertEquals("数字员工", both.getFirst().children().get(0).label());
        assertEquals("/agents", both.getFirst().children().get(0).path());
        assertEquals("组织关系", both.getFirst().children().get(1).label());
        assertEquals("/agents/organization", both.getFirst().children().get(1).path());

        List<MenuNodeResponse> agentsOnly = PermissionRules.buildMenus(menuNodes(jdbc), Set.of("agent:view"));
        assertEquals(List.of("agent-team:view"), keys(agentsOnly));
        assertEquals(List.of("agent:view"), keys(agentsOnly.getFirst().children()));

        assertEquals(List.of(), PermissionRules.buildMenus(menuNodes(jdbc), Set.of()), "没有授权时没有菜单");

        Set<String> everything = new LinkedHashSet<>(
                jdbc.queryForList("SELECT permission_code FROM sys_permission WHERE enabled = 1", String.class));
        assertEquals(List.of("dashboard:view", "agent-team:view", "intake:view", "ops:view", "project:view", "system:view"),
                keys(PermissionRules.buildMenus(menuNodes(jdbc), everything)), "超级管理员的侧边栏其余部分不变");

        // 重复执行：结果一致
        var firstRun = PermissionTestSchema.fullState(jdbc);
        PermissionTestSchema.statements(MIGRATION).forEach(jdbc::execute);
        assertEquals(firstRun, PermissionTestSchema.fullState(jdbc));
    }

    @Test
    void migrationGrantsNothingWhenAgentViewIsAbsent() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=5000");
        try (Connection connection = source.getConnection()) {
            JdbcTemplate fresh = new JdbcTemplate(source);
            PermissionTestSchema.createPreMigrationSchema(fresh);
            PermissionTestSchema.applyStructure(fresh);
            fresh.update("INSERT INTO sys_permission (permission_code, permission_name, permission_type, parent_code, route_path, sort_order) "
                    + "VALUES ('dashboard:view', '工作台', 'MENU', NULL, '/dashboard', 10)");
            fresh.update("INSERT INTO sys_role (id, role_code, role_name) VALUES (9, 'VIEWER', '只读'), (1, 'SUPER_ADMIN', '超级管理员')");
            fresh.update("INSERT INTO sys_role_permission (role_id, permission_code) VALUES (9, 'dashboard:view')");

            PermissionTestSchema.statements(MIGRATION).forEach(fresh::execute);
            PermissionTestSchema.statements(MIGRATION).forEach(fresh::execute);

            assertEquals(Map.of("DIR", 1, "MENU", 2), PermissionTestSchema.countsByType(fresh),
                    "输入里没有的节点不会被凭空创建，只多出目录与组织关系");
            assertEquals(3, fresh.queryForObject("SELECT COUNT(*) FROM sys_permission", Integer.class));
            assertEquals(Map.of(9L, Set.of("dashboard:view"), 1L, Set.of("agent-team:view", "agent:org:view")),
                    PermissionTestSchema.grantsByRole(fresh), "没有数字员工的授权时不产生多余授权，超级管理员仍拿到两个新节点");
            assertEquals(List.of("dashboard:view", "agent-team:view"), roots(fresh));
            assertEquals(List.of("agent:org:view"), childrenOf(fresh, "agent-team:view"), "没有数字员工时目录下只有组织关系");
        }
    }

    private static boolean changesStructure(String statement) {
        String head = statement.stripLeading().toUpperCase(Locale.ROOT);
        return head.startsWith("ALTER TABLE") || head.startsWith("CREATE TABLE") || head.startsWith("DROP");
    }

    private static Set<Long> rolesHaving(Map<Long, Set<String>> grants, String code) {
        Set<Long> roles = new LinkedHashSet<>();
        grants.forEach((roleId, codes) -> {
            if (codes.contains(code)) {
                roles.add(roleId);
            }
        });
        return roles;
    }

    /** 迁移后启用的目录与菜单节点，排序同 SysPermissionMapper.findMenuNodes。 */
    private static List<SysPermissionEntity> menuNodes(JdbcTemplate template) {
        return template.query("SELECT * FROM sys_permission WHERE permission_type IN ('DIR', 'MENU') AND enabled = 1 ORDER BY sort_order, id",
                (row, index) -> {
                    SysPermissionEntity entity = new SysPermissionEntity();
                    entity.setId(row.getLong("id"));
                    entity.setPermissionCode(row.getString("permission_code"));
                    entity.setPermissionName(row.getString("permission_name"));
                    entity.setPermissionType(row.getString("permission_type"));
                    entity.setParentCode(row.getString("parent_code"));
                    entity.setRoutePath(row.getString("route_path"));
                    entity.setSortOrder(row.getInt("sort_order"));
                    entity.setEnabled(true);
                    entity.setVisible(row.getBoolean("visible"));
                    return entity;
                });
    }

    private static List<String> keys(List<MenuNodeResponse> menus) {
        return menus.stream().map(MenuNodeResponse::key).toList();
    }

    private static List<String> roots(JdbcTemplate template) {
        return template.queryForList("SELECT permission_code FROM sys_permission WHERE parent_code IS NULL ORDER BY sort_order, id", String.class);
    }

    private static List<String> childrenOf(JdbcTemplate template, String parent) {
        return template.queryForList("SELECT permission_code FROM sys_permission WHERE parent_code = ? ORDER BY sort_order, id",
                String.class, parent);
    }

    private Map<String, Integer> untouchedCounts() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String table : List.of("sys_role", "sys_user", "sys_user_role", "sys_login_log", "sys_operation_log")) {
            counts.put(table, jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class));
        }
        return counts;
    }

    private int tableCount() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.tables", Integer.class);
    }
}
