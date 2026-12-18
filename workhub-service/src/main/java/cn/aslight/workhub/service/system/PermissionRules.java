package cn.aslight.workhub.service.system;

import cn.aslight.workhub.model.auth.MenuNodeResponse;
import cn.aslight.workhub.model.system.SysPermissionEntity;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 权限树的纯函数：编码与路由格式、上级与下级的闭包、权限树与菜单树的构建。
 */
final class PermissionRules {
    static final String DIR = "DIR";
    static final String MENU = "MENU";
    static final String BUTTON = "BUTTON";
    static final int MAX_CODE_LENGTH = 128;
    static final int MAX_ROUTE_LENGTH = 255;
    static final Pattern CODE = Pattern.compile("[a-z0-9][a-z0-9-]*(:[a-z0-9][a-z0-9-]*)+");
    static final Pattern ROUTE = Pattern.compile("/[A-Za-z0-9_/-]*");
    /** 进入权限管理、角色管理的入口：它们及其上级不能停用或删除。 */
    static final Set<String> PROTECTED = Set.of("system:permission:view", "system:role:view");

    private PermissionRules() {
    }

    static boolean isValidCode(String code) {
        return code != null && code.length() <= MAX_CODE_LENGTH && CODE.matcher(code).matches();
    }

    static boolean isValidRoute(String route) {
        return route != null && route.length() <= MAX_ROUTE_LENGTH && ROUTE.matcher(route).matches();
    }

    /** 规范化类型；不是目录、菜单、按钮时返回 null。 */
    static String normalizeType(String value) {
        if (value == null) {
            return null;
        }
        String type = value.trim().toUpperCase(Locale.ROOT);
        return DIR.equals(type) || MENU.equals(type) || BUTTON.equals(type) ? type : null;
    }

    /** 编码本身加上沿 parent_code 上溯的全部上级。上级不在表里的到此为止。 */
    static Set<String> withAncestors(Map<String, SysPermissionEntity> byCode, String code) {
        Set<String> closure = new LinkedHashSet<>();
        String current = code;
        while (current != null && closure.add(current)) {
            SysPermissionEntity entity = byCode.get(current);
            current = entity == null ? null : entity.getParentCode();
        }
        return closure;
    }

    /** 编码本身加上它的全部下级。 */
    static Set<String> withDescendants(Map<String, SysPermissionEntity> byCode, String code) {
        Set<String> closure = new LinkedHashSet<>();
        closure.add(code);
        boolean grew;
        do {
            grew = false;
            for (SysPermissionEntity entity : byCode.values()) {
                if (entity.getParentCode() != null && closure.contains(entity.getParentCode()) && closure.add(entity.getPermissionCode())) {
                    grew = true;
                }
            }
        } while (grew);
        return closure;
    }

    /** candidate 是否是 code 自身或它的下级。 */
    static boolean isSelfOrDescendant(Map<String, SysPermissionEntity> byCode, String code, String candidate) {
        return withDescendants(byCode, code).contains(candidate);
    }

    /** 上级是否全部在节点表里：表里没有的上级（不存在或已停用）意味着这个节点不进菜单树。 */
    static boolean hasPresentAncestors(SysPermissionEntity entity, Map<String, SysPermissionEntity> nodes) {
        String parent = entity.getParentCode();
        Set<String> seen = new LinkedHashSet<>();
        while (parent != null && seen.add(parent)) {
            if (!nodes.containsKey(parent)) {
                return false;
            }
            parent = nodes.get(parent).getParentCode();
        }
        return true;
    }

    static Map<String, SysPermissionEntity> index(List<SysPermissionEntity> entities) {
        Map<String, SysPermissionEntity> byCode = new LinkedHashMap<>();
        for (SysPermissionEntity entity : entities) {
            byCode.put(entity.getPermissionCode(), entity);
        }
        return byCode;
    }

    /** 按 sort_order, id 排好序的扁平列表挂成树；上级不在列表里的节点作为顶层。 */
    static List<Node> buildTree(List<SysPermissionEntity> sorted) {
        Map<String, Node> byCode = new LinkedHashMap<>();
        for (SysPermissionEntity entity : sorted) {
            byCode.put(entity.getPermissionCode(), new Node(entity));
        }
        List<Node> roots = new ArrayList<>();
        for (Node node : byCode.values()) {
            Node parent = node.entity.getParentCode() == null ? null : byCode.get(node.entity.getParentCode());
            if (parent == null) {
                roots.add(node);
            } else {
                parent.children.add(node);
            }
        }
        return List.copyOf(roots);
    }

    /**
     * 侧边栏菜单树：已授权、可见的菜单挂到各自的目录下；目录没有可见子菜单时不返回；上级缺失的节点不进树。
     * nodes 是启用的目录与菜单节点，已按 sort_order, id 排序。
     */
    static List<MenuNodeResponse> buildMenus(List<SysPermissionEntity> nodes, Set<String> grantedCodes) {
        return toMenus(buildTree(nodes), grantedCodes, index(nodes));
    }

    private static List<MenuNodeResponse> toMenus(List<Node> nodes, Set<String> grantedCodes, Map<String, SysPermissionEntity> byCode) {
        List<MenuNodeResponse> result = new ArrayList<>();
        for (Node node : nodes) {
            SysPermissionEntity entity = node.entity;
            if (DIR.equals(entity.getPermissionType())) {
                List<MenuNodeResponse> children = toMenus(node.children, grantedCodes, byCode);
                if (!children.isEmpty()) {
                    result.add(new MenuNodeResponse(entity.getPermissionCode(), entity.getPermissionName(), null, List.copyOf(children)));
                }
            } else if (Boolean.TRUE.equals(entity.getVisible())
                    && grantedCodes.contains(entity.getPermissionCode())
                    && hasPresentAncestors(entity, byCode)) {
                result.add(new MenuNodeResponse(entity.getPermissionCode(), entity.getPermissionName(), entity.getRoutePath(), List.of()));
            }
        }
        return result;
    }

    /** 建树用的可变节点。 */
    static final class Node {
        private final SysPermissionEntity entity;
        private final List<Node> children = new ArrayList<>();

        private Node(SysPermissionEntity entity) {
            this.entity = entity;
        }

        SysPermissionEntity entity() {
            return entity;
        }

        List<Node> children() {
            return children;
        }
    }
}
