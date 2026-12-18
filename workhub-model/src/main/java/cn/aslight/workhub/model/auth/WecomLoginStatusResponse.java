package cn.aslight.workhub.model.auth;

/**
 * 企业微信扫码登录是否已启用（wecom.login 配置齐全）。
 */
public record WecomLoginStatusResponse(boolean enabled) {
}
