package cn.aslight.workhub.security;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.controller.im.ImIntegrationException;
import cn.aslight.workhub.controller.im.ImIntegrationException.Code;
import cn.aslight.workhub.service.system.SysConfigService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.WebAuthenticationDetailsSource;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.UrlPathHelper;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Map;

/**
 * 接入平台调 WorkHub 的系统间入口（/api/agent/integration/**）的密钥过滤器（REQ-f28567e3 T-03，Design 3.1）。
 *
 * <p>密钥是约定的服务密钥，存在系统配置的 agent.integration.serviceToken（加密类型），由管理员在系统配置页录入；
 * 每次请求都现取，改了密钥立即生效。请求头 {@code Authorization: Bearer <密钥>}，常量时间比较。
 * 系统里没有配置密钥（不存在、未启用、不是加密类型、解不开）时一律 401，是默认拒绝，不是默认放行。
 *
 * <p>校验通过后给请求一个固定的系统主体：不代表任何员工，也不带员工的权限，只带 ROLE_AGENT_INTEGRATION 一个身份。
 * 校验不过时请求到不了控制器，异常处理也接不上，所以 401 响应由本过滤器自己写出，
 * 结构与 {@link ImIntegrationException} 的一致：{@code {"code":1,"message":"...","data":{"errorCode":"AGENT_UNAUTHORIZED"}}}。
 * 三种失败（没带密钥、密钥不对、没有配置密钥）返回完全一样，不透露系统里有没有配密钥。
 *
 * <p>本过滤器只在 SecurityConfig 的过滤链里生效，不要再注册成 Servlet 容器的过滤器。
 */
@Component
public class ImIntegrationTokenFilter extends OncePerRequestFilter {

    /** 接入平台调 WorkHub 的接口前缀（Design 3.2）。 */
    public static final String INTEGRATION_PATH = "/api/agent/integration";
    /** 约定密钥在系统配置里的位置：组 agent.integration、键 serviceToken。 */
    public static final String CONFIG_GROUP = "agent.integration";
    public static final String CONFIG_KEY = "serviceToken";
    /** 校验通过后挂在请求上的固定系统主体。 */
    public static final String SYSTEM_PRINCIPAL = "workhub-agent-integration";
    /** 系统主体唯一的身份；面向接入平台的控制器要求请求带着它。 */
    public static final String SYSTEM_AUTHORITY = "ROLE_AGENT_INTEGRATION";

    static final String UNAUTHORIZED_MESSAGE = "接入服务密钥缺失或不正确";

    private static final Logger log = LoggerFactory.getLogger(ImIntegrationTokenFilter.class);
    private static final UrlPathHelper PATH_HELPER = UrlPathHelper.defaultInstance;

    private final SysConfigService sysConfigService;
    private final ObjectMapper objectMapper;

    public ImIntegrationTokenFilter(SysConfigService sysConfigService, ObjectMapper objectMapper) {
        this.sysConfigService = sysConfigService;
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !withinIntegration(request);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String presented = bearerToken(request);
        String configured = presented == null ? null : configuredToken();
        if (presented != null && configured != null && tokenMatches(configured, presented)) {
            UsernamePasswordAuthenticationToken authentication =
                    UsernamePasswordAuthenticationToken.authenticated(
                            SYSTEM_PRINCIPAL,
                            null,
                            List.of(new SimpleGrantedAuthority(SYSTEM_AUTHORITY))
                    );
            authentication.setDetails(new WebAuthenticationDetailsSource().buildDetails(request));
            SecurityContextHolder.getContext().setAuthentication(authentication);
            filterChain.doFilter(request, response);
            return;
        }
        // 到这里一律拒绝，并且不留下此前（例如 JWT 过滤器）给这个请求设上的认证
        SecurityContextHolder.clearContext();
        log.warn("Agent 接入系统间入口拒绝请求: method={}, uri={}, 原因={}", request.getMethod(), request.getRequestURI(),
                presented == null ? "未带密钥" : configured == null ? "系统没有配置可用的密钥" : "密钥不符");
        writeUnauthorized(response);
    }

    /**
     * 是不是 /api/agent/integration 这个前缀下的请求。判断必须比 SecurityConfig 里的放行规则只宽不窄：凡是被放行的请求都要经过本过滤器。
     * 放行规则按解码、去掉分号后的路径参数后的路径匹配，所以这里也先解码、去掉路径参数，并合并连续的斜杠；
     * 另外再看一次容器规范化后的路径（getServletPath），原样路径里带 .. 时两边看到的不一样。
     */
    static boolean withinIntegration(HttpServletRequest request) {
        return underPrefix(decodedPath(request)) || underPrefix(servletPath(request));
    }

    private static String decodedPath(HttpServletRequest request) {
        try {
            return PATH_HELPER.getPathWithinApplication(request);
        } catch (RuntimeException undecodable) {
            // 解不开的编码序列：按原样判断，容器的处理也不会放行
            return request.getRequestURI();
        }
    }

    private static String servletPath(HttpServletRequest request) {
        String servletPath = request.getServletPath() == null ? "" : request.getServletPath();
        String pathInfo = request.getPathInfo() == null ? "" : request.getPathInfo();
        return servletPath + pathInfo;
    }

    private static boolean underPrefix(String path) {
        if (path == null) {
            return false;
        }
        String normalized = path.replaceAll("/+", "/");
        return normalized.equals(INTEGRATION_PATH) || normalized.startsWith(INTEGRATION_PATH + "/");
    }

    private static String bearerToken(HttpServletRequest request) {
        String authorization = request.getHeader(HttpHeaders.AUTHORIZATION);
        // 认证方式的名称不分大小写（RFC 7235）
        if (authorization == null || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return null;
        }
        String token = authorization.substring(7).trim();
        return token.isEmpty() ? null : token;
    }

    /** 系统里配置的密钥；没有配置、未启用、不是加密类型或解不开，都当作没有配置。 */
    private String configuredToken() {
        try {
            return sysConfigService.requireSecretValue(CONFIG_GROUP, CONFIG_KEY);
        } catch (RuntimeException notConfigured) {
            log.warn("Agent 接入系统间入口没有可用的密钥配置 {}.{}: {}", CONFIG_GROUP, CONFIG_KEY, notConfigured.getMessage());
            return null;
        }
    }

    private boolean tokenMatches(String expected, String actual) {
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8)
        );
    }

    private void writeUnauthorized(HttpServletResponse response) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write(objectMapper.writeValueAsString(
                new ApiResponse<Map<String, String>>(1, UNAUTHORIZED_MESSAGE, ImIntegrationException.errorData(Code.AGENT_UNAUTHORIZED))));
    }
}
