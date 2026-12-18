package cn.aslight.workhub.model.system;

import java.util.List;

/**
 * 角色授权写入结果：更新后该角色的全部授权编码，包含树外的历史编码。
 */
public record SysRolePermissionResponse(List<String> permissionCodes) {
}
