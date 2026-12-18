package cn.aslight.workhub.model.system;

/**
 * 角色单元格授权请求：granted 为真表示授予，为假表示取消。
 */
public class SysRolePermissionGrantRequest {

    private Boolean granted;

    public Boolean getGranted() {
        return granted;
    }

    public void setGranted(Boolean granted) {
        this.granted = granted;
    }
}
