package cn.aslight.workhub;

import cn.aslight.workhub.config.McpProperties;
import cn.aslight.workhub.config.RestAuthenticationHandlers;
import cn.aslight.workhub.config.SecurityConfig;
import cn.aslight.workhub.security.JwtAuthenticationFilter;
import cn.aslight.workhub.security.JwtTokenService;
import cn.aslight.workhub.security.McpAccessTokenAuthenticationFilter;
import cn.aslight.workhub.service.auth.PermissionContextService;
import jakarta.servlet.DispatcherType;
import org.junit.jupiter.api.Test;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import tools.jackson.databind.ObjectMapper;

import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class SecurityConfigTest {

    private final SecurityConfig securityConfig = new SecurityConfig();

    @Test
    void jwtAuthenticationFilterRegistration_shouldDisableServletRegistration() {
        JwtAuthenticationFilter filter = mock(JwtAuthenticationFilter.class);

        FilterRegistrationBean<JwtAuthenticationFilter> registration =
                securityConfig.jwtAuthenticationFilterRegistration(filter);

        assertFalse(registration.isEnabled());
        assertSame(filter, registration.getFilter());
    }

    @Test
    void mcpAccessTokenAuthenticationFilterRegistration_shouldDisableServletRegistration() {
        McpAccessTokenAuthenticationFilter filter = mock(McpAccessTokenAuthenticationFilter.class);

        FilterRegistrationBean<McpAccessTokenAuthenticationFilter> registration =
                securityConfig.mcpAccessTokenAuthenticationFilterRegistration(filter);

        assertFalse(registration.isEnabled());
        assertSame(filter, registration.getFilter());
    }

    @Test
    void securityFilterChain_shouldAuthenticateMcpRuntimeWithConfiguredToken() throws Exception {
        try (AnnotationConfigWebApplicationContext context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(TestSecurityConfiguration.class);
            context.refresh();

            FilterChainProxy filterChain =
                    context.getBean("springSecurityFilterChain", FilterChainProxy.class);
            MockHttpServletRequest request =
                    new MockHttpServletRequest("POST", "/api/mcp/runtime");
            request.setServletPath("/api/mcp/runtime");
            request.addHeader("Authorization", "Bearer test-mcp-token");
            MockHttpServletResponse response = new MockHttpServletResponse();
            AtomicReference<Authentication> authentication = new AtomicReference<>();

            filterChain.doFilter(request, response,
                    (servletRequest, servletResponse) ->
                            authentication.set(SecurityContextHolder.getContext().getAuthentication()));

            assertEquals(200, response.getStatus());
            assertEquals("workhub-mcp", authentication.get().getName());
            assertTrue(authentication.get().getAuthorities().stream()
                    .anyMatch(authority -> "ROLE_MCP".equals(authority.getAuthority())));
        }
    }

    /** SSE 等异步请求的完成/错误派发再次进入过滤链时没有认证上下文（令牌过滤器只在首次请求解析），须放行；首次请求仍须认证。 */
    @Test
    void securityFilterChain_shouldLetAsyncDispatchThroughButStillRequireLogin() throws Exception {
        try (AnnotationConfigWebApplicationContext context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(TestSecurityConfiguration.class);
            context.refresh();

            FilterChainProxy filterChain =
                    context.getBean("springSecurityFilterChain", FilterChainProxy.class);
            String path = "/api/agents/agent-1/conversations/conv-1/stream";
            MockHttpServletRequest anonymous = new MockHttpServletRequest("GET", path);
            anonymous.setServletPath(path);
            anonymous.addHeader("Authorization", "Bearer not-a-valid-jwt");
            MockHttpServletResponse anonymousResponse = new MockHttpServletResponse();
            filterChain.doFilter(anonymous, anonymousResponse,
                    (servletRequest, servletResponse) -> { throw new AssertionError("未认证的首次请求不应到达 Servlet"); });

            assertEquals(401, anonymousResponse.getStatus());

            for (DispatcherType dispatcher : new DispatcherType[]{DispatcherType.ASYNC, DispatcherType.ERROR}) {
                MockHttpServletRequest dispatched = new MockHttpServletRequest("GET", path);
                dispatched.setServletPath(path);
                dispatched.setDispatcherType(dispatcher);
                MockHttpServletResponse dispatchedResponse = new MockHttpServletResponse();
                AtomicReference<String> reached = new AtomicReference<>();
                filterChain.doFilter(dispatched, dispatchedResponse,
                        (servletRequest, servletResponse) -> reached.set("servlet"));

                assertEquals(200, dispatchedResponse.getStatus(), dispatcher.name());
                assertEquals("servlet", reached.get(), dispatcher.name());
            }
        }
    }

    @Test
    void securityFilterChain_shouldExposeOAuthMetadataAndReturnWwwAuthenticateOnMcp401() throws Exception {
        try (AnnotationConfigWebApplicationContext context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(TestSecurityConfiguration.class);
            context.refresh();

            FilterChainProxy filterChain =
                    context.getBean("springSecurityFilterChain", FilterChainProxy.class);

            // 未认证请求 /api/mcp/runtime 返回 401 且包含 RFC 9728 WWW-Authenticate 发现头
            MockHttpServletRequest unauthMcp = new MockHttpServletRequest("POST", "/api/mcp/runtime");
            unauthMcp.setServletPath("/api/mcp/runtime");
            unauthMcp.setScheme("http");
            unauthMcp.setServerName("10.10.1.9");
            unauthMcp.setServerPort(8080);
            MockHttpServletResponse unauthResp = new MockHttpServletResponse();
            filterChain.doFilter(unauthMcp, unauthResp, (req, resp) -> {
                throw new AssertionError("未认证 MCP 请求不应放行");
            });
            assertEquals(401, unauthResp.getStatus());
            assertEquals("Bearer resource_metadata=\"http://10.10.1.9:8080/.well-known/oauth-protected-resource\"",
                    unauthResp.getHeader("WWW-Authenticate"));

            // OAuth 公开端点匿名放行
            for (String publicPath : new String[]{
                    "/.well-known/oauth-protected-resource",
                    "/.well-known/oauth-authorization-server",
                    "/oauth2/register",
                    "/oauth2/authorize",
                    "/oauth2/token",
                    "/oauth2/revoke"
            }) {
                MockHttpServletRequest req = new MockHttpServletRequest("GET", publicPath);
                req.setServletPath(publicPath);
                MockHttpServletResponse resp = new MockHttpServletResponse();
                AtomicReference<Boolean> passed = new AtomicReference<>(false);
                filterChain.doFilter(req, resp, (r, s) -> passed.set(true));
                assertEquals(200, resp.getStatus(), publicPath);
                assertTrue(passed.get(), publicPath);
            }
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebSecurity
    @Import(SecurityConfig.class)
    static class TestSecurityConfiguration {

        @Bean
        McpProperties mcpProperties() {
            McpProperties properties = new McpProperties();
            properties.setAccessToken("test-mcp-token");
            return properties;
        }

        @Bean
        JwtTokenService jwtTokenService() {
            return mock(JwtTokenService.class);
        }

        @Bean
        PermissionContextService permissionContextService() {
            return mock(PermissionContextService.class);
        }

        @Bean
        JwtAuthenticationFilter jwtAuthenticationFilter(JwtTokenService jwtTokenService,
                                                        PermissionContextService permissionContextService) {
            return new JwtAuthenticationFilter(jwtTokenService, permissionContextService);
        }

        @Bean
        McpAccessTokenAuthenticationFilter mcpAccessTokenAuthenticationFilter(McpProperties mcpProperties) {
            return new McpAccessTokenAuthenticationFilter(mcpProperties, "test-mcp-token");
        }

        @Bean
        RestAuthenticationHandlers restAuthenticationHandlers() {
            return new RestAuthenticationHandlers(new ObjectMapper());
        }

        @Bean
        CorsConfigurationSource corsConfigurationSource() {
            return new UrlBasedCorsConfigurationSource();
        }
    }
}
