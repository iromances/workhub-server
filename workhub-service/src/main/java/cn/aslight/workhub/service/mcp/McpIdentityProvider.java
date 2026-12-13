package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.model.system.SysUserEntity;

/**
 * 可插拔 MCP OAuth 登录身份源接口。
 *
 * <p>首版由 {@link WorkhubPasswordIdentityProvider} 实现（WorkHub 账号密码）；
 * 后续接入企业微信自建应用扫码/拉起登录时，仅需新增实现并在治理配置切换，不改动 OAuth 协议层与客户端插件。</p>
 */
public interface McpIdentityProvider {

    String providerCode();

    String displayName();

    boolean enabled();

    /**
     * 按请求凭据认证并返回激活状态的 WorkHub 用户。
     */
    SysUserEntity authenticate(AuthCredentials credentials, String ip, String userAgent);

    record AuthCredentials(
            String username,
            String password,
            String externalAuthCode
    ) {
    }
}
