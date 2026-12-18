package cn.aslight.workhub.model.system;

/**
 * 角色下启用且未删除的账号数。
 */
public class SysRoleUserCount {

    private Long roleId;
    private Integer userCount;

    public Long getRoleId() {
        return roleId;
    }

    public void setRoleId(Long roleId) {
        this.roleId = roleId;
    }

    public Integer getUserCount() {
        return userCount;
    }

    public void setUserCount(Integer userCount) {
        this.userCount = userCount;
    }
}
