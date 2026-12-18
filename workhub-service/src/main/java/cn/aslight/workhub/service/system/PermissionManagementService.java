package cn.aslight.workhub.service.system;

import cn.aslight.workhub.dao.system.SysPermissionMapper;
import cn.aslight.workhub.dao.system.SysRoleMapper;
import cn.aslight.workhub.model.auth.MenuNodeResponse;
import cn.aslight.workhub.model.system.PermissionMatrixResponse;
import cn.aslight.workhub.model.system.PermissionMatrixRoleResponse;
import cn.aslight.workhub.model.system.SysPermissionEntity;
import cn.aslight.workhub.model.system.SysPermissionResponse;
import cn.aslight.workhub.model.system.SysPermissionSaveRequest;
import cn.aslight.workhub.model.system.SysPermissionSortRequest;
import cn.aslight.workhub.model.system.SysRoleEntity;
import cn.aslight.workhub.model.system.SysRoleUserCount;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 权限管理服务：权限树、侧边栏菜单树、权限矩阵、角色授权的增量写入，以及目录 / 菜单 / 按钮的维护。
 * 授权写入只动差异：勾选补齐上级，取消清掉下级，树外的历史编码不动。
 */
@Service
public class PermissionManagementService {

    static final String SUPER_ADMIN = "SUPER_ADMIN";
    static final String AUDIT_PERMISSION = "system:permission:manage";
    /** 审计快照里最多逐个列出的编码数，超过后只写数量。 */
    static final int AUDIT_CODE_LIMIT = 20;

    private final SysPermissionMapper permissionMapper;
    private final SysRoleMapper roleMapper;
    private final SystemAuditService auditService;

    public PermissionManagementService(SysPermissionMapper permissionMapper,
                                       SysRoleMapper roleMapper,
                                       SystemAuditService auditService) {
        this.permissionMapper = permissionMapper;
        this.roleMapper = roleMapper;
        this.auditService = auditService;
    }

    // ---------- 查询 ----------

    /** 全量权限树；默认不含停用项。 */
    public List<SysPermissionResponse> permissionTree(boolean includeDisabled) {
        return toResponses(PermissionRules.buildTree(permissionMapper.findAll(includeDisabled)));
    }

    /** 当前用户的侧边栏菜单树；只多一条读取启用目录与菜单节点的查询。 */
    public List<MenuNodeResponse> userMenus(Collection<String> grantedCodes) {
        return PermissionRules.buildMenus(permissionMapper.findMenuNodes(), Set.copyOf(grantedCodes));
    }

    /** 权限矩阵：权限树、角色列、全部授权，共 4 条查询。 */
    public PermissionMatrixResponse matrix(boolean includeDisabled) {
        List<SysPermissionResponse> permissions = permissionTree(includeDisabled);
        List<SysRoleEntity> roles = roleMapper.findAll(null, includeDisabled ? null : Boolean.TRUE);
        Map<Long, List<String>> grants = new LinkedHashMap<>();
        for (var row : permissionMapper.findAllRoleGrants()) {
            grants.computeIfAbsent(row.getRoleId(), key -> new ArrayList<>()).add(row.getPermissionCode());
        }
        Map<Long, Integer> userCounts = new HashMap<>();
        for (SysRoleUserCount count : roleMapper.countActiveUsersByRole()) {
            userCounts.put(count.getRoleId(), count.getUserCount());
        }
        List<PermissionMatrixRoleResponse> columns = new ArrayList<>();
        for (SysRoleEntity role : roles) {
            grants.computeIfAbsent(role.getId(), key -> new ArrayList<>());
            columns.add(new PermissionMatrixRoleResponse(
                    role.getId(),
                    role.getRoleCode(),
                    role.getRoleName(),
                    role.getEnabled(),
                    role.getBuiltIn(),
                    userCounts.getOrDefault(role.getId(), 0),
                    SUPER_ADMIN.equals(role.getRoleCode())
            ));
        }
        return new PermissionMatrixResponse(permissions, List.copyOf(columns), grants);
    }

    // ---------- 授权 ----------

