package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.dao.system.SysUserMapper;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.system.SystemAuditService;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;

/**
 * 首版身份源：基于 WorkHub 本地账号密码认证（与后台登录策略与锁定机制保持一致）。
 */
@Component
public class WorkhubPasswordIdentityProvider implements McpIdentityProvider {

    public static final String CODE = "WORKHUB_PASSWORD";
    private static final int MAX_FAILED_ATTEMPTS = 5;
    private static final int LOCK_MINUTES = 15;

    private final SysUserMapper sysUserMapper;
    private final PasswordEncoder passwordEncoder;
    private final SystemAuditService auditService;

    public WorkhubPasswordIdentityProvider(SysUserMapper sysUserMapper,
                                           PasswordEncoder passwordEncoder,
                                           SystemAuditService auditService) {
        this.sysUserMapper = sysUserMapper;
        this.passwordEncoder = passwordEncoder;
        this.auditService = auditService;
    }

    @Override
    public String providerCode() {
        return CODE;
    }

    @Override
    public String displayName() {
        return "WorkHub 账号密码";
    }

    @Override
    public boolean enabled() {
        return true;
    }

    @Override
    public SysUserEntity authenticate(AuthCredentials credentials, String ip, String userAgent) {
        if (credentials == null || !StringUtils.hasText(credentials.username()) || !StringUtils.hasText(credentials.password())) {
            throw new IllegalArgumentException("请输入用户名和密码");
        }
        String username = credentials.username().trim();
        SysUserEntity user = sysUserMapper.findByUserName(username);
        if (user == null || Boolean.TRUE.equals(user.getDeleted())) {
            recordLogin(username, "FAILED", "MCP OAuth 登录失败：账号不存在", ip, userAgent);
            throw new IllegalArgumentException("用户名或密码错误");
        }
        if (!"ACTIVE".equalsIgnoreCase(user.getStatus())) {
            recordLogin(username, "FAILED", "MCP OAuth 登录失败：账号已停用", ip, userAgent);
            throw new IllegalArgumentException("当前账号已停用，无法授权外部 AI");
        }
        LocalDateTime now = LocalDateTime.now();
        if (user.getLockedUntil() != null && user.getLockedUntil().isAfter(now)) {
            recordLogin(username, "FAILED", "MCP OAuth 登录失败：账号锁定中", ip, userAgent);
            throw new IllegalArgumentException("账号因连续输错密码已临时锁定，请稍后再试");
        }
        if (!StringUtils.hasText(user.getPasswordHash()) || !passwordEncoder.matches(credentials.password(), user.getPasswordHash())) {
            int fails = (user.getLoginFailCount() == null ? 0 : user.getLoginFailCount()) + 1;
            LocalDateTime lockedUntil = fails >= MAX_FAILED_ATTEMPTS ? now.plusMinutes(LOCK_MINUTES) : null;
            sysUserMapper.updateLoginFailure(user.getId(), fails, lockedUntil);
            recordLogin(username, "FAILED", "MCP OAuth 登录失败：密码错误", ip, userAgent);
            throw new IllegalArgumentException(lockedUntil != null ? "密码错误次数过多，账号已锁定 15 分钟" : "用户名或密码错误");
        }
        sysUserMapper.markLoginSuccess(user.getId(), ip);
        recordLogin(username, "SUCCESS", "MCP OAuth 授权登录成功", ip, userAgent);
        return user;
    }

    private void recordLogin(String username, String status, String message, String ip, String userAgent) {
        if (auditService != null) {
            auditService.login(username, status, message, ip, userAgent);
        }
    }
}
