package cn.aslight.workhub.dao.system;

import cn.aslight.workhub.model.system.SysPermissionEntity;
import cn.aslight.workhub.model.system.SysRoleUserCount;
import cn.aslight.workhub.service.system.PermissionTestSchema;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.type.JdbcType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REQ-7d8d38e3 T-02：在迁移后的表结构上执行权限点与角色 Mapper 的真实语句。
 * 停用目录或菜单等于停用它的全部下级，鉴权加载与菜单读取都按这个口径过滤。
 */
class SysPermissionMapperTest {
    private SqlSession session;
    private SysPermissionMapper permissionMapper;
    private SysRoleMapper roleMapper;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() throws Exception {
        // DB_CLOSE_DELAY=-1 让内存库在连接关闭后仍然存在，建表与 Mapper 会话共用同一个库
        String url = "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=5000";
        var dataSource = new UnpooledDataSource("org.h2.Driver", url, "", "");
        jdbc = new JdbcTemplate(dataSource);
        PermissionTestSchema.createMigratedSchema(jdbc);
        seed();

        var config = new Configuration(new Environment("test", new org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory(), dataSource));
        config.setMapUnderscoreToCamelCase(true);
        config.setJdbcTypeForNull(JdbcType.NULL);
        config.addMapper(SysPermissionMapper.class);
        config.addMapper(SysRoleMapper.class);
        SqlSessionFactory factory = new SqlSessionFactoryBuilder().build(config);
        session = factory.openSession(true);
        permissionMapper = session.getMapper(SysPermissionMapper.class);
        roleMapper = session.getMapper(SysRoleMapper.class);
    }

    @AfterEach
    void close() throws Exception {
        session.close();
    }

    /** 一棵三层树加一个顶层菜单；角色 2 启用、角色 3 停用；角色 2 还有一条树外的历史授权。 */
    private void seed() {
        permission(1, "dashboard:view", "工作台", "MENU", null, "/dashboard", 10, 1, 1);
        permission(2, "ops:view", "运维", "DIR", null, null, 30, 1, 1);
        permission(3, "ops:monitor:view", "服务监测", "MENU", "ops:view", "/ops/monitors", 31, 1, 1);
        permission(4, "ops:monitor:create", "新增服务监测", "BUTTON", "ops:monitor:view", null, 51, 1, 1);
        permission(5, "ops:accounting:view", "业务监测", "MENU", "ops:view", "/ops/accounting", 33, 1, 1);
        permission(6, "system:view", "系统管理", "DIR", null, null, 50, 1, 1);
        permission(7, "system:role:view", "角色管理", "MENU", "system:view", "/system/roles", 54, 1, 1);
        permission(8, "system:role:create", "新增角色", "BUTTON", "system:role:view", null, 79, 1, 1);
        permission(9, "work-item:view", "工作项", "MENU", null, "/work-items", 40, 0, 1);
        jdbc.update("INSERT INTO sys_role (id, role_code, role_name, enabled, built_in) VALUES (1, 'SUPER_ADMIN', '超级管理员', 1, 1), "
                + "(2, 'VIEWER', '只读', 1, 0), (3, 'OLD', '已停用', 0, 0)");
        jdbc.update("INSERT INTO sys_user (id, user_name, status, deleted) VALUES (100, 'admin', 'ACTIVE', 0), (101, 'viewer', 'ACTIVE', 0), "
                + "(102, 'disabled', 'DISABLED', 0), (103, 'gone', 'ACTIVE', 1)");
        jdbc.update("INSERT INTO sys_user_role (user_id, role_id) VALUES (100, 1), (101, 2), (101, 3), (102, 2), (103, 2)");
        jdbc.update("INSERT INTO sys_role_permission (role_id, permission_code) VALUES (1, 'dashboard:view'), (1, 'ops:view'), (1, 'ops:monitor:view'), "
                + "(1, 'ops:monitor:create'), (1, 'ops:accounting:view'), (1, 'system:view'), (1, 'system:role:view'), (1, 'system:role:create'), "
                + "(1, 'work-item:view'), (2, 'ops:view'), (2, 'ops:monitor:view'), (2, 'legacy:removed:code'), (3, 'dashboard:view')");
    }

    private void permission(long id, String code, String name, String type, String parent, String route, int sort, int visible, int enabled) {
        jdbc.update("INSERT INTO sys_permission (id, permission_code, permission_name, permission_type, parent_code, route_path, sort_order, visible, enabled, remark) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, NULL)", id, code, name, type, parent, route, sort, visible, enabled);
    }