    /**
     * 改一个单元格。granted 为真时加入该编码及其全部上级，为假时移除该编码及其全部下级。
     *
     * @return 更新后该角色的全部授权编码，包含树外的历史编码
     */
    @Transactional
    public List<String> grantCell(Long roleId, String permissionCode, boolean granted, String operator, String ip) {
        SysRoleEntity role = lockEditableRole(roleId);
        List<SysPermissionEntity> all = permissionMapper.findAll(true);
        Map<String, SysPermissionEntity> byCode = PermissionRules.index(all);
        SysPermissionEntity target = byCode.get(trim(permissionCode));
        if (target == null || !Boolean.TRUE.equals(target.getEnabled())) {
            throw new IllegalArgumentException("权限点不存在或已停用");
        }
        Set<String> current = new LinkedHashSet<>(permissionMapper.findRoleGrantCodes(roleId));
        Set<String> next = new LinkedHashSet<>(current);
        if (granted) {
            next.addAll(PermissionRules.withAncestors(byCode, target.getPermissionCode()));
        } else {
            next.removeAll(PermissionRules.withDescendants(byCode, target.getPermissionCode()));
        }
        return applyGrantDiff(role, current, next, operator, ip);
    }

    /**
     * 按角色全量替换，供列头批量操作使用。只替换启用权限点上的授权：停用的权限点和树外的历史编码不动。
     *
     * @return 更新后该角色启用的权限码，与既有接口的返回一致
     */
    @Transactional
    public List<String> replaceRolePermissions(Long roleId, List<String> permissionCodes, String operator, String ip) {
        SysRoleEntity role = lockEditableRole(roleId);
        List<SysPermissionEntity> all = permissionMapper.findAll(true);
        Map<String, SysPermissionEntity> byCode = PermissionRules.index(all);
        Set<String> enabled = new LinkedHashSet<>();
        for (SysPermissionEntity entity : all) {
            if (Boolean.TRUE.equals(entity.getEnabled())) {
                enabled.add(entity.getPermissionCode());
            }
        }
        Set<String> requested = new LinkedHashSet<>();
        for (String code : permissionCodes == null ? List.<String>of() : permissionCodes) {
            String trimmed = trim(code);
            if (trimmed == null) {
                continue;
            }
            if (!enabled.contains(trimmed)) {
                throw new IllegalArgumentException("权限点不存在或已停用");
            }
            requested.add(trimmed);
        }
        Set<String> current = new LinkedHashSet<>(permissionMapper.findRoleGrantCodes(roleId));
        Set<String> next = new LinkedHashSet<>();
        for (String code : current) {
            // 停用的权限点与树外的历史编码不在这次替换的范围内
            if (!enabled.contains(code)) {
                next.add(code);
            }
        }
        for (String code : requested) {
            next.addAll(PermissionRules.withAncestors(byCode, code));
        }
        applyGrantDiff(role, current, next, operator, ip);
        return permissionMapper.findPermissionCodesByRoleId(roleId);
    }

    private SysRoleEntity lockEditableRole(Long roleId) {
        SysRoleEntity role = roleMapper.findByIdForUpdate(roleId);
        if (role == null) {
            throw new IllegalArgumentException("角色不存在");
        }
        if (SUPER_ADMIN.equals(role.getRoleCode())) {
            throw new IllegalArgumentException("超级管理员固定拥有全部权限，不能修改");
        }
        return role;
    }

    /** 只写差异：没有变化的授权行保留原 created_at；没有变化时不写审计。 */
    private List<String> applyGrantDiff(SysRoleEntity role, Set<String> current, Set<String> next, String operator, String ip) {
        List<String> added = new ArrayList<>(next);
        added.removeAll(current);
        List<String> removed = new ArrayList<>(current);
        removed.removeAll(next);
        if (added.isEmpty() && removed.isEmpty()) {
            return permissionMapper.findRoleGrantCodes(role.getId());
        }
        if (!added.isEmpty()) {
            permissionMapper.insertRolePermissions(role.getId(), added);
        }
        for (String code : removed) {
            permissionMapper.deleteRolePermission(role.getId(), code);
        }
        // 编码之间用英文逗号分隔：审计遮盖遇到 password 等词会遮到下一个英文逗号，换行或其他分隔符会吞掉后面的编码
        auditService.operation(operator, "system:role:manage", "ASSIGN_PERMISSION", "SYS_ROLE", String.valueOf(role.getId()),
                "移除=" + auditCodes(removed), "新增=" + auditCodes(added), "SUCCESS", null, ip);
        return permissionMapper.findRoleGrantCodes(role.getId());
    }

