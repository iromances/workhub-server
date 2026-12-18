package cn.aslight.workhub.service.system;

import cn.aslight.workhub.model.auth.MenuNodeResponse;
import cn.aslight.workhub.model.system.SysPermissionEntity;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** REQ-7d8d38e3 T-03：侧边栏菜单树的构建规则与上级、下级闭包。 */
class PermissionRulesTest {

    @Test
    void menusFollowGrantedVisibleMenusUnderTheirDirectories() {
        List<MenuNodeResponse> menus = PermissionRules.buildMenus(migratedMenuNodes(), Set.of(
                "dashboard:view", "agent:view", "intake:view", "intake:record:view", "intake:board:view", "demand:ticket:view",
                "work-item:view", "ops:view", "ops:monitor:view"));

        assertEquals(List.of("dashboard:view", "agent:view", "intake:view", "ops:view"), keys(menus));
        assertEquals(List.of("intake:record:view", "intake:board:view", "demand:ticket:view"), keys(menus.get(2).children()));
        assertEquals("需求清单", menus.get(2).children().getFirst().label());
        assertEquals("/demands/list", menus.get(2).children().getFirst().path());
        assertEquals(null, menus.get(2).path(), "目录没有路由");
        assertEquals("/dashboard", menus.getFirst().path(), "顶层菜单直接返回");
        assertEquals(List.of("ops:monitor:view"), keys(menus.get(3).children()));
    }

    @Test
    void directoriesWithoutVisibleChildrenAreOmittedAndInvisibleMenusAreSkipped() {
        List<MenuNodeResponse> menus = PermissionRules.buildMenus(migratedMenuNodes(), Set.of(
                "dashboard:view", "intake:record:view", "work-item:view", "ops:view", "agent:view"));

        assertEquals(List.of("dashboard:view", "agent:view", "intake:view"), keys(menus), "运维目录没有可见子菜单，工作项不进侧边栏");
        assertEquals(List.of("intake:record:view"), keys(menus.get(2).children()));
        assertEquals(List.of(), PermissionRules.buildMenus(migratedMenuNodes(), Set.of()), "没有任何授权时为空数组");
        assertEquals(List.of("ops:view"), keys(PermissionRules.buildMenus(migratedMenuNodes(), Set.of("ops:view", "ops:monitor:view"))));
    }

    @Test
    void menuWhoseAncestorIsMissingIsLeftOut() {
        // 上级停用时节点表里没有它：需求清单不进菜单树，需求管理目录随之不出现
        List<SysPermissionEntity> nodes = new ArrayList<>(migratedMenuNodes().stream()
                .filter(node -> !"intake:view".equals(node.getPermissionCode())).toList());
        assertEquals(List.of("dashboard:view", "agent:view"),
                keys(PermissionRules.buildMenus(nodes, Set.of("dashboard:view", "agent:view", "intake:record:view"))));

        // 上级指向一个不存在的编码：同样不进树
        nodes = new ArrayList<>(migratedMenuNodes().stream().filter(node -> !"ops:view".equals(node.getPermissionCode())).toList());
        nodes.add(node("ops:orphan:view", "孤儿菜单", "MENU", "ops:missing", "/ops/orphan", 35, 1));
        assertEquals(List.of(), keys(PermissionRules.buildMenus(nodes, Set.of("ops:orphan:view"))));
    }

    @Test
    void buttonsNeverAppearAndNestedDirectoriesCollapseWhenEmpty() {
        List<SysPermissionEntity> nodes = new ArrayList<>(migratedMenuNodes());
        nodes.add(node("intake:record:detail", "详情", "BUTTON", "intake:record:view", null, 20, 1));
        nodes.add(node("report:view", "报表", "DIR", "ops:view", null, 34, 1));
        nodes.add(node("report:daily:view", "日报", "MENU", "report:view", "/ops/reports/daily", 10, 1));
        assertEquals(List.of("dashboard:view", "agent:view", "intake:view", "ops:view"),
                keys(PermissionRules.buildMenus(nodes, Set.of("dashboard:view", "agent:view", "intake:view", "intake:record:view",
                        "intake:record:detail", "ops:view", "report:daily:view"))));
        List<MenuNodeResponse> menus = PermissionRules.buildMenus(nodes, Set.of("ops:view", "report:view", "report:daily:view"));
        assertEquals("report:view", menus.getFirst().children().getFirst().key());
        assertEquals("report:daily:view", menus.getFirst().children().getFirst().children().getFirst().key());
    }

