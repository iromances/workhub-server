package cn.aslight.workhub.service.system;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Connection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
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
 * REQ-7d8d38e3 T-01：迁移脚本在 H2（MODE=MySQL）下以运行库快照为输入的验收——
 * 加列、存量菜单树对齐、授权补齐，数据部分可重复执行，不新增表、不触碰其他表。
 * 真实 MySQL 8.4 上的执行由发布时的 Flyway 完成；本测试保证迁移文本被改动后数据逻辑不悄悄走样。
 */
class PermissionMenuMatrixMigrationTest {
    private Connection keepAlive;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() throws Exception {
        var source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;LOCK_TIMEOUT=5000");
        keepAlive = source.getConnection();
        jdbc = new JdbcTemplate(source);
        PermissionTestSchema.createPreMigrationSchema(jdbc);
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
    void migrationAlignsTheTreeAndBackfillsGrantsAndIsRepeatable() {
        PermissionTestSchema.loadSnapshot(jdbc);
        Map<Long, Set<String>> grantsBefore = PermissionTestSchema.grantsByRole(jdbc);
        Map<String, Integer> untouchedBefore = untouchedCounts();
        int tableCount = tableCount();

        var statements = PermissionTestSchema.statements();
        assertEquals(16, statements.size(), "两条结构变更加十四条数据变更");
        assertEquals(2, statements.stream().filter(statement -> statement.startsWith("ALTER TABLE")).count());
        PermissionTestSchema.applyStructure(jdbc);
        PermissionTestSchema.applyData(jdbc);

        // 结构：只加两列，没有新增表
        assertEquals(tableCount, tableCount(), "迁移不新增表");
        assertEquals(untouchedBefore, untouchedCounts(), "其他表的行数不变");
        assertEquals(123, jdbc.queryForObject("SELECT COUNT(*) FROM sys_permission", Integer.class));

        // 存量对齐：目录 4、菜单 24、按钮 95
        assertEquals(Map.of("DIR", 4, "MENU", 24, "BUTTON", 95), PermissionTestSchema.countsByType(jdbc));
        for (String dir : List.of("intake:view", "project:view", "ops:view", "system:view")) {
            Map<String, Object> row = PermissionTestSchema.permission(jdbc, dir);
            assertEquals(DIR, stringColumn(row, "permission_type"), dir + " 应为目录");
            assertNull(stringColumn(row, "route_path"), dir + " 目录没有路由");
        }
        assertEquals("需求管理", stringColumn(PermissionTestSchema.permission(jdbc, "intake:view"), "permission_name"));
        assertEquals(20, intColumn(PermissionTestSchema.permission(jdbc, "intake:view"), "sort_order"));

        Map<String, Object> record = PermissionTestSchema.permission(jdbc, "intake:record:view");
        assertEquals("intake:view", stringColumn(record, "parent_code"));
        assertEquals("需求清单", stringColumn(record, "permission_name"));
        assertEquals("/demands/list", stringColumn(record, "route_path"));
        Map<String, Object> board = PermissionTestSchema.permission(jdbc, "intake:board:view");
        assertEquals(MENU, stringColumn(board, "permission_type"));
        assertEquals("intake:view", stringColumn(board, "parent_code"));
        assertEquals("/demands/board", stringColumn(board, "route_path"));
        assertEquals("需求看板", stringColumn(board, "permission_name"));
        assertEquals("intake:view", stringColumn(PermissionTestSchema.permission(jdbc, "demand:ticket:view"), "parent_code"),
                "菜单不再挂在菜单下");

        Map<String, Object> permissionEntry = PermissionTestSchema.permission(jdbc, "system:permission:view");
        assertEquals(MENU, stringColumn(permissionEntry, "permission_type"));
        assertEquals("权限管理", stringColumn(permissionEntry, "permission_name"));
        assertEquals("system:view", stringColumn(permissionEntry, "parent_code"));
        assertEquals("/system/permissions", stringColumn(permissionEntry, "route_path"));
        assertEquals(54, intColumn(permissionEntry, "sort_order"));
        Map<String, Object> permissionManage = PermissionTestSchema.permission(jdbc, "system:permission:manage");
        assertEquals("维护菜单与按钮", stringColumn(permissionManage, "permission_name"));
        assertEquals("system:permission:view", stringColumn(permissionManage, "parent_code"));
        assertEquals(BUTTON, stringColumn(permissionManage, "permission_type"));

        // 侧边栏顺序：与改造前一致，系统管理多出「权限管理」
        assertEquals(List.of("dashboard:view", "agent:view", "intake:view", "ops:view", "work-item:view", "project:view", "system:view"),
                jdbc.queryForList("SELECT permission_code FROM sys_permission WHERE parent_code IS NULL ORDER BY sort_order, id", String.class));
        assertEquals(List.of("intake:record:view", "intake:board:view", "demand:ticket:view"), childrenOf("intake:view"));
        assertEquals(List.of("ops:monitor:view", "ops:accounting:view", "ops:system-alert:view"), childrenOf("ops:view"),
                "运维下三个菜单的顺序与改造前的侧边栏一致");
        assertEquals(List.of("project:project:view", "project:business-line:view", "project:system:view", "project:developer:view", "payment:config:view"),
                childrenOf("project:view"));
        assertEquals(List.of("system:config:view", "system:ai-config:view", "system:user:view", "system:permission:view",
                        "system:role:view", "system:audit:view", "system:integration:view", "ops:job:view",
                        "ops:mcp-resource:view", "ops:function-call:view"),
                childrenOf("system:view"));
        assertEquals("数字员工", stringColumn(PermissionTestSchema.permission(jdbc, "agent:view"), "permission_name"));
        assertEquals("Job 管理", stringColumn(PermissionTestSchema.permission(jdbc, "ops:job:view"), "permission_name"));
        assertEquals("Function Call", stringColumn(PermissionTestSchema.permission(jdbc, "ops:function-call:view"), "permission_name"));

        // 新列：存量行都是内置、可见，只有工作项不进侧边栏
        assertEquals(123, jdbc.queryForObject("SELECT COUNT(*) FROM sys_permission WHERE built_in = 1", Integer.class));
        assertEquals(List.of("work-item:view"),
                jdbc.queryForList("SELECT permission_code FROM sys_permission WHERE visible = 0", String.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM sys_permission WHERE permission_type <> 'MENU' AND route_path IS NOT NULL", Integer.class),
                "目录和按钮没有路由");

        // 授权补齐：没有角色失去原有编码，新增的只有设计列出的那几项
        Map<Long, Set<String>> expected = new LinkedHashMap<>();
        grantsBefore.forEach((roleId, codes) -> expected.put(roleId, new LinkedHashSet<>(codes)));
        expected.get(1L).addAll(List.of("intake:view", "intake:board:view"));
        expected.get(2L).add("intake:view");
        for (long roleId : new long[]{17L, 19L, 22L}) {
            expected.get(roleId).addAll(List.of("intake:view", "intake:board:view"));
        }
        Map<Long, Set<String>> grantsAfter = PermissionTestSchema.grantsByRole(jdbc);
        assertEquals(expected.keySet(), grantsAfter.keySet());
        expected.forEach((roleId, codes) -> {
            assertTrue(codes.containsAll(grantsBefore.get(roleId)), "角色 " + roleId + " 不能失去原有编码");
            assertEquals(codes, grantsAfter.get(roleId), "角色 " + roleId + " 的授权");
        });
        assertEquals(123, grantsAfter.get(1L).size(), "超级管理员拥有全部权限点");
        assertFalse(grantsAfter.get(19L).contains("system:permission:view"), "只有查看角色权限的角色不自动获得权限管理");

        // 重复执行数据部分：结果一致
        var firstRun = PermissionTestSchema.fullState(jdbc);
        PermissionTestSchema.applyData(jdbc);
        assertEquals(firstRun, PermissionTestSchema.fullState(jdbc));
    }

    @Test
    void migrationGrantsNothingWhenSourceCodesAreAbsent() {
        jdbc.update("INSERT INTO sys_permission (permission_code, permission_name, permission_type, parent_code, route_path, sort_order) "
                + "VALUES ('dashboard:view', '工作台', 'MENU', NULL, '/dashboard', 10), ('system:role:view', '角色管理', 'MENU', NULL, '/system/roles', 54)");
        jdbc.update("INSERT INTO sys_role (id, role_code, role_name) VALUES (9, 'VIEWER', '只读'), (10, 'EMPTY', '空')");
        jdbc.update("INSERT INTO sys_role_permission (role_id, permission_code) VALUES (9, 'dashboard:view'), (9, 'system:role:view')");

        PermissionTestSchema.applyStructure(jdbc);
        PermissionTestSchema.applyData(jdbc);
        PermissionTestSchema.applyData(jdbc);

        assertEquals(Map.of("DIR", 1, "MENU", 3), PermissionTestSchema.countsByType(jdbc),
                "输入里没有的节点不会被凭空创建，只多出两个新节点");
        assertEquals(4, jdbc.queryForObject("SELECT COUNT(*) FROM sys_permission", Integer.class));
        assertEquals(Map.of(9L, Set.of("dashboard:view", "system:role:view")), PermissionTestSchema.grantsByRole(jdbc),
                "没有需求清单、配置角色权限的授权时不产生多余授权");
    }

    @Test
    void snapshotCodesAndRoutesSatisfyTheModelRules() {
        var snapshot = PermissionTestSchema.readSnapshot();
        for (PermissionTestSchema.PermissionRow row : snapshot.permissions()) {
            PermissionTestSchema.assertCodeSatisfiesRule(row.code());
            if (MENU.equals(row.type())) {
                assertTrue(row.route().matches("/[A-Za-z0-9_/-]*"), "菜单路由不符合规则：" + row.code());
            } else {
                assertNull(row.route(), "按钮没有路由：" + row.code());
            }
        }
    }

    private List<String> childrenOf(String parent) {
        return jdbc.queryForList("SELECT permission_code FROM sys_permission WHERE parent_code = ? ORDER BY sort_order, id",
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
