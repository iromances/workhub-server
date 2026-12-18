package cn.aslight.workhub.model.system;

import java.util.List;
import java.util.Map;

/**
 * 权限矩阵：行是目录 → 菜单 → 按钮的权限树，列是角色；grants 的键是角色 id，值是该角色当前的全部授权编码。
 */
public record PermissionMatrixResponse(List<SysPermissionResponse> permissions,
                                       List<PermissionMatrixRoleResponse> roles,
                                       Map<Long, List<String>> grants) {
}