    static String auditCodes(List<String> codes) {
        return codes.size() > AUDIT_CODE_LIMIT ? "共 " + codes.size() + " 项" : String.join(", ", codes);
    }

    // ---------- 目录 / 菜单 / 按钮维护 ----------

    @Transactional
    public SysPermissionResponse create(SysPermissionSaveRequest request, String operator, String ip) {
        String code = trim(request.getPermissionCode());
        if (!PermissionRules.isValidCode(code)) {
            throw new IllegalArgumentException("权限编码格式不正确");
        }
        if (permissionMapper.findByCode(code) != null) {
            throw new IllegalArgumentException("权限编码已存在");
        }
        List<SysPermissionEntity> all = permissionMapper.findAll(true);
        Map<String, SysPermissionEntity> byCode = PermissionRules.index(all);
        SysPermissionEntity entity = new SysPermissionEntity();
        entity.setPermissionCode(code);
        entity.setPermissionType(PermissionRules.normalizeType(request.getPermissionType()));
        if (entity.getPermissionType() == null) {
            throw new IllegalArgumentException("权限类型不正确");
        }
        applyFields(entity, request, byCode, null);
        entity.setEnabled(true);
        entity.setBuiltIn(false);
        requireUniqueRoute(all, entity);
        try {
            permissionMapper.insert(entity);
        } catch (DuplicateKeyException ex) {
            // 并发新建同一编码时由唯一键兜底
            throw new IllegalArgumentException("权限编码已存在");
        }
        grantToSuperAdmin(code);
        auditService.operation(operator, AUDIT_PERMISSION, "CREATE", "SYS_PERMISSION", code,
                null, describe(entity), "SUCCESS", null, ip);
        return toResponse(entity, List.of());
    }

    /** 修改名称、上级、路由、可见、排序、备注；编码、类型、启停、内置标记不走这里。 */
    @Transactional
    public SysPermissionResponse update(String permissionCode, SysPermissionSaveRequest request, String operator, String ip) {
        SysPermissionEntity existing = requirePermission(permissionCode);
        String requestedCode = trim(request.getPermissionCode());
        if (requestedCode != null && !requestedCode.equals(permissionCode)) {
            throw new IllegalArgumentException("权限编码创建后不能修改");
        }
        List<SysPermissionEntity> all = permissionMapper.findAll(true);
        Map<String, SysPermissionEntity> byCode = PermissionRules.index(all);
        SysPermissionEntity next = copyForUpdate(existing);
        applyFields(next, request, byCode, existing);
        requireUniqueRoute(all, next);
        List<String> changedLabels = new ArrayList<>();
        List<String> before = new ArrayList<>();
        List<String> after = new ArrayList<>();
        for (String label : List.of("name", "parent", "route", "visible", "sortOrder", "remark")) {
            String oldValue = fieldValue(existing, label);
            String newValue = fieldValue(next, label);
            if (!Objects.equals(oldValue, newValue)) {
                changedLabels.add(label);
                before.add(label + "=" + oldValue);
                after.add(label + "=" + newValue);
            }
        }
        if (changedLabels.isEmpty()) {
            return findResponse(permissionCode);
        }
        permissionMapper.update(next);
        auditService.operation(operator, AUDIT_PERMISSION, "UPDATE", "SYS_PERMISSION", permissionCode,
                String.join(", ", before), String.join(", ", after), "SUCCESS", null, ip);
        return findResponse(permissionCode);
    }

