package cn.aslight.workhub.model.auth;

import jakarta.validation.constraints.NotBlank;

/**
 * 企业微信扫码登录回调请求：企微跳回前端回调页时带来的 code 和发起登录时下发的 state。
 */
public class WecomLoginRequest {

    @NotBlank(message = "不能为空")
    private String code;

    @NotBlank(message = "不能为空")
    private String state;

    public String getCode() {
        return code;
    }

    public void setCode(String code) {
        this.code = code;
    }

    public String getState() {
        return state;
    }

    public void setState(String state) {
        this.state = state;
    }
}
