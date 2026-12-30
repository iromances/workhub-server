package cn.aslight.workhub.security;

import cn.aslight.workhub.service.system.SysConfigService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** REQ-f28567e3 T-03：Agent 接入系统间入口的密钥过滤器。约定密钥放行并换成固定的系统主体，其余一律 401，默认拒绝。 */
class ImIntegrationTokenFilterTest {
    private static final String SECRET = "integration-inbound-secret";

    private final SysConfigService configs = mock(SysConfigService.class);
    private final ImIntegrationTokenFilter filter = new ImIntegrationTokenFilter(configs, new ObjectMapper());

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void passesWithTheConfiguredSecretAndSetsTheSystemPrincipal() throws Exception {
        when(configs.requireSecretValue("agent.integration", "serviceToken")).thenReturn(SECRET);

        // 认证方式的名称不分大小写，密钥首尾的空白不算密钥的一部分
        for (String header : List.of("Bearer " + SECRET, "bearer   " + SECRET + "  ")) {
            AtomicReference<Authentication> seen = new AtomicReference<>();
            var response = new MockHttpServletResponse();

            filter.doFilter(request("POST", "/api/agent/integration/agents", header), response,
                    (req, res) -> seen.set(SecurityContextHolder.getContext().getAuthentication()));

            assertEquals(200, response.getStatus(), header);
            assertEquals(ImIntegrationTokenFilter.SYSTEM_PRINCIPAL, seen.get().getName());
            assertNull(seen.get().getCredentials());
            assertEquals(List.of(ImIntegrationTokenFilter.SYSTEM_AUTHORITY), seen.get().getAuthorities().stream().map(a -> a.getAuthority()).toList());
        }
    }

    @Test
    void rejectsMissingWrongAndUnconfiguredSecretTheSameWay() throws Exception {
        when(configs.requireSecretValue("agent.integration", "serviceToken")).thenReturn(SECRET);

        // 没带密钥：不去读配置，直接拒绝
        assertRejected(request("POST", "/api/agent/integration/agents", null));
        assertRejected(request("POST", "/api/agent/integration/agents", "Basic aW06c2VjcmV0"));
        assertRejected(request("POST", "/api/agent/integration/agents", "Bearer   "));
        verify(configs, never()).requireSecretValue(any(), any());

        // 密钥不对
        assertRejected(request("POST", "/api/agent/integration/agents", "Bearer wrong"));
        assertRejected(request("POST", "/api/agent/integration/agents", "Bearer " + SECRET + "x"));
        assertRejected(request("POST", "/api/agent/integration/agents", "Bearer x" + SECRET));

        // 系统里没有配置密钥：不存在、未启用、不是加密类型时 requireSecretValue 抛错，带着“正确”的密钥也拒绝
        when(configs.requireSecretValue("agent.integration", "serviceToken"))
                .thenThrow(new IllegalArgumentException("密钥配置不存在、未启用或不是加密类型：agent.integration.serviceToken"));
        assertRejected(request("POST", "/api/agent/integration/agents", "Bearer " + SECRET));
        // 配置了但值是空白，等于没有配置（上一句桩会抛错，这里换一种写法重设）
        doReturn("   ").when(configs).requireSecretValue("agent.integration", "serviceToken");
        assertRejected(request("POST", "/api/agent/integration/agents", "Bearer " + SECRET));
    }

    @Test
    void guardsOnlyTheIntegrationPrefix() throws Exception {
        // 前缀之外：不看密钥，原样放行，也不去读配置（含同一批需求里登录态的 /api/agents/integration/...）
        for (String path : List.of("/api/agents/agent-1", "/api/agents/integration/identities", "/api/mcp/runtime", "/api/system/ping",
                "/api/agent", "/api/agent/integrations", "/api/agent/integrationx", "/API/AGENT/INTEGRATION/agents")) {
            assertTrue(passes(request("POST", path, null)), path);
            assertTrue(passes(request("POST", path, "Bearer " + SECRET)), path);
        }

        // 前缀之内：前缀本身、带斜杠的子路径、路径参数、编码过的字符、连续斜杠、带应用上下文路径的，都算
        for (String path : List.of("/api/agent/integration", "/api/agent/integration/", "/api/agent/integration/agents/agt-1/bind",
                "/api/agent/integration;x=1/agents", "/api/agent/integration/%61gents", "/api/agent//integration/agents",
                "/api/agent/integration/%zz")) {
            assertEquals(401, status(request("POST", path, null)), path);
        }
        var contextual = request("POST", "/workhub/api/agent/integration/agents", null);
        contextual.setContextPath("/workhub");
        assertEquals(401, status(contextual));

        // 原样路径看不出来、容器规范化后落在前缀里的，也要拦
        var disguised = request("POST", "/api/mcp/../agent/integration/agents", null);
        disguised.setServletPath("/api/agent/integration/agents");
        assertEquals(401, status(disguised));

        verify(configs, never()).requireSecretValue(any(), any());
    }

    @Test
    void rejectsEvenWhenAnEarlierFilterAuthenticatedTheRequest() throws Exception {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("shihao", "pw", List.of()));

        // 带的是登录令牌而不是约定密钥：拒绝，并且不留下那个登录态
        assertEquals(401, status(request("POST", "/api/agent/integration/agents", "Bearer user-jwt")));
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    @Test
    void readsTheSecretOnEveryRequestSoChangesTakeEffectImmediately() throws Exception {
        when(configs.requireSecretValue("agent.integration", "serviceToken")).thenReturn("old-secret", "new-secret");

        assertEquals(200, status(request("POST", "/api/agent/integration/agents", "Bearer old-secret")));
        assertEquals(401, status(request("POST", "/api/agent/integration/agents", "Bearer old-secret")));
        verify(configs, times(2)).requireSecretValue("agent.integration", "serviceToken");
    }

    private static MockHttpServletRequest request(String method, String path, String authorization) {
        var request = new MockHttpServletRequest(method, path);
        request.setServletPath(path);
        if (authorization != null) {
            request.addHeader("Authorization", authorization);
        }
        return request;
    }

    private void assertRejected(MockHttpServletRequest request) throws Exception {
        var response = new MockHttpServletResponse();
        AtomicReference<Boolean> reached = new AtomicReference<>(false);

        filter.doFilter(request, response, (req, res) -> reached.set(true));

        assertEquals(401, response.getStatus());
        assertEquals("Bearer", response.getHeader("WWW-Authenticate"));
        assertTrue(response.getContentType().startsWith("application/json"));
        assertEquals("{\"code\":1,\"message\":\"" + ImIntegrationTokenFilter.UNAUTHORIZED_MESSAGE
                + "\",\"data\":{\"errorCode\":\"AGENT_UNAUTHORIZED\"}}", response.getContentAsString());
        assertFalse(reached.get(), "请求没有继续往下走");
        assertNull(SecurityContextHolder.getContext().getAuthentication());
    }

    private boolean passes(MockHttpServletRequest request) throws Exception {
        AtomicReference<Boolean> reached = new AtomicReference<>(false);
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> reached.set(true));
        assertEquals(200, response.getStatus());
        return reached.get();
    }

    private int status(MockHttpServletRequest request) throws Exception {
        var response = new MockHttpServletResponse();
        filter.doFilter(request, response, (req, res) -> {
        });
        return response.getStatus();
    }
}
