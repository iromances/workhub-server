package cn.aslight.workhub;

import cn.aslight.workhub.config.CorsConfig;
import cn.aslight.workhub.config.McpProperties;
import cn.aslight.workhub.config.RestAuthenticationHandlers;
import cn.aslight.workhub.config.SecurityConfig;
import cn.aslight.workhub.controller.mcp.McpGovernanceController;
import cn.aslight.workhub.controller.mcp.McpResourceController;
import cn.aslight.workhub.model.mcp.McpPersonalTokenContextResponse;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.security.ImIntegrationTokenFilter;
import cn.aslight.workhub.security.A2aAuditLogger;
import cn.aslight.workhub.security.A2aCredentialAuthenticationFilter;
import cn.aslight.workhub.security.JwtAuthenticationFilter;
import cn.aslight.workhub.security.JwtTokenService;
import cn.aslight.workhub.security.McpAccessTokenAuthenticationFilter;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.collaboration.A2aProperties;
import cn.aslight.workhub.service.collaboration.A2aServices;
import cn.aslight.workhub.service.collaboration.A2aTraffic;
import cn.aslight.workhub.service.collaboration.CollaborationSwitches;
import cn.aslight.workhub.service.mcp.McpPersonalTokenService;
import cn.aslight.workhub.service.system.SysConfigService;
import jakarta.servlet.DispatcherType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class SecurityConfigTest {

    /** A2A 入口的审计日志写到这里，不落在运行目录。 */
    @TempDir
    static Path temp;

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
    void imIntegrationTokenFilterRegistration_shouldDisableServletRegistration() {
        ImIntegrationTokenFilter filter = mock(ImIntegrationTokenFilter.class);

        FilterRegistrationBean<ImIntegrationTokenFilter> registration =
                securityConfig.imIntegrationTokenFilterRegistration(filter);

        assertFalse(registration.isEnabled());
        assertSame(filter, registration.getFilter());
    }

    /**
     * REQ-f28567e3 T-03：/api/agent/integration/** 在公开路径清单里，由 ImIntegrationTokenFilter 按约定密钥把关。
     * 没带、带错、系统里没有配置密钥都是 401；带对了才放行，主体是固定的系统主体；其他入口不受影响。
     */
    @Test
    void securityFilterChain_shouldGuardImIntegrationWithTheSharedSecretAndLeaveOtherEntriesUnchanged() throws Exception {
        try (AnnotationConfigWebApplicationContext context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(TestSecurityConfiguration.class);
            context.refresh();

            FilterChainProxy filterChain =
                    context.getBean("springSecurityFilterChain", FilterChainProxy.class);
            SysConfigService configs = context.getBean(SysConfigService.class);

            // 系统里没有配置密钥（不存在、未启用或不是加密类型）：带着正确的密钥也一律 401
            when(configs.requireSecretValue("agent.integration", "serviceToken"))
                    .thenThrow(new IllegalArgumentException("密钥配置不存在、未启用或不是加密类型：agent.integration.serviceToken"));
            assertImRejected(filterChain, imRequest(null));
            assertImRejected(filterChain, imRequest("Bearer integration-secret"));

            // 配置了密钥：没带、带错、带的是别的认证方式，都是 401（上一句桩会抛错，这里换一种写法重设）
            doReturn("integration-secret").when(configs).requireSecretValue("agent.integration", "serviceToken");
            assertImRejected(filterChain, imRequest(null));
            assertImRejected(filterChain, imRequest("Bearer wrong"));
            assertImRejected(filterChain, imRequest("Basic aW06c2VjcmV0"));
            // 带登录令牌也不行：Agent 接入入口只认约定密钥，不借用登录态
            when(context.getBean(JwtTokenService.class).parseUsername("test-session")).thenReturn("dev_li");
            SysUserEntity dev = new SysUserEntity();
            dev.setId(2L);
            dev.setUserName("dev_li");
            when(context.getBean(PermissionContextService.class).requireActiveUser("dev_li")).thenReturn(dev);
            assertImRejected(filterChain, imRequest("Bearer test-session"));

            // 带对了进入后面的处理，主体是固定的系统主体
            MockHttpServletRequest allowed = imRequest("Bearer integration-secret");
            AtomicReference<Authentication> authentication = new AtomicReference<>();
            MockHttpServletResponse allowedResponse = new MockHttpServletResponse();
            filterChain.doFilter(allowed, allowedResponse,
                    (servletRequest, servletResponse) ->
                            authentication.set(SecurityContextHolder.getContext().getAuthentication()));
            assertEquals(200, allowedResponse.getStatus());
            assertEquals(ImIntegrationTokenFilter.SYSTEM_PRINCIPAL, authentication.get().getName());
            // 路径里带分号参数的写法进不了过滤链：Spring Security 的防火墙直接以 400 拒绝，同样到不了后面的处理
            // （过滤器自己对这种写法的判断见 ImIntegrationTokenFilterTest）
            MockHttpServletRequest parameterized = im("/api/agent/integration;x=1/agents", null);
            MockHttpServletResponse parameterizedResponse = new MockHttpServletResponse();
            AtomicReference<Boolean> parameterizedReached = new AtomicReference<>(false);
            filterChain.doFilter(parameterized, parameterizedResponse,
                    (servletRequest, servletResponse) -> parameterizedReached.set(true));
            assertEquals(400, parameterizedResponse.getStatus());
            assertFalse(parameterizedReached.get());

            // 该前缀之外不受影响：登录态接口照旧要登录，提示来自登录入口，不是接入平台的错误码
            clearInvocations(configs);
            for (String header : new String[]{null, "Bearer integration-secret"}) {
                MockHttpServletRequest anonymous = new MockHttpServletRequest("GET", "/api/agents/agent-1");
                anonymous.setServletPath("/api/agents/agent-1");
                if (header != null) {
                    anonymous.addHeader("Authorization", header);
                }
                MockHttpServletResponse anonymousResponse = new MockHttpServletResponse();
                filterChain.doFilter(anonymous, anonymousResponse,
                        (servletRequest, servletResponse) -> {
                            throw new AssertionError("未登录的请求不应到达 Servlet");
                        });
                assertEquals(401, anonymousResponse.getStatus());
                assertTrue(anonymousResponse.getContentAsString().contains("登录已失效"), anonymousResponse.getContentAsString());
            }

            // MCP 运行时照旧只认 MCP 令牌；公开路径照旧公开
            MockHttpServletRequest mcp = new MockHttpServletRequest("POST", "/api/mcp/runtime");
            mcp.setServletPath("/api/mcp/runtime");
            mcp.addHeader("Authorization", "Bearer test-mcp-token");
            AtomicReference<Authentication> mcpAuthentication = new AtomicReference<>();
            MockHttpServletResponse mcpResponse = new MockHttpServletResponse();
            filterChain.doFilter(mcp, mcpResponse,
                    (servletRequest, servletResponse) ->
                            mcpAuthentication.set(SecurityContextHolder.getContext().getAuthentication()));
            assertEquals(200, mcpResponse.getStatus());
            assertEquals("workhub-mcp", mcpAuthentication.get().getName());

            MockHttpServletRequest ping = new MockHttpServletRequest("GET", "/api/system/ping");
            ping.setServletPath("/api/system/ping");
            MockHttpServletResponse pingResponse = new MockHttpServletResponse();
            AtomicReference<Boolean> pingPassed = new AtomicReference<>(false);
            filterChain.doFilter(ping, pingResponse, (servletRequest, servletResponse) -> pingPassed.set(true));
            assertEquals(200, pingResponse.getStatus());
            assertTrue(pingPassed.get());

            // 以上前缀之外的请求都没有去读接入密钥
            verify(configs, never()).requireSecretValue(any(), any());
        }
    }

    private static MockHttpServletRequest imRequest(String authorization) {
        return im("/api/agent/integration/agents", authorization);
    }

    private static MockHttpServletRequest im(String path, String authorization) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", path);
        request.setServletPath(path);
        if (authorization != null) {
            request.addHeader("Authorization", authorization);
        }
        return request;
    }

    private static void assertImRejected(FilterChainProxy filterChain, MockHttpServletRequest request) throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();
        AtomicReference<Boolean> reached = new AtomicReference<>(false);
        filterChain.doFilter(request, response, (servletRequest, servletResponse) -> reached.set(true));
        assertEquals(401, response.getStatus());
        assertFalse(reached.get(), "没通过密钥校验的接入平台请求不应放行");
        assertTrue(response.getContentAsString().contains("\"data\":{\"errorCode\":\"AGENT_UNAUTHORIZED\"}"),
                response.getContentAsString());
    }

    @Test
    void a2aCredentialAuthenticationFilterRegistration_shouldDisableServletRegistration() {
        A2aCredentialAuthenticationFilter filter = mock(A2aCredentialAuthenticationFilter.class);

        FilterRegistrationBean<A2aCredentialAuthenticationFilter> registration =
                securityConfig.a2aCredentialAuthenticationFilterRegistration(filter);

        assertFalse(registration.isEnabled());
        assertSame(filter, registration.getFilter());
    }

    /** A2A 入口不走门户登录：/a2a/** 全部交给 A2A 凭据过滤器，wh_a2a_ 令牌不会被当成 JWT；入口开关关闭时一律 404。 */
    @Test
    void securityFilterChain_shouldRouteA2aToCredentialFilterAndStayClosedByDefault() throws Exception {
        try (AnnotationConfigWebApplicationContext context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(TestSecurityConfiguration.class);
            context.refresh();

            FilterChainProxy filterChain =
                    context.getBean("springSecurityFilterChain", FilterChainProxy.class);
            for (String[] call : new String[][]{
                    {"GET", "/a2a/abc123/.well-known/agent-card.json"},
                    {"POST", "/a2a/abc123/message:send"},
                    {"GET", "/a2a/abc123/tasks/t1"},
                    {"POST", "/a2a/abc123/tasks/t1:cancel"}
            }) {
                MockHttpServletRequest request = new MockHttpServletRequest(call[0], call[1]);
                request.setServletPath(call[1]);
                request.setContentType("application/a2a+json");
                request.addHeader("A2A-Version", "1.0");
                request.addHeader("Authorization", "Bearer wh_a2a_not-a-jwt");
                MockHttpServletResponse response = new MockHttpServletResponse();
                AtomicReference<Boolean> reached = new AtomicReference<>(false);
                filterChain.doFilter(request, response,
                        (servletRequest, servletResponse) -> reached.set(true));

                assertEquals(404, response.getStatus(), call[1]);
                assertTrue(response.getContentAsString().contains("SERVICE_NOT_FOUND"), call[1]);
                assertFalse(reached.get(), call[1]);
            }

            // 入口不参与跨域：带 Origin 的请求（含预检）到不了 A2A 过滤器。
            for (String[] call : new String[][]{
                    {"GET", "/a2a/abc123/.well-known/agent-card.json"},
                    {"OPTIONS", "/a2a/abc123/message:send"}
            }) {
                MockHttpServletRequest cross = new MockHttpServletRequest(call[0], call[1]);
                cross.setServletPath(call[1]);
                cross.addHeader("Origin", "http://portal.example.test");
                if ("OPTIONS".equals(call[0])) cross.addHeader("Access-Control-Request-Method", "POST");
                MockHttpServletResponse crossResponse = new MockHttpServletResponse();
                AtomicReference<Boolean> reached = new AtomicReference<>(false);
                filterChain.doFilter(cross, crossResponse,
                        (servletRequest, servletResponse) -> reached.set(true));
                assertEquals(403, crossResponse.getStatus(), call[0] + " " + call[1]);
                assertFalse(reached.get(), call[0] + " " + call[1]);
            }

            // 入口以外的路径照旧要求门户登录，跨域策略不变（按来源回显）。
            MockHttpServletRequest other = new MockHttpServletRequest("GET", "/api/agents");
            other.setServletPath("/api/agents");
            other.addHeader("Origin", "http://portal.example.test");
            MockHttpServletResponse otherResponse = new MockHttpServletResponse();
            filterChain.doFilter(other, otherResponse,
                    (servletRequest, servletResponse) -> { throw new AssertionError("未登录的业务请求不应到达 Servlet"); });
            assertEquals(401, otherResponse.getStatus());
            assertEquals("http://portal.example.test", otherResponse.getHeader("Access-Control-Allow-Origin"));
        }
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

    @Test
    void personalTokenContext_shouldUseLoggedInIdentityWithoutGrantingGovernanceAccess() throws Exception {
        try (var context = new AnnotationConfigWebApplicationContext()) {
            context.setServletContext(new MockServletContext());
            context.register(TestSecurityConfiguration.class, PersonalTokenControllerConfiguration.class);
            context.refresh();
            SysUserEntity user = new SysUserEntity();
            user.setId(2L);
            user.setUserName("dev_li");
            when(context.getBean(JwtTokenService.class).parseUsername("test-session")).thenReturn("dev_li");
            var permissions = context.getBean(PermissionContextService.class);
            when(permissions.requireActiveUser("dev_li")).thenReturn(user);
            when(permissions.authorities(2L)).thenReturn(List.of());
            var service = context.getBean(McpPersonalTokenService.class);
            when(service.myContext(eq("dev_li"), any())).thenReturn(new McpPersonalTokenContextResponse(
                    List.of("INTERNAL_CLIENT"), false, true, true, "https://workhub.example.test/api/mcp/runtime"));
            var mvc = MockMvcBuilders.standaloneSetup(context.getBean(McpGovernanceController.class),
                            context.getBean(McpResourceController.class))
                    .addFilters(context.getBean("springSecurityFilterChain", FilterChainProxy.class))
                    .build();
            String path = "/api/mcp/personal-tokens/context";
            mvc.perform(get(path)).andExpect(status().isUnauthorized());
            mvc.perform(get(path).header("Authorization", "Bearer test-mcp-token")).andExpect(status().isUnauthorized());
            mvc.perform(get(path).param("userName", "admin").header("Authorization", "Bearer test-session"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.length()").value(5))
                    .andExpect(jsonPath("$.data.clientTiers[0]").value("INTERNAL_CLIENT"))
                    .andExpect(jsonPath("$.data.hasTokens").value(false))
                    .andExpect(jsonPath("$.data.externalMcpEnabled").value(true))
                    .andExpect(jsonPath("$.data.patEnabled").value(true))
                    .andExpect(jsonPath("$.data.mcpEndpoint").value("https://workhub.example.test/api/mcp/runtime"));
            for (String scope : List.of("resources", "bastions", "catalog", "access", "audits",
                    "governance/config", "governance/role-policies", "governance/oauth-clients")) {
                mvc.perform(get("/api/mcp/" + scope).header("Authorization", "Bearer test-session"))
                        .andExpect(status().isForbidden());
            }
            mvc.perform(post("/api/mcp/personal-tokens/42/revoke").param("isAdmin", "true")
                            .header("Authorization", "Bearer test-session"))
                    .andExpect(status().isOk());
            verify(service).revokeMyToken(eq("dev_li"), eq(42L), eq(false), any());
            when(permissions.authorities(2L)).thenReturn(List.of(new SimpleGrantedAuthority("ops:mcp-governance:manage")));
            mvc.perform(post("/api/mcp/personal-tokens/42/revoke").header("Authorization", "Bearer test-session"))
                    .andExpect(status().isOk());
            verify(service).revokeMyToken(eq("dev_li"), eq(42L), eq(true), any());
        }
    }

    @Configuration(proxyBeanMethods = false)
    static class PersonalTokenControllerConfiguration {
        @Bean
        McpPersonalTokenService personalTokenService() {
            return mock(McpPersonalTokenService.class);
        }

        @Bean
        McpGovernanceController governanceController(McpPersonalTokenService service) {
            return new McpGovernanceController(null, null, null, null, null, service, null);
        }

        @Bean
        McpResourceController resourceController() {
            return new McpResourceController(null, null, null, null, null);
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableWebSecurity
    @Import({SecurityConfig.class, CorsConfig.class})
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

        /** 系统配置是替身：默认没有配置接入密钥，各用例按需要再给出密钥。 */
        @Bean
        SysConfigService sysConfigService() {
            return mock(SysConfigService.class);
        }

        @Bean
        ImIntegrationTokenFilter imIntegrationTokenFilter(SysConfigService sysConfigService) {
            return new ImIntegrationTokenFilter(sysConfigService, new ObjectMapper());
        }

        /** 真实的 A2A 入口过滤器，各开关保持关闭；鉴权与限流的协作者在这里用不到。 */
        @Bean
        A2aCredentialAuthenticationFilter a2aCredentialAuthenticationFilter() {
            return new A2aCredentialAuthenticationFilter(mock(A2aServices.class), mock(A2aTraffic.class),
                    new A2aProperties("", "", 20, 20, 1800, "", false, false),
                    new CollaborationSwitches(false, false, false, false, false),
                    new A2aAuditLogger(temp.resolve("a2a-audit.jsonl")), new ObjectMapper());
        }

        @Bean
        RestAuthenticationHandlers restAuthenticationHandlers() {
            return new RestAuthenticationHandlers(new ObjectMapper());
        }
    }
}
