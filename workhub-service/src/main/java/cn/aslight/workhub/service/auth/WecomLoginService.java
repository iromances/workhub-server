package cn.aslight.workhub.service.auth;

import cn.aslight.workhub.dao.system.SysUserMapper;
import cn.aslight.workhub.integration.wecom.WecomContactClient;
import cn.aslight.workhub.model.auth.LoginResponse;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.service.system.SysConfigService;
import cn.aslight.workhub.service.system.SystemAuditService;
import cn.aslight.workhub.service.system.WecomUserLinkService;
import org.springframework.stereotype.Service;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 企业微信扫码登录（REQ-1c3cc2f0）。企微确认身份后把 code 和 state 带回前端回调页，这里用 code 换成员 userid，
 * 再按 WorkHub 账号的校验规则完成登录。不建号、不绑定：没有账号、账号停用、不在应用可见范围都直接拒绝并提示找运维。
 * state 一次性且 10 分钟有效，用来防止伪造的登录回调。
 */
@Service
public class WecomLoginService {

    static final String CONFIG_GROUP = "wecom.login";
    static final String SUCCESS_NOTE = "企业微信扫码登录成功";
    private static final String LOGIN_URL = "https://login.work.weixin.qq.com/wwlogin/sso/login";
    private static final Duration STATE_TTL = Duration.ofMinutes(10);
    private static final int MAX_PENDING_STATES = 1000;
    private static final int MAX_USER_AGENT_LENGTH = 512;
    private static final String BUILT_IN_ADMIN = "admin";
    private static final String UNKNOWN_WECOM_USER = "wecom:unknown";
    private static final String NOT_CONFIGURED = "未配置企业微信登录：请在系统配置的 wecom.login 分组添加 agentId（文本）"
            + "和 redirectUrl（文本，形如 https://<WorkHub域名>/login/wecom）";
    private static final String STATE_EXPIRED = "登录状态已失效，请重新发起企业微信登录";
    private static final String OUT_OF_SCOPE = "当前企业微信账号不在应用范围，尚未开通 WorkHub，请联系运维";
    private static final String NOT_PROVISIONED = "企业微信账号尚未开通 WorkHub，请联系运维";

    private final SysConfigService settings;
    private final WecomUserLinkService credentialSource;
    private final WecomContactClient client;
    private final SysUserMapper userMapper;
    private final AuthService authService;
    private final SystemAuditService auditService;
    private final SecureRandom random = new SecureRandom();
    private Clock clock = Clock.systemUTC();
    /** 已下发未使用的 state → 过期时间。 */
    private final ConcurrentHashMap<String, Instant> pendingStates = new ConcurrentHashMap<>();

    public WecomLoginService(SysConfigService settings,
                             WecomUserLinkService credentialSource,
                             WecomContactClient client,
                             SysUserMapper userMapper,
                             AuthService authService,
                             SystemAuditService auditService) {
        this.settings = settings;
        this.credentialSource = credentialSource;
        this.client = client;
        this.userMapper = userMapper;
        this.authService = authService;
        this.auditService = auditService;
    }

    /** 测试用：换入可控的时钟来验证 state 的过期。 */
    void useClock(Clock clock) {
        this.clock = clock;
    }

    /** 登录页据此决定是否显示企业微信入口；配置不全时为 false，不抛错。 */
    public boolean enabled() {
        return findConfig() != null;
    }

    public String authorizeUrl() {
        Config config = requireConfig();
        String state = issueState();
        return LOGIN_URL + "?login_type=CorpApp&appid=" + encode(config.corpId()) + "&agentid=" + encode(config.agentId())
                + "&redirect_uri=" + encode(config.redirectUrl()) + "&state=" + state;
    }

    public LoginResponse login(String code, String state, String ip, String userAgent) {
        if (!consumeState(state)) {
            throw new IllegalArgumentException(STATE_EXPIRED);
        }
        String agent = userAgent != null && userAgent.length() > MAX_USER_AGENT_LENGTH
                ? userAgent.substring(0, MAX_USER_AGENT_LENGTH) : userAgent;
        Config config = requireConfig();
        String userid = client.useridByLoginCode(config.corpId(), config.secret(), code);
        if (userid == null) {
            auditService.login(UNKNOWN_WECOM_USER, "FAILED", OUT_OF_SCOPE, ip, agent);
            throw new IllegalArgumentException(OUT_OF_SCOPE);
        }
        SysUserEntity user = userMapper.findByWecomUserid(userid);
        if (user == null || Boolean.TRUE.equals(user.getDeleted())) {
            auditService.login(userid, "FAILED", NOT_PROVISIONED, ip, agent);
            throw new IllegalArgumentException(NOT_PROVISIONED);
        }
        String rejection = "admin".equals(user.getUserName()) ? "内置管理员不支持企业微信登录"
                : !"ACTIVE".equals(user.getStatus()) ? "账号已停用，请联系运维"
                : user.getLockedUntil() != null && user.getLockedUntil().isAfter(LocalDateTime.now()) ? "账号已锁定，请稍后再试"
                : null;
        if (rejection != null) {
            auditService.login(user.getUserName(), "FAILED", rejection, ip, agent);
            throw new IllegalArgumentException(rejection);
        }
        return authService.completeLogin(user, ip, agent, SUCCESS_NOTE);
    }

    private String issueState() {
        if (pendingStates.size() >= MAX_PENDING_STATES) {
            Instant now = clock.instant();
            pendingStates.entrySet().removeIf(entry -> !entry.getValue().isAfter(now));
        }
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        String state = HexFormat.of().formatHex(bytes);
        pendingStates.put(state, clock.instant().plus(STATE_TTL));
        return state;
    }

    /** state 只能用一次：取到即删。不存在、已用过或过期都返回 false。 */
    private boolean consumeState(String state) {
        if (state == null || state.isBlank()) {
            return false;
        }
        Instant expiresAt = pendingStates.remove(state);
        return expiresAt != null && expiresAt.isAfter(clock.instant());
    }

    private Config requireConfig() {
        Config config = findConfig();
        if (config == null) {
            throw new IllegalArgumentException(NOT_CONFIGURED);
        }
        return config;
    }

    /** 登录用的应用由 agentId 指定；corpId、secret 没有单独配置时沿用通讯录同步的凭据。 */
    private Config findConfig() {
        String agentId = settings.findPlainValue(CONFIG_GROUP, "agentId");
        String redirectUrl = settings.findPlainValue(CONFIG_GROUP, "redirectUrl");
        if (isBlank(agentId) || isBlank(redirectUrl) || !redirectUrl.matches("^https?://\\S+$")) {
            return null;
        }
        String corpId = settings.findPlainValue(CONFIG_GROUP, "corpId");
        String secret = null;
        if (!isBlank(corpId)) {
            try {
                secret = settings.requireSecretValue(CONFIG_GROUP, "secret");
            } catch (IllegalArgumentException ignored) {
                // 登录分组里的密钥不是加密类型或未启用，按没有单独配置处理，回退到通讯录凭据。
            }
        }
        if (isBlank(secret)) {
            WecomUserLinkService.Credential credential = credentialSource.findCredential();
            if (credential == null) {
                return null;
            }
            corpId = credential.corpId();
            secret = credential.secret();
        }
        return new Config(corpId, secret, agentId.trim(), redirectUrl.trim());
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private record Config(String corpId, String secret, String agentId, String redirectUrl) {
        @Override
        public String toString() {
            return "WecomLoginConfig[redacted]";
        }
    }
}