    @Test
    void closuresFollowParentChain() {
        var byCode = PermissionRules.index(migratedMenuNodesPlusButtons());

        assertEquals(Set.of("intake:record:detail", "intake:record:view", "intake:view"),
                PermissionRules.withAncestors(byCode, "intake:record:detail"));
        assertEquals(Set.of("system:view"), PermissionRules.withAncestors(byCode, "system:view"));
        assertEquals(Set.of("system:view", "system:role:view", "system:permission:view", "system:role:create", "system:role:assign-permission"),
                PermissionRules.withDescendants(byCode, "system:view"));
        assertEquals(Set.of("system:role:view", "system:role:create", "system:role:assign-permission"),
                PermissionRules.withDescendants(byCode, "system:role:view"));
        assertEquals(Set.of("intake:view", "intake:record:view", "intake:record:detail", "intake:board:view", "demand:ticket:view"),
                PermissionRules.withDescendants(byCode, "intake:view"));
        assertTrue(PermissionRules.isSelfOrDescendant(byCode, "system:view", "system:role:assign-permission"));
        assertTrue(PermissionRules.isSelfOrDescendant(byCode, "system:view", "system:view"));
        assertFalse(PermissionRules.isSelfOrDescendant(byCode, "system:role:view", "system:view"));
        assertTrue(PermissionManagementService.isProtected(byCode, "system:view"));
        assertTrue(PermissionManagementService.isProtected(byCode, "system:role:view"));
        assertTrue(PermissionManagementService.isProtected(byCode, "system:permission:view"));
        assertFalse(PermissionManagementService.isProtected(byCode, "system:role:assign-permission"), "入口的下级不受保护");
    }

    @Test
    void codeAndRouteFormatsMatchTheModel() {
        assertTrue(PermissionRules.isValidCode("system:user:reset-password"));
        assertTrue(PermissionRules.isValidCode("a:b"));
        assertFalse(PermissionRules.isValidCode("system:user:" + "a".repeat(130)));
        for (String invalid : List.of("System:View", "system", ":view", "system:view:", "system:view:ok extra", " system:view")) {
            assertFalse(PermissionRules.isValidCode(invalid), invalid);
        }
        assertTrue(PermissionRules.isValidRoute("/demands/list"));
        assertTrue(PermissionRules.isValidRoute("/system/ai-config"));
        assertFalse(PermissionRules.isValidRoute("demands"));
        assertFalse(PermissionRules.isValidRoute("/demands/list?x=1"));
        assertFalse(PermissionRules.isValidRoute("/demands list"));
        assertFalse(PermissionRules.isValidRoute("/" + "a".repeat(260)));
        assertEquals("DIR", PermissionRules.normalizeType("dir"));
        assertEquals(null, PermissionRules.normalizeType("API"));
    }

    private static List<String> keys(List<MenuNodeResponse> menus) {
        return menus.stream().map(MenuNodeResponse::key).toList();
    }

    /** 迁移后与侧边栏相关的目录与菜单节点，已按 sort_order, id 排序。 */
    static List<SysPermissionEntity> migratedMenuNodes() {
        return List.of(
                node("dashboard:view", "工作台", "MENU", null, "/dashboard", 10, 1),
                node("agent:view", "数字员工", "MENU", null, "/agents", 15, 1),
                node("intake:view", "需求管理", "DIR", null, null, 20, 1),
                node("intake:record:view", "需求清单", "MENU", "intake:view", "/demands/list", 20, 1),
                node("intake:board:view", "需求看板", "MENU", "intake:view", "/demands/board", 30, 1),
                node("demand:ticket:view", "工单中心", "MENU", "intake:view", "/demands/tickets", 45, 1),
                node("ops:view", "运维", "DIR", null, null, 30, 1),
                node("ops:monitor:view", "服务监测", "MENU", "ops:view", "/ops/monitors", 31, 1),
                node("work-item:view", "工作项", "MENU", null, "/work-items", 40, 0),
                node("system:view", "系统管理", "DIR", null, null, 50, 1),
                node("system:role:view", "角色管理", "MENU", "system:view", "/system/roles", 55, 1),
                node("system:permission:view", "权限管理", "MENU", "system:view", "/system/permissions", 54, 1));
    }

    static List<SysPermissionEntity> migratedMenuNodesPlusButtons() {
        List<SysPermissionEntity> nodes = new ArrayList<>(migratedMenuNodes());
        nodes.add(node("intake:record:detail", "详情", "BUTTON", "intake:record:view", null, 20, 1));
        nodes.add(node("system:role:create", "新增角色", "BUTTON", "system:role:view", null, 79, 1));
        nodes.add(node("system:role:assign-permission", "配置权限", "BUTTON", "system:role:view", null, 83, 1));
        return nodes;
    }

    static SysPermissionEntity node(String code, String name, String type, String parent, String route, int sortOrder, int visible) {
        SysPermissionEntity entity = new SysPermissionEntity();
        entity.setId((long) Math.abs(code.hashCode()));
        entity.setPermissionCode(code);
        entity.setPermissionName(name);
        entity.setPermissionType(type);
        entity.setParentCode(parent);
        entity.setRoutePath(route);
        entity.setSortOrder(sortOrder);
        entity.setEnabled(true);
        entity.setVisible(visible == 1);
        entity.setBuiltIn(true);
        return entity;
    }
}
