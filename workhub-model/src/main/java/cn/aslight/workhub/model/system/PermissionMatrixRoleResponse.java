package cn.aslight.workhub.model.system;

/**
 * 权限矩阵里的角色列。
 */
public record PermissionMatrixRoleResponse(Long id,
                                           String roleCode,
                                           String roleName,
                                           Boolean enabled,
                                           Boolean builtIn,
                                           Integer userCount,
                                           Boolean locked) {
}
