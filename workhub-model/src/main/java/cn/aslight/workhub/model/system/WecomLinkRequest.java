package cn.aslight.workhub.model.system;

/**
 * 企微 userid 解析请求：按手机号或邮箱匹配企业微信成员。userId 为正在编辑的账号，占用校验时排除自身。
 */
public class WecomLinkRequest {

    private Long userId;
    private String mobile;
    private String email;

    public Long getUserId() {
        return userId;
    }

    public void setUserId(Long userId) {
        this.userId = userId;
    }

    public String getMobile() {
        return mobile;
    }

    public void setMobile(String mobile) {
        this.mobile = mobile;
    }

    public String getEmail() {
        return email;
    }

    public void setEmail(String email) {
        this.email = email;
    }
}