    @Test
    void treeQueryDefaultsToEnabledRowsOrderedBySortOrderThenId() {
        List<SysPermissionEntity> enabled = permissionMapper.findAll(false);
        assertEquals(List.of("dashboard:view", "ops:view", "ops:monitor:view", "ops:accounting:view", "work-item:view",
                "system:view", "ops:monitor:create", "system:role:view", "system:role:create"), enabled.stream().map(SysPermissionEntity::getPermissionCode).toList());
        assertEquals(9, permissionMapper.findAll(true).size());
        // 查询已按 sort_order, id 排好序：子节点在列表里保持相对顺序
        assertEquals(List.of("ops:monitor:view", "ops:accounting:view"),
                enabled.stream().filter(row -> "ops:view".equals(row.getParentCode())).map(SysPermissionEntity::getPermissionCode).toList());
        SysPermissionEntity workItem = enabled.stream().filter(row -> "work-item:view".equals(row.getPermissionCode())).findFirst().orElseThrow();
        assertFalse(workItem.getVisible(), "visible = 0 的菜单仍在全量树里，只是不进侧边栏");
        assertTrue(workItem.getBuiltIn());
        assertEquals(List.of("dashboard:view", "ops:view", "ops:monitor:view", "ops:accounting:view", "work-item:view",
                "system:view", "system:role:view"), permissionMapper.findMenuNodes().stream().map(SysPermissionEntity::getPermissionCode).toList());
    }

    @Test
    void disablingADirectoryOrMenuHidesItsDescendantsEverywhere() {
        assertEquals(List.of("ops:monitor:view", "ops:view"), permissionMapper.findPermissionCodesByUserId(101L),
                "停用角色的授权不下发：用户 101 的角色 3 不贡献权限码");
        assertEquals(List.of("dashboard:view", "ops:accounting:view", "ops:monitor:create", "ops:monitor:view", "ops:view",
                "system:role:create", "system:role:view", "system:view", "work-item:view"), permissionMapper.findPermissionCodesByUserId(100L));
        assertTrue(permissionMapper.findPermissionCodesByUserId(102L).contains("ops:monitor:view"), "账号状态不在权限码加载里过滤");

        permissionMapper.updateStatus("ops:view", false);

        assertEquals(List.of("dashboard:view", "work-item:view", "system:view", "system:role:view", "system:role:create"),
                permissionMapper.findAll(false).stream().map(SysPermissionEntity::getPermissionCode).toList(),
                "停用目录后它的菜单和按钮都不在启用树里");
        assertEquals(List.of("dashboard:view", "work-item:view", "system:view", "system:role:view"),
                permissionMapper.findMenuNodes().stream().map(SysPermissionEntity::getPermissionCode).toList());
        assertEquals(List.of(), permissionMapper.findPermissionCodesByUserId(101L), "停用目录等于停用全部下级：鉴权不再下发");
        assertFalse(permissionMapper.findPermissionCodesByUserId(100L).contains("ops:monitor:view"), "超级管理员同样拿不到停用节点的权限码");
        assertEquals(9, permissionMapper.findAll(true).size(), "带停用项的查询仍然返回整棵树");
        assertEquals(13, permissionMapper.findAllRoleGrants().size(), "授权行不因停用而删除");

        permissionMapper.updateStatus("ops:view", true);
        assertEquals(9, permissionMapper.findAll(false).size(), "重新启用后下级恢复");
        assertEquals(List.of("ops:monitor:view", "ops:view"), permissionMapper.findPermissionCodesByUserId(101L));
    }

    @Test
    void grantQueriesKeepOutOfTreeCodesWhereExpected() {
        Map<Long, List<String>> all = new java.util.LinkedHashMap<>();
        permissionMapper.findAllRoleGrants().forEach(row -> all.computeIfAbsent(row.getRoleId(), key -> new java.util.ArrayList<>()).add(row.getPermissionCode()));
        assertEquals(List.of("dashboard:view", "ops:accounting:view", "ops:monitor:create", "ops:monitor:view", "ops:view",
                "system:role:create", "system:role:view", "system:view", "work-item:view"), all.get(1L));
        assertEquals(List.of("legacy:removed:code", "ops:monitor:view", "ops:view"), permissionMapper.findRoleGrantCodes(2L),
                "角色全部授权包含树外的历史编码");
        assertEquals(List.of("ops:monitor:view", "ops:view"), permissionMapper.findPermissionCodesByRoleId(2L), "既有接口只返回启用的权限点");
        assertEquals(2, permissionMapper.countRoleGrants("dashboard:view"), "授权统计包含停用角色");
        assertEquals(1, permissionMapper.countRoleGrants("system:role:create"), "只有超管拥有");
        assertEquals(1, permissionMapper.countChildren("ops:monitor:view"));
        assertEquals(0, permissionMapper.countChildren("ops:monitor:create"));
    }

