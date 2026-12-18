package cn.aslight.workhub.model.system;

import jakarta.validation.constraints.NotBlank;

/**
 * 管理员修改账号密码请求。
 */
public class SysUserPasswordRequest {

    @NotBlank(message = "不能为空")
    private String newPassword;

    /** 缺省按 true 处理：账号下次登录后须修改密码。 */
    private Boolean mustChangePassword;

    public String getNewPassword() {
        return newPassword;
    }

    public void setNewPassword(String newPassword) {
        this.newPassword = newPassword;
    }

    public Boolean getMustChangePassword() {
        return mustChangePassword;
    }

    public void setMustChangePassword(Boolean mustChangePassword) {
        this.mustChangePassword = mustChangePassword;
    }
}
