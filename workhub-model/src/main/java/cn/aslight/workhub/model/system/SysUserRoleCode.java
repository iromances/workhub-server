package cn.aslight.workhub.model.system;

/**
 * 账号与角色编码的一行。组件顺序须与 Mapper 的列顺序一致。
 */
public record SysUserRoleCode(Long userId, String roleCode) {
}
