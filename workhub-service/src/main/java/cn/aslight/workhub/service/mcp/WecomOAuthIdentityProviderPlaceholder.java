package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.model.system.SysUserEntity;
import org.springframework.stereotype.Component;

/**
 * 企业微信自建应用扫码/拉起登录预留身份源占位。
 *
 * <p>待公司开通企业微信自建应用并配置可信域名后，在此实现用企微 code 换取 {@code wecom_userid}
 * 并映射到 {@code sys_user.wecom_userid} 即可无痛平替，OAuth 2.1 协议层与已安装 AI 插件无需变动。</p>
 */
@Component
public class WecomOAuthIdentityProviderPlaceholder implements McpIdentityProvider {

    public static final String CODE = "WECOM_OAUTH";

    @Override
    public String providerCode() {
        return CODE;
    }

    @Override
    public String displayName() {
        return "企业微信自建应用扫码登录（预留扩展）";
    }

    @Override
    public boolean enabled() {
        return false;
    }

    @Override
    public SysUserEntity authenticate(AuthCredentials credentials, String ip, String userAgent) {
        throw new IllegalStateException("尚未配置企业微信自建应用，请先使用 WorkHub 账号密码登录或在后续接入企微应用后切换");
    }
}