    @Transactional
    public SysPermissionResponse updateStatus(String permissionCode, boolean enabled, String operator, String ip) {
        SysPermissionEntity existing = requirePermission(permissionCode);
        if (!enabled) {
            Map<String, SysPermissionEntity> byCode = PermissionRules.index(permissionMapper.findAll(true));
            if (isProtected(byCode, permissionCode)) {
                throw new IllegalArgumentException("该权限点是进入权限管理的入口，不能停用");
            }
        }
        boolean previous = Boolean.TRUE.equals(existing.getEnabled());
        permissionMapper.updateStatus(permissionCode, enabled);
        auditService.operation(operator, AUDIT_PERMISSION, "STATUS", "SYS_PERMISSION", permissionCode,
                "enabled=" + previous, "enabled=" + enabled, "SUCCESS", null, ip);
        return findResponse(permissionCode);
    }

    /** 批量调整同一上级下的排序。 */
    @Transactional
    public void updateSortOrder(List<SysPermissionSortRequest.Order> orders, String operator, String ip) {
        Map<String, SysPermissionEntity> byCode = PermissionRules.index(permissionMapper.findAll(true));
        Map<String, Integer> targets = new LinkedHashMap<>();
        for (SysPermissionSortRequest.Order order : orders == null ? List.<SysPermissionSortRequest.Order>of() : orders) {
            String code = trim(order.permissionCode());
            if (code == null) {
                continue;
            }
            if (!byCode.containsKey(code)) {
                throw new IllegalArgumentException("权限点不存在");
            }
            if (order.sortOrder() == null) {
                throw new IllegalArgumentException("排序不能为空");
            }
            targets.put(code, order.sortOrder());
        }
        if (targets.isEmpty()) {
            return;
        }
        Set<String> parents = new LinkedHashSet<>();
        targets.keySet().forEach(code -> parents.add(String.valueOf(byCode.get(code).getParentCode())));
        if (parents.size() > 1) {
            throw new IllegalArgumentException("只能调整同一上级下的排序");
        }
        List<String> before = new ArrayList<>();
        List<String> after = new ArrayList<>();
        targets.forEach((code, sortOrder) -> {
            before.add(code + "=" + byCode.get(code).getSortOrder());
            after.add(code + "=" + sortOrder);
        });
        targets.forEach((code, sortOrder) -> permissionMapper.updateSortOrder(code, sortOrder));
        // 审计目标的长度有限：一次排序的编码都挂在同一个上级下，用这个上级做目标
        String parent = parents.iterator().next();
        auditService.operation(operator, AUDIT_PERMISSION, "SORT", "SYS_PERMISSION", "null".equals(parent) ? "(根)" : parent,
                String.join(", ", before), String.join(", ", after), "SUCCESS", null, ip);
    }

    @Transactional
    public void delete(String permissionCode, String operator, String ip) {
        SysPermissionEntity existing = requirePermission(permissionCode);
        Map<String, SysPermissionEntity> byCode = PermissionRules.index(permissionMapper.findAll(true));
        if (isProtected(byCode, permissionCode)) {
            throw new IllegalArgumentException("该权限点是进入权限管理的入口，不能删除");
        }
        if (Boolean.TRUE.equals(existing.getBuiltIn())) {
            throw new IllegalArgumentException("内置权限点不能删除");
        }
        if (permissionMapper.countChildren(permissionCode) > 0) {
            throw new IllegalArgumentException("请先移除下级权限点");
        }
        int roles = permissionMapper.countRoleGrants(permissionCode);
        if (roles > 0) {
            throw new IllegalArgumentException("请先在权限矩阵中取消 " + roles + " 个角色的授权");
        }
        permissionMapper.deleteByCode(permissionCode);
        auditService.operation(operator, AUDIT_PERMISSION, "DELETE", "SYS_PERMISSION", permissionCode,
                describe(existing), null, "SUCCESS", null, ip);
    }

