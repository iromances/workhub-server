package cn.aslight.workhub.security;

import cn.aslight.workhub.config.McpProperties;
import cn.aslight.workhub.model.mcp.McpCallerContext;
import cn.aslight.workhub.service.agent.AgentMcpAuthentication;
import cn.aslight.workhub.service.mcp.McpOAuthService;
import cn.aslight.workhub.service.mcp.McpPersonalTokenService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;

/**
 * MCP 运行时认证过滤器。
 * 1. 内部服务共享 Token -> INTERNAL_SERVICE，数字员工本轮签名凭据 -> DIGITAL_EMPLOYEE；
 * 2. WorkHub OAuth 2.1 Access Token（wh_at_ 前缀）-> EXTERNAL_OAUTH；
 * 3. 可选个人访问令牌 PAT（wh_pat_ 前缀）-> EXTERNAL_PAT。
 */
@Component
public class McpAccessTokenAuthenticationFilter extends OncePerRequestFilter {

    static final String MCP_RUNTIME_PATH = "/api/mcp/runtime";

    private final String configuredAccessToken;
    private final McpOAuthService mcpOAuthService;
    private final McpPersonalTokenService mcpPersonalTokenService;
    private AgentMcpAuthentication employeeAuthentication;

    @Autowired(required = false)
    void setEmployeeAuthentication(AgentMcpAuthentication employeeAuthentication) {
        this.employeeAuthentication = employeeAuthentication;
    }

    @Autowired
    public McpAccessTokenAuthenticationFilter(
            McpProperties mcpProperties,
            @Value("${WORKHUB_MCP_ACCESS_TOKEN:}") String environmentAccessToken,
            @Autowired(required = false) McpOAuthService mcpOAuthService,
            @Autowired(required = false) McpPersonalTokenService mcpPersonalTokenService) {
        this.configuredAccessToken = StringUtils.hasText(environmentAccessToken)
                ? environmentAccessToken
                : mcpProperties.getAccessToken();
        this.mcpOAuthService = mcpOAuthService;
        this.mcpPersonalTokenService = mcpPersonalTokenService;
    }

    public McpAccessTokenAuthenticationFilter(
            McpProperties mcpProperties,
            String environmentAccessToken) {
        this(mcpProperties, environmentAccessToken, null, null);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !MCP_RUNTIME_PATH.equals(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request,
                                    HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String authorization = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (StringUtils.hasText(authorization) && authorization.startsWith("Bearer ")) {
            String rawToken = authorization.substring(7).trim();
            if (StringUtils.hasText(configuredAccessToken) && tokenMatches(configuredAccessToken, rawToken)) {
                UsernamePasswordAuthenticationToken authentication =
                        UsernamePasswordAuthenticationToken.authenticated(
                                "workhub-mcp",
                                null,
                                List.of(new SimpleGrantedAuthority("ROLE_MCP"))
                        );
                authentication.setDetails(McpCallerContext.internalService());
                SecurityContextHolder.getContext().setAuthentication(authentication);
            } else {
                McpCallerContext caller;
                if (rawToken.startsWith(AgentMcpAuthentication.PREFIX)) {
                    String[] turns = request.getParameterValues("turn");
                    caller = turns != null && turns.length == 1 && employeeAuthentication != null
                            ? employeeAuthentication.authenticate(configuredAccessToken, rawToken, turns[0]) : null;
                } else {
                    caller = authenticateExternalToken(rawToken);
                }
                if (caller != null) {
                    UsernamePasswordAuthenticationToken authentication =
                            UsernamePasswordAuthenticationToken.authenticated(
                                    caller.userName(),
                                    null,
                                    List.of(new SimpleGrantedAuthority("ROLE_MCP"))
                            );
                    authentication.setDetails(caller);
                    SecurityContextHolder.getContext().setAuthentication(authentication);
                }
            }
        }
        filterChain.doFilter(request, response);
    }

    private McpCallerContext authenticateExternalToken(String rawToken) {
        if (!StringUtils.hasText(rawToken)) {
            return null;
        }
        if (rawToken.startsWith(McpOAuthService.ACCESS_TOKEN_PREFIX) && mcpOAuthService != null) {
            return mcpOAuthService.authenticateAccessToken(rawToken);
        }
        if (rawToken.startsWith(McpPersonalTokenService.PAT_PREFIX) && mcpPersonalTokenService != null) {
            return mcpPersonalTokenService.authenticatePat(rawToken);
        }
        return null;
    }

    private boolean tokenMatches(String expected, String actual) {
        return MessageDigest.isEqual(
                expected.getBytes(StandardCharsets.UTF_8),
                actual.getBytes(StandardCharsets.UTF_8)
        );
    }
}
