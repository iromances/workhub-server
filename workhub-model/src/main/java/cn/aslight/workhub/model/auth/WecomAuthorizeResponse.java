package cn.aslight.workhub.model.auth;

/**
 * 企业微信 Web 登录链接，前端拿到后整页跳转。
 */
public record WecomAuthorizeResponse(String url) {
}