    /** 保护节点是两个入口本身加上它们的全部上级。 */
    static boolean isProtected(Map<String, SysPermissionEntity> byCode, String code) {
        for (String entry : PermissionRules.PROTECTED) {
            if (PermissionRules.withAncestors(byCode, entry).contains(code)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 按类型校验并填充名称、上级、路由、可见、排序、备注。
     * existing 为 null 表示新建：可见默认真，排序排在同级最后；修改时请求里没给的沿用原值。
     */
    private void applyFields(SysPermissionEntity entity, SysPermissionSaveRequest request, Map<String, SysPermissionEntity> byCode,
                             SysPermissionEntity existing) {
        String name = trim(request.getPermissionName());
        if (name == null) {
            throw new IllegalArgumentException("权限名称不能为空");
        }
        if (name.length() > 128) {
            throw new IllegalArgumentException("权限名称过长");
        }
        entity.setPermissionName(name);

        String parentCode = trim(request.getParentCode());
        SysPermissionEntity parent = null;
        if (parentCode != null) {
            if (PermissionRules.isSelfOrDescendant(byCode, entity.getPermissionCode(), parentCode)) {
                throw new IllegalArgumentException("上级不能是自身或下级");
            }
            parent = byCode.get(parentCode);
            if (parent == null) {
                throw new IllegalArgumentException("上级权限点不存在");
            }
        }
        boolean parentIsMenu = parent != null && PermissionRules.MENU.equals(parent.getPermissionType());
        boolean parentIsDir = parent != null && PermissionRules.DIR.equals(parent.getPermissionType());
        switch (entity.getPermissionType()) {
            case PermissionRules.BUTTON -> {
                if (!parentIsMenu) {
                    throw new IllegalArgumentException("按钮只能挂在菜单下");
                }
            }
            case PermissionRules.MENU -> {
                if (parent != null && !parentIsDir) {
                    throw new IllegalArgumentException("菜单的上级只能是目录");
                }
            }
            case PermissionRules.DIR -> {
                if (parent != null && !parentIsDir) {
                    throw new IllegalArgumentException("目录的上级只能是目录");
                }
            }
            default -> throw new IllegalArgumentException("权限类型不正确");
        }
        entity.setParentCode(parentCode);

        String route = PermissionRules.MENU.equals(entity.getPermissionType()) ? trim(request.getRoutePath()) : null;
        if (PermissionRules.MENU.equals(entity.getPermissionType())) {
            if (route == null) {
                throw new IllegalArgumentException("菜单必须填写路由");
            }
            if (!PermissionRules.isValidRoute(route)) {
                throw new IllegalArgumentException("路由格式不正确");
            }
        }
        entity.setRoutePath(route);
        // 可见只对菜单有意义；目录是否进侧边栏由它有没有可见子菜单决定
        boolean isMenu = PermissionRules.MENU.equals(entity.getPermissionType());
        boolean fallbackVisible = existing == null || Boolean.TRUE.equals(existing.getVisible());
        entity.setVisible(!isMenu || request.getVisible() != null && request.getVisible() || request.getVisible() == null && fallbackVisible);
        if (request.getSortOrder() != null) {
            entity.setSortOrder(request.getSortOrder());
        } else if (existing != null && existing.getSortOrder() != null) {
            entity.setSortOrder(existing.getSortOrder());
        } else {
            entity.setSortOrder(nextSortOrder(byCode, entity));
        }
        String remark = trim(request.getRemark());
        if (remark != null && remark.length() > 255) {
            throw new IllegalArgumentException("备注过长");
        }
        entity.setRemark(remark);
    }

    /** 启用的可见菜单之间路由不能重复。 */
    private void requireUniqueRoute(List<SysPermissionEntity> all, SysPermissionEntity entity) {
        if (entity.getRoutePath() == null || !Boolean.TRUE.equals(entity.getEnabled()) || !Boolean.TRUE.equals(entity.getVisible())) {
            return;
        }
        for (SysPermissionEntity other : all) {
            if (other.getPermissionCode().equals(entity.getPermissionCode())
                    || !Boolean.TRUE.equals(other.getEnabled())
                    || !Boolean.TRUE.equals(other.getVisible())) {
                continue;
            }
            if (entity.getRoutePath().equals(other.getRoutePath())) {
                throw new IllegalArgumentException("该路由已被菜单「" + other.getPermissionName() + "」使用");
            }
        }
    }

    private int nextSortOrder(Map<String, SysPermissionEntity> byCode, SysPermissionEntity entity) {
        int max = 0;
        boolean hasSibling = false;
        for (SysPermissionEntity other : byCode.values()) {
            if (other.getPermissionCode().equals(entity.getPermissionCode())
                    || !Objects.equals(other.getParentCode(), entity.getParentCode())) {
                continue;
            }
            hasSibling = true;
            max = Math.max(max, other.getSortOrder() == null ? 0 : other.getSortOrder());
        }
        return hasSibling ? max + 10 : 10;
    }

    private void grantToSuperAdmin(String code) {
        SysRoleEntity superAdmin = roleMapper.findByCode(SUPER_ADMIN);
        if (superAdmin == null || permissionMapper.findRoleGrantCodes(superAdmin.getId()).contains(code)) {
            return;
        }
        permissionMapper.insertRolePermissions(superAdmin.getId(), List.of(code));
    }

    private SysPermissionEntity requirePermission(String permissionCode) {
        SysPermissionEntity entity = permissionMapper.findByCode(permissionCode);
        if (entity == null) {
            throw new IllegalArgumentException("权限点不存在");
        }
        return entity;
    }

    private SysPermissionEntity copyForUpdate(SysPermissionEntity existing) {
        SysPermissionEntity next = new SysPermissionEntity();
        next.setId(existing.getId());
        next.setPermissionCode(existing.getPermissionCode());
        next.setPermissionType(existing.getPermissionType());
        next.setEnabled(existing.getEnabled());
        next.setBuiltIn(existing.getBuiltIn());
        next.setRemark(existing.getRemark());
        next.setSortOrder(existing.getSortOrder());
        next.setVisible(existing.getVisible());
        return next;
    }

    /** 新建、更新后在全量树里的节点，带上它的下级。 */
    private SysPermissionResponse findResponse(String permissionCode) {
        return flatten(permissionTree(true)).stream()
                .filter(node -> permissionCode.equals(node.permissionCode()))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("权限点不存在"));
    }

    private List<SysPermissionResponse> flatten(List<SysPermissionResponse> tree) {
        List<SysPermissionResponse> result = new ArrayList<>();
        for (SysPermissionResponse node : tree) {
            result.add(node);
            result.addAll(flatten(node.children()));
        }
        return result;
    }

    private static List<SysPermissionResponse> toResponses(List<PermissionRules.Node> nodes) {
        return nodes.stream().map(node -> toResponse(node.entity(), node.children())).toList();
    }

    private static SysPermissionResponse toResponse(SysPermissionEntity entity, List<PermissionRules.Node> children) {
        return new SysPermissionResponse(
                entity.getPermissionCode(),
                entity.getPermissionName(),
                entity.getPermissionType(),
                entity.getParentCode(),
                entity.getRoutePath(),
                entity.getSortOrder(),
                entity.getEnabled(),
                entity.getVisible(),
                entity.getBuiltIn(),
                entity.getRemark(),
                toResponses(children)
        );
    }

    /** 审计快照：全部字段的当前值。 */
    private static String describe(SysPermissionEntity entity) {
        return "name=" + entity.getPermissionName()
                + ", type=" + entity.getPermissionType()
                + ", parent=" + entity.getParentCode()
                + ", route=" + entity.getRoutePath()
                + ", visible=" + entity.getVisible()
                + ", sortOrder=" + entity.getSortOrder()
                + ", remark=" + entity.getRemark();
    }

    private static String fieldValue(SysPermissionEntity entity, String label) {
        return switch (label) {
            case "name" -> entity.getPermissionName();
            case "parent" -> entity.getParentCode();
            case "route" -> entity.getRoutePath();
            case "visible" -> String.valueOf(entity.getVisible());
            case "sortOrder" -> String.valueOf(entity.getSortOrder());
            case "remark" -> entity.getRemark();
            default -> throw new IllegalArgumentException(label);
        };
    }

    private static String trim(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
