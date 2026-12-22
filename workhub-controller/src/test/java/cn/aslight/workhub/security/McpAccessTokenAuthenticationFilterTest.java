package cn.aslight.workhub.security;

import cn.aslight.workhub.config.McpProperties;
import cn.aslight.workhub.model.mcp.McpCallerContext;
import cn.aslight.workhub.service.mcp.McpOAuthService;
import cn.aslight.workhub.service.mcp.McpPersonalTokenService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class McpAccessTokenAuthenticationFilterTest {

    @Test
    void employeeProofRequiresOneTurnAndRetainsEmployeeIdentity() throws Exception {
        var filter = new McpAccessTokenAuthenticationFilter(new McpProperties(), "shared");
        var employees = mock(cn.aslight.workhub.service.agent.AgentMcpAuthentication.class);
        filter.setEmployeeAuthentication(employees);
        var caller = McpCallerContext.employee("run", "employee");
        when(employees.authenticate("shared", "wh_agent_v1_proof", "turn-1")).thenReturn(caller);
        var request = new MockHttpServletRequest("POST", "/api/mcp/runtime");
        request.addHeader("Authorization", "Bearer wh_agent_v1_proof");
        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());
        assertNull(SecurityContextHolder.getContext().getAuthentication());
        request.setParameter("turn", "turn-1", "turn-2");
        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());
        assertNull(SecurityContextHolder.getContext().getAuthentication());
        request.setParameter("turn", "turn-1");
        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());
        assertEquals(caller, SecurityContextHolder.getContext().getAuthentication().getDetails());
    }

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void doFilter_shouldAuthenticateMatchingMcpToken() throws Exception {
        McpProperties properties = new McpProperties();
        properties.setAccessToken("test-mcp-token");
        McpAccessTokenAuthenticationFilter filter = new McpAccessTokenAuthenticationFilter(properties, "");
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/mcp/runtime");
        request.addHeader("Authorization", "Bearer test-mcp-token");

        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

        assertEquals("workhub-mcp", SecurityContextHolder.getContext().getAuthentication().getName());
        assertTrue(SecurityContextHolder.getContext().getAuthentication().getAuthorities().stream()
                .anyMatch(authority -> "ROLE_MCP".equals(authority.getAuthority())));
    }

    @Test
    void doFilter_shouldPreferEnvironmentTokenOverPropertyToken() throws Exception {
        McpProperties properties = new McpProperties();
        properties.setAccessToken("property-token");
        McpAccessTokenAuthenticationFilter filter =
                new McpAccessTokenAuthenticationFilter(properties, "environment-token");
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/mcp/runtime");
        request.addHeader("Authorization", "Bearer environment-token");

        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

        assertEquals("workhub-mcp", SecurityContextHolder.getContext().getAuthentication().getName());
    }

    @Test
    void doFilter_shouldNotAuthenticateWrongToken() throws Exception {
        McpProperties properties = new McpProperties();
        properties.setAccessToken("test-mcp-token");
        McpAccessTokenAuthenticationFilter filter = new McpAccessTokenAuthenticationFilter(properties, "");
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/mcp/runtime");
        request.addHeader("Authorization", "Bearer wrong-token");

        filter.doFilter(request, new MockHttpServletResponse(), new MockFilterChain());

        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void doFilter_shouldAuthenticateOAuthAndPatTokensWithCallerContext() throws Exception {
        McpProperties properties = new McpProperties();
        McpOAuthService oauthService = mock(McpOAuthService.class);
        McpPersonalTokenService patService = mock(McpPersonalTokenService.class);

        McpCallerContext oauthCaller = new McpCallerContext(
                McpCallerContext.CallerType.EXTERNAL_OAUTH, McpCallerContext.ClientTier.INTERNAL_CLIENT,
                2L, "dev_li", "李四", List.of(2L), List.of("DEV_ROLE"), "workhub-zcode", "ZCode", 99L);
        when(oauthService.authenticateAccessToken("wh_at_valid")).thenReturn(oauthCaller);

        McpCallerContext patCaller = new McpCallerContext(
                McpCallerContext.CallerType.EXTERNAL_PAT, McpCallerContext.ClientTier.INTERNAL_CLIENT,
                3L, "ops_zhang", "张工", List.of(3L), List.of("OPS"), "pat:5", "PAT(cli)", 5L);
        when(patService.authenticatePat("wh_pat_valid")).thenReturn(patCaller);

        McpAccessTokenAuthenticationFilter filter = new McpAccessTokenAuthenticationFilter(
                properties, "", oauthService, patService);

        MockHttpServletRequest oauthReq = new MockHttpServletRequest("POST", "/api/mcp/runtime");
        oauthReq.addHeader("Authorization", "Bearer wh_at_valid");
        filter.doFilter(oauthReq, new MockHttpServletResponse(), new MockFilterChain());
        assertEquals("dev_li", SecurityContextHolder.getContext().getAuthentication().getName());
        assertInstanceOf(McpCallerContext.class, SecurityContextHolder.getContext().getAuthentication().getDetails());
        assertEquals(McpCallerContext.CallerType.EXTERNAL_OAUTH,
                ((McpCallerContext) SecurityContextHolder.getContext().getAuthentication().getDetails()).callerType());

        SecurityContextHolder.clearContext();

        MockHttpServletRequest patReq = new MockHttpServletRequest("POST", "/api/mcp/runtime");
        patReq.addHeader("Authorization", "Bearer wh_pat_valid");
        filter.doFilter(patReq, new MockHttpServletResponse(), new MockFilterChain());
        assertEquals("ops_zhang", SecurityContextHolder.getContext().getAuthentication().getName());
        assertEquals(McpCallerContext.CallerType.EXTERNAL_PAT,
                ((McpCallerContext) SecurityContextHolder.getContext().getAuthentication().getDetails()).callerType());
    }
}
