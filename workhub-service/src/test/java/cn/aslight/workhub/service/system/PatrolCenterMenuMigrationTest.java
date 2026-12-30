package cn.aslight.workhub.service.system;

import cn.aslight.workhub.model.auth.MenuNodeResponse;
import cn.aslight.workhub.model.system.SysPermissionEntity;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static cn.aslight.workhub.service.system.PermissionTestSchema.MENU;
import static cn.aslight.workhub.service.system.PermissionTestSchema.intColumn;
import static cn.aslight.workhub.service.system.PermissionTestSchema.stringColumn;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REQ-8537152e v1.16 T-32：巡检中心菜单迁移在 H2（MODE=MySQL）下的验收。输入是运行库快照加上权限矩阵迁移、
 * Agent团队目录迁移、v1.4 四个巡检菜单迁移之后的状态，核对菜单节点、侧边栏顺序、授权补齐和数据部分的可重复性（AC-76、AC-80）。
 * 真实 MySQL 上的执行由发布时的 Flyway 完成；本测试保证迁移文本被改动后数据逻辑不悄悄走样。
 */
class PatrolCenterMenuMigrationTest {
    private static final String AGENT_TEAM =
            "../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261219_200000__agent_team_menu.sql";
    private static final String PATROL_MENUS =
            "../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261219_210000__patrol_agent_team_menus.sql";
    private static final String MIGRATION =
            "../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261221_120000__patrol_center_menu.sql";
    private static final String CENTER = "agent:patrol-center:view";
    private static final List<String> PREVIOUS_CHILDREN = List.of(
            "agent:view", "agent:org:view", "agent:oncall:view", "agent:notify-policy:view",
            "agent:signal-incident:view", "agent:signal-config:view");
    private static final List<String> ROOTS = List.of(
            "dashboard:view", "agent-team:view", "intake:view", "ops:view", "work-item:view", "project:view", "system:view");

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
        PermissionTestSchema.applyStructure(jdbc);
        PermissionTestSchema.applyData(jdbc);
        // 目录「Agent团队」与 v1.4 的四个巡检菜单先建好：本迁移的输入是它们之后的状态
        PermissionTestSchema.statements(AGENT_TEAM).forEach(jdbc::execute);
        PermissionTestSchema.statements(PATROL_MENUS).forEach(jdbc::execute);
        // 与迁移无关的表放几行哨兵，迁移前后行数必须一致
        jdbc.update("INSERT INTO sys_user (id, user_name, status, deleted) VALUES (1, 'alice', 'ACTIVE', 0), (2, 'bob', 'DISABLED', 0)");
        jdbc.update("INSERT INTO sys_user_role (user_id, role_id) VALUES (1, 17), (2, 19)");
        jdbc.update("INSERT INTO sys_login_log (id) VALUES (1)");
        jdbc.update("INSERT INTO sys_operation_log (id) VALUES (1), (2)");
    }

    @AfterEach
    void close() throws Exception {
        keepAlive.close();
    }

    @Test
    void migrationAddsPatrolCenterLastUnderTheAgentTeamAndBackfillsGrantsAndIsRepeatable() {
        Map<Long, Set<String>> grantsBefore = PermissionTestSchema.grantsByRole(jdbc);
        Set<Long> ticketViewers = rolesHaving(grantsBefore, "demand:ticket:view");
        Map<String, Integer> untouchedBefore = untouchedCounts();
        int tableCount = tableCount();
        int permissionsBefore = jdbc.queryForObject("SELECT COUNT(*) FROM sys_permission", Integer.class);
        assertFalse(ticketViewers.isEmpty(), "快照里有拥有工单中心查看权限的角色");
        assertTrue(ticketViewers.contains(1L), "超级管理员拥有工单中心查看权限");
        assertEquals(PREVIOUS_CHILDREN, childrenOf(jdbc, "agent-team:view"), "迁移前 Agent团队下是原来的六个菜单");

        var statements = PermissionTestSchema.statements(MIGRATION);
        assertEquals(3, statements.size(), "一条权限点插入、超管授权、授权补齐");
        for (String statement : statements) {
            assertFalse(changesStructure(statement), statement);
            assertFalse(statement.toUpperCase(Locale.ROOT).contains("DELETE "), statement);
        }
        statements.forEach(jdbc::execute);

        // 结构与无关数据：表数量不变，其他表的行数不变
        assertEquals(tableCount, tableCount(), "迁移不新增表");
        assertEquals(untouchedBefore, untouchedCounts(), "其他表的行数不变");

        // 权限点：只多出一个菜单
        assertEquals(permissionsBefore + 1, jdbc.queryForObject("SELECT COUNT(*) FROM sys_permission", Integer.class));
        assertEquals(Map.of("DIR", 5, "MENU", 30, "BUTTON", 95), PermissionTestSchema.countsByType(jdbc));
        assertEquals(permissionsBefore + 1,
                jdbc.queryForObject("SELECT COUNT(*) FROM sys_permission WHERE built_in = 1", Integer.class), "全部内置");

        // 侧边栏顺序：巡检中心排在信号配置后面，其余目录不变
        assertEquals(ROOTS, roots(jdbc));
        assertEquals(agentTeamChildrenAfterMigration(), childrenOf(jdbc, "agent-team:view"));

        Map<String, Object> menu = PermissionTestSchema.permission(jdbc, CENTER);
        assertEquals(MENU, stringColumn(menu, "permission_type"));
        assertEquals("巡检中心", stringColumn(menu, "permission_name"));
        assertEquals("agent-team:view", stringColumn(menu, "parent_code"), "挂在 Agent团队下");
        assertEquals("/agents/patrol-center", stringColumn(menu, "route_path"));
        assertEquals(17, intColumn(menu, "sort_order"));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM sys_permission WHERE permission_code = ? AND visible = 1",
                Integer.class, CENTER), "进侧边栏");

        // 授权补齐：拥有工单中心查看权限的角色都得到巡检中心，没有角色失去原有编码，其余角色不变
        Map<Long, Set<String>> expected = new LinkedHashMap<>();
        grantsBefore.forEach((roleId, codes) -> expected.put(roleId, new LinkedHashSet<>(codes)));
        for (long roleId : ticketViewers) expected.get(roleId).add(CENTER);
        Map<Long, Set<String>> grantsAfter = PermissionTestSchema.grantsByRole(jdbc);
        assertEquals(expected.keySet(), grantsAfter.keySet());
        expected.forEach((roleId, codes) -> {
            assertTrue(codes.containsAll(grantsBefore.get(roleId)), "角色 " + roleId + " 不能失去原有编码");
            assertEquals(codes, grantsAfter.get(roleId), "角色 " + roleId + " 的授权");
        });
        assertEquals(permissionsBefore + 1, grantsAfter.get(1L).size(), "超级管理员拥有全部权限点");

        // 菜单树：原来只拥有工单中心查看权限的账号，迁移后它的授权里多了巡检中心，于是在 Agent团队下看到它；工单中心本身仍在需求管理下
        assertEquals(List.of("intake:view"),
                keys(PermissionRules.buildMenus(menuNodes(jdbc), Set.of("demand:ticket:view"))), "迁移前看不到 Agent团队目录");
        Set<String> ticketViewer = new LinkedHashSet<>(Set.of("demand:ticket:view"));
        ticketViewer.add(CENTER);
        List<MenuNodeResponse> menus = PermissionRules.buildMenus(menuNodes(jdbc), ticketViewer);
        assertEquals(List.of("agent-team:view", "intake:view"), keys(menus));
        assertEquals(List.of(CENTER), keys(menus.getFirst().children()));
        assertEquals("巡检中心", menus.getFirst().children().getFirst().label());
        assertEquals("/agents/patrol-center", menus.getFirst().children().getFirst().path());
        assertEquals(List.of("demand:ticket:view"), keys(menus.get(1).children()));

        // 重复执行：结果一致
        var firstRun = PermissionTestSchema.fullState(jdbc);
        PermissionTestSchema.statements(MIGRATION).forEach(jdbc::execute);
        assertEquals(firstRun, PermissionTestSchema.fullState(jdbc));
    }

    @Test
    void migrationGrantsOnlyTheSuperAdminWhenNobodyViewsTickets() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=5000");
        try (Connection connection = source.getConnection()) {
            JdbcTemplate fresh = new JdbcTemplate(source);
            PermissionTestSchema.createPreMigrationSchema(fresh);
            PermissionTestSchema.applyStructure(fresh);
            fresh.update("INSERT INTO sys_permission (permission_code, permission_name, permission_type, parent_code, route_path, sort_order) "
                    + "VALUES ('dashboard:view', '工作台', 'MENU', NULL, '/dashboard', 10), ('agent:view', '数字员工', 'MENU', NULL, '/agents', 10)");
            fresh.update("INSERT INTO sys_role (id, role_code, role_name) VALUES (9, 'VIEWER', '只读'), (1, 'SUPER_ADMIN', '超级管理员')");
            // 只能看数字员工的账号：拿到目录与组织关系，拿不到巡检中心
            fresh.update("INSERT INTO sys_role_permission (role_id, permission_code) VALUES (9, 'dashboard:view'), (9, 'agent:view')");

            PermissionTestSchema.statements(AGENT_TEAM).forEach(fresh::execute);
            PermissionTestSchema.statements(PATROL_MENUS).forEach(fresh::execute);
            PermissionTestSchema.statements(MIGRATION).forEach(fresh::execute);
            PermissionTestSchema.statements(MIGRATION).forEach(fresh::execute);

            assertEquals(Map.of("DIR", 1, "MENU", 8), PermissionTestSchema.countsByType(fresh), "只多出目录与八个菜单");
            assertEquals(Map.of(9L, Set.of("dashboard:view", "agent:view", "agent-team:view", "agent:org:view"),
                            1L, Set.of("agent-team:view", "agent:org:view", "agent:oncall:view", "agent:notify-policy:view",
                                    "agent:signal-incident:view", "agent:signal-config:view", CENTER)),
                    PermissionTestSchema.grantsByRole(fresh),
                    "没有工单中心授权的角色不拿到巡检中心，超级管理员仍拿到全部新节点");
            assertEquals(agentTeamChildrenAfterMigration(), childrenOf(fresh, "agent-team:view"));
        }
    }

    /** 迁移后 Agent团队下的菜单：原来的六个加上巡检中心。 */
    private static List<String> agentTeamChildrenAfterMigration() {
        List<String> children = new ArrayList<>(PREVIOUS_CHILDREN);
        children.add(CENTER);
        return children;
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
    @Test
    void movePatrolMenusToOpsOnlyAddsTheDirectoryToRolesAlreadyHoldingAPatrolPage() {
        PermissionTestSchema.statements(MIGRATION).forEach(jdbc::execute);
        String move = "../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261227_190000__move_patrol_menus_to_ops.sql";
        List<String> patrol = List.of("agent:oncall:view", "agent:notify-policy:view", "agent:signal-incident:view",
                "agent:signal-config:view", CENTER);
        var oldOps = new ArrayList<>(childrenOf(jdbc, "ops:view"));
        var oldPaths = jdbc.queryForList("SELECT permission_code, route_path FROM sys_permission ORDER BY id");
        // 仅持有巡检中心和仅持有工单的角色，不能通过运维目录相互放大权限。
        jdbc.update("INSERT INTO sys_role_permission (role_id, permission_code) VALUES (900, ?), (901, ?)",
                CENTER, "demand:ticket:view");
        var expected = PermissionTestSchema.grantsByRole(jdbc);
        expected.values().stream().filter(codes -> codes.stream().anyMatch(patrol::contains))
                .forEach(codes -> codes.add("ops:view"));

        PermissionTestSchema.statements(move).forEach(jdbc::execute);
        oldOps.addAll(patrol);
        assertEquals(oldOps, childrenOf(jdbc, "ops:view"));
        assertEquals(List.of("agent:view", "agent:org:view"), childrenOf(jdbc, "agent-team:view"));
        assertEquals(oldPaths, jdbc.queryForList("SELECT permission_code, route_path FROM sys_permission ORDER BY id"));
        assertEquals(expected, PermissionTestSchema.grantsByRole(jdbc));
        List<MenuNodeResponse> menus = PermissionRules.buildMenus(menuNodes(jdbc), new LinkedHashSet<>(patrol));
        assertEquals(List.of("ops:view"), keys(menus));
        assertEquals(patrol, keys(menus.getFirst().children()));
        assertTrue(PermissionRules.buildMenus(menuNodes(jdbc), Set.of("ops:view")).isEmpty());
        var state = PermissionTestSchema.fullState(jdbc);
        PermissionTestSchema.statements(move).forEach(jdbc::execute);
        assertEquals(state, PermissionTestSchema.fullState(jdbc));
    }

    @Test
    void ticketCenterKeepsLinksAndOnlyAddsTheDirectoryToViewers() throws Exception {
        var sql = PermissionTestSchema.statements("../workhub-bootstrap/src/main/resources/db/schema/mysql/V20261227_220000__ticket_center_ops.sql");
        var expected = PermissionTestSchema.grantsByRole(jdbc);
        expected.values().stream().filter(codes -> codes.contains("demand:ticket:view")).forEach(codes -> codes.add("ops:view"));
        sql.forEach(jdbc::execute);
        assertEquals(expected, PermissionTestSchema.grantsByRole(jdbc));
        var menus = PermissionRules.buildMenus(menuNodes(jdbc), Set.of("ops:view", "demand:ticket:view"));
        assertEquals(List.of("ops:view"), keys(menus));
        assertEquals(List.of("demand:ticket:view"), keys(menus.getFirst().children()));
        assertEquals("/demands/tickets", stringColumn(PermissionTestSchema.permission(jdbc, "demand:ticket:view"), "route_path"));
        var state = PermissionTestSchema.fullState(jdbc);
        sql.forEach(jdbc::execute);
        assertEquals(state, PermissionTestSchema.fullState(jdbc));
    }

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