    @Test
    void grantRowsAreInsertedAndDeletedOneByOne() {
        permissionMapper.insertRolePermissions(2L, List.of("dashboard:view", "system:role:view"));
        assertEquals(List.of("dashboard:view", "legacy:removed:code", "ops:monitor:view", "ops:view", "system:role:view"),
                permissionMapper.findRoleGrantCodes(2L));
        // 裸 SqlSession 没有 Spring 的异常转译，唯一键冲突表现为 PersistenceException；线上经 Spring 转译为 DuplicateKeyException
        assertThrows(org.apache.ibatis.exceptions.PersistenceException.class, () -> permissionMapper.insertRolePermissions(2L, List.of("dashboard:view")));
        assertEquals(1, permissionMapper.deleteRolePermission(2L, "legacy:removed:code"));
        assertEquals(0, permissionMapper.deleteRolePermission(2L, "legacy:removed:code"));
        assertEquals(List.of("dashboard:view", "ops:monitor:view", "ops:view", "system:role:view"), permissionMapper.findRoleGrantCodes(2L));
    }

    @Test
    void maintenanceStatementsPersistEveryField() {
        SysPermissionEntity entity = new SysPermissionEntity();
        entity.setPermissionCode("ops:deploy:view");
        entity.setPermissionName("发布");
        entity.setPermissionType("MENU");
        entity.setParentCode("ops:view");
        entity.setRoutePath("/ops/deploy");
        entity.setSortOrder(32);
        entity.setEnabled(true);
        entity.setVisible(false);
        entity.setBuiltIn(false);
        entity.setRemark("页面新建");
        assertEquals(1, permissionMapper.insert(entity));
        assertTrue(entity.getId() > 0, "回填自增主键");
        SysPermissionEntity saved = permissionMapper.findByCode("ops:deploy:view");
        assertEquals("发布", saved.getPermissionName());
        assertEquals("ops:view", saved.getParentCode());
        assertEquals("/ops/deploy", saved.getRoutePath());
        assertEquals(32, saved.getSortOrder());
        assertEquals(Boolean.FALSE, saved.getVisible());
        assertEquals(false, saved.getBuiltIn());
        assertEquals("页面新建", saved.getRemark());

        saved.setPermissionName("发布管理");
        saved.setParentCode(null);
        saved.setRoutePath("/deployments");
        saved.setVisible(true);
        saved.setSortOrder(35);
        saved.setRemark(null);
        assertEquals(1, permissionMapper.update(saved));
        SysPermissionEntity updated = permissionMapper.findByCode("ops:deploy:view");
        assertEquals("发布管理", updated.getPermissionName());
        assertNull(updated.getParentCode());
        assertNull(updated.getRemark());
        assertEquals("/deployments", updated.getRoutePath());
        assertEquals(35, updated.getSortOrder());
        assertEquals(Boolean.TRUE, updated.getVisible());
        assertEquals(Boolean.FALSE, updated.getBuiltIn(), "更新不会改动内置标记");
        assertEquals("MENU", updated.getPermissionType(), "更新不会改动类型");

        assertEquals(1, permissionMapper.updateSortOrder("ops:deploy:view", 36));
        assertEquals(36, permissionMapper.findByCode("ops:deploy:view").getSortOrder());
        assertEquals(1, permissionMapper.updateStatus("ops:deploy:view", false));
        assertEquals(Boolean.FALSE, permissionMapper.findByCode("ops:deploy:view").getEnabled());
        assertFalse(permissionMapper.findAll(false).stream().anyMatch(row -> "ops:deploy:view".equals(row.getPermissionCode())));

        assertEquals(1, permissionMapper.deleteByCode("ops:deploy:view"));
        assertNull(permissionMapper.findByCode("ops:deploy:view"));
    }

    @Test
    void roleMapperLocksTheRowAndCountsOnlyActiveUsers() {
        assertEquals("VIEWER", roleMapper.findByIdForUpdate(2L).getRoleCode());
        assertNull(roleMapper.findByIdForUpdate(99L));

        Map<Long, Integer> counts = new java.util.LinkedHashMap<>();
        for (SysRoleUserCount count : roleMapper.countActiveUsersByRole()) {
            counts.put(count.getRoleId(), count.getUserCount());
        }
        assertEquals(Map.of(1L, 1, 2L, 1, 3L, 1), counts, "停用账号和已删除账号不计入；角色是否启用不影响计数");
    }

    @Test
    void duplicateCodeIsRejectedByTheUniqueKey() {
        SysPermissionEntity entity = new SysPermissionEntity();
        entity.setPermissionCode("dashboard:view");
        entity.setPermissionName("重复");
        entity.setPermissionType("MENU");
        entity.setRoutePath("/duplicate");
        entity.setSortOrder(10);
        entity.setEnabled(true);
        entity.setVisible(true);
        entity.setBuiltIn(false);
        assertThrows(org.apache.ibatis.exceptions.PersistenceException.class, () -> permissionMapper.insert(entity));
    }
}
