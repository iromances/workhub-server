package cn.aslight.workhub;

import cn.aslight.workhub.config.McpProperties;
import cn.aslight.workhub.config.RestAuthenticationHandlers;
import cn.aslight.workhub.config.SecurityConfig;
import cn.aslight.workhub.controller.im.AgentImController;
import cn.aslight.workhub.controller.im.ImAdminController;
import cn.aslight.workhub.controller.im.ImExceptionHandler;
import cn.aslight.workhub.controller.im.ImIntegrationController;
import cn.aslight.workhub.model.agent.AgentPage;
import cn.aslight.workhub.model.im.ImAgentBindingResult;
import cn.aslight.workhub.model.im.ImAgentCreateResult;
import cn.aslight.workhub.model.im.ImAgentLinkResult;
import cn.aslight.workhub.model.im.ImAgentRenameResponse;
import cn.aslight.workhub.model.im.ImAgentStatusResponse;
import cn.aslight.workhub.model.im.ImAgentImView;
import cn.aslight.workhub.model.im.ImEmployeesResponse;
import cn.aslight.workhub.model.im.ImLinkRemovedResponse;
import cn.aslight.workhub.model.im.ImRemovedResponse;
import cn.aslight.workhub.model.system.SysUserEntity;
import cn.aslight.workhub.security.A2aAuditLogger;
import cn.aslight.workhub.security.A2aCredentialAuthenticationFilter;
import cn.aslight.workhub.security.ImIntegrationTokenFilter;
import cn.aslight.workhub.service.collaboration.A2aProperties;
import cn.aslight.workhub.service.collaboration.A2aServices;
import cn.aslight.workhub.service.collaboration.A2aTraffic;
import cn.aslight.workhub.service.collaboration.CollaborationSwitches;
import cn.aslight.workhub.security.JwtAuthenticationFilter;
import cn.aslight.workhub.security.JwtTokenService;
import cn.aslight.workhub.security.McpAccessTokenAuthenticationFilter;
import cn.aslight.workhub.service.auth.PermissionContextService;
import cn.aslight.workhub.service.im.ImBindingService;
import cn.aslight.workhub.service.im.ImIdentityService;
import cn.aslight.workhub.service.im.ImTaskService;
import cn.aslight.workhub.service.system.SysConfigService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.FilterChainProxy;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.cors.CorsConfigurationSource;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import tools.jackson.databind.ObjectMapper;

import java.util.Arrays;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * REQ-f28567e3 T-05：把正式的控制器放进真实的过滤链和方法安全里走一遍。
 *
 * <p>{@code ImIntegrationController} 类上的 @PreAuthorize 只认过滤器给出的系统身份，这在 standalone 的 MockMvc 里验不出来
 * （控制器不是 Spring Bean，方法安全不生效）。这里用真实的 {@link SecurityConfig}（含 @EnableMethodSecurity）、
 * 真实的密钥过滤器和三个正式的控制器，只有服务是替身：带正确密钥的请求要穿过过滤链、通过方法安全、进到接口方法、返回 200。
 * 不这样做的话，类上的注解一旦和过滤器的身份对不上，所有接入调用都会 403。
 */
class ImIntegrationSecurityChainTest {
    private static final String SECRET = "integration-secret";
    private static final String INTEGRATION = "Bearer " + SECRET;
    private static final String SESSION = "Bearer owner-session";
    private static final String CREDENTIAL = "whp_" + "A".repeat(43);

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void withTheRightSecretRequestsPassTheFilterChainMethodSecurityAndReachTheRealEndpoints() throws Exception {
        try (var context = context()) {
            when(context.getBean(SysConfigService.class).requireSecretValue("agent.integration", "serviceToken")).thenReturn(SECRET);
            ImBindingService bindings = context.getBean(ImBindingService.class);
            when(bindings.createAndBind(any())).thenReturn(
                    new ImAgentCreateResult("agent-1", "石浩分身", "new-provider/glm-5.3-flash", "SERVER", "ACTIVE", null));
            when(bindings.link(any(), any())).thenReturn(new ImAgentLinkResult(7L, CREDENTIAL));
            when(bindings.links("agt_shihao_001")).thenReturn(List.of());
            when(bindings.updateLink(any(), anyLong(), any())).thenReturn(new ImAgentLinkResult(7L, CREDENTIAL));
            when(bindings.revokeLink(any(), anyLong())).thenReturn(new ImLinkRemovedResponse(7L, true));
            when(bindings.bindExisting(any(), any())).thenReturn(
                    new ImAgentBindingResult("agent-1", "周报助手", null, "SERVER", "ACTIVE"));
            when(bindings.rename(any(), any())).thenReturn(new ImAgentRenameResponse("agt_shihao_001", "新名字"));
            when(bindings.state("agt_shihao_001")).thenReturn(
                    new ImAgentStatusResponse("agent-1", "SERVER", "ACTIVE", null, List.of()));
            when(bindings.remove("agt_shihao_001")).thenReturn(new ImRemovedResponse(true));
            when(bindings.employees("shihao", null)).thenReturn(new ImEmployeesResponse(
                    new ImEmployeesResponse.ImUserView("shihao", "石浩"), List.of()));
            MockMvc mvc = mvc(context);

            // Design 3.2 的六个接口和 Design 3.12 关联的四个接口，带着正确的密钥：都是 200，并且确实进到了接口方法（服务被调到）
            String owner = "\"owner\":{\"userId\":\"shihao\",\"displayName\":\"石浩\"}";
            String access = "\"access\":{\"gateway\":\"http://platform.test/agent/v1\",\"token\":\"agt-secret\"}";
            mvc.perform(post("/api/agent/integration/agents").header(HttpHeaders.AUTHORIZATION, INTEGRATION)
                            .contentType(MediaType.APPLICATION_JSON).content(
                                    "{\"agentId\":\"agt_shihao_001\",\"agentName\":\"石浩分身\"," + owner + "," + access + "}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.workhubAgentId").value("agent-1"))
                    .andExpect(jsonPath("$.data.link").isEmpty());
            mvc.perform(post("/api/agent/integration/agents/agt_shihao_001/bind").header(HttpHeaders.AUTHORIZATION, INTEGRATION)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"workhubAgentId\":\"agent-1\"," + owner + "," + access + "}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.workhubAgentId").value("agent-1"));
            mvc.perform(put("/api/agent/integration/agents/agt_shihao_001").header(HttpHeaders.AUTHORIZATION, INTEGRATION)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"agentName\":\"新名字\"}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.agentName").value("新名字"));
            mvc.perform(get("/api/agent/integration/agents/agt_shihao_001").header(HttpHeaders.AUTHORIZATION, INTEGRATION))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.status").value("ACTIVE"));
            mvc.perform(delete("/api/agent/integration/agents/agt_shihao_001").header(HttpHeaders.AUTHORIZATION, INTEGRATION))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.removed").value(true));
            mvc.perform(get("/api/agent/integration/employees").param("userId", "shihao").header(HttpHeaders.AUTHORIZATION, INTEGRATION))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.user.username").value("shihao"));
            // 关联的四个接口（Design 3.12）：同一个前缀、同一把密钥、同一道方法安全
            String link = "{\"agentId\":\"peer-local-1\",\"name\":\"本地助手\",\"type\":\"LOCAL\","
                    + "\"endpoint\":\"http://10.10.8.21:18080/agent/peer\",\"token\":\"peer-secret\"}";
            mvc.perform(post("/api/agent/integration/agents/agt_shihao_001/links").header(HttpHeaders.AUTHORIZATION, INTEGRATION)
                            .contentType(MediaType.APPLICATION_JSON).content(link))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.linkId").value(7))
                    .andExpect(jsonPath("$.data.credential").value(CREDENTIAL));
            mvc.perform(get("/api/agent/integration/agents/agt_shihao_001/links").header(HttpHeaders.AUTHORIZATION, INTEGRATION))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data").isArray());
            mvc.perform(put("/api/agent/integration/agents/agt_shihao_001/links/7").header(HttpHeaders.AUTHORIZATION, INTEGRATION)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"rotateCredential\":true}"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.linkId").value(7))
                    .andExpect(jsonPath("$.data.credential").value(CREDENTIAL));
            mvc.perform(delete("/api/agent/integration/agents/agt_shihao_001/links/7").header(HttpHeaders.AUTHORIZATION, INTEGRATION))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.linkId").value(7))
                    .andExpect(jsonPath("$.data.removed").value(true));
            verify(bindings).createAndBind(any());
            verify(bindings).bindExisting(any(), any());
            verify(bindings).rename(any(), any());
            verify(bindings).state("agt_shihao_001");
            verify(bindings).remove("agt_shihao_001");
            verify(bindings).employees("shihao", null);
            verify(bindings).link(any(), any());
            verify(bindings).links("agt_shihao_001");
            verify(bindings).updateLink(any(), anyLong(), any());
            verify(bindings).revokeLink(any(), anyLong());
        }
    }

    @Test
    void theSystemIdentityOfTheImEntryIsOnlyAcceptedWithTheSecretAndGrantsNothingElse() throws Exception {
        try (var context = context()) {
            SysConfigService configs = context.getBean(SysConfigService.class);
            ImBindingService bindings = context.getBean(ImBindingService.class);
            ImIdentityService identities = context.getBean(ImIdentityService.class);
            MockMvc mvc = mvc(context);

            // 系统里没有配置密钥：带着「正确的」密钥也是 401，到不了接口方法
            when(configs.requireSecretValue("agent.integration", "serviceToken"))
                    .thenThrow(new IllegalArgumentException("密钥配置不存在、未启用或不是加密类型：agent.integration.serviceToken"));
            mvc.perform(get("/api/agent/integration/agents/agt_shihao_001").header(HttpHeaders.AUTHORIZATION, INTEGRATION))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.data.errorCode").value("AGENT_UNAUTHORIZED"));
            // 配置了密钥：没带、带错，都是 401（上一步的桩会抛异常，换桩要用 doReturn）
            doReturn(SECRET).when(configs).requireSecretValue("agent.integration", "serviceToken");
            mvc.perform(delete("/api/agent/integration/agents/agt_shihao_001"))
                    .andExpect(status().isUnauthorized());
            mvc.perform(post("/api/agent/integration/agents").header(HttpHeaders.AUTHORIZATION, "Bearer wrong")
                            .contentType(MediaType.APPLICATION_JSON).content("{\"agentId\":\"agt_shihao_001\"}"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.data.errorCode").value("AGENT_UNAUTHORIZED"));
            verify(bindings, never()).createAndBind(any());
            verify(bindings, never()).remove(any());
            // 关联的接口在同一个前缀下：过滤器按前缀把关，没带密钥同样 401，到不了接口方法
            mvc.perform(get("/api/agent/integration/agents/x/links"))
                    .andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.data.errorCode").value("AGENT_UNAUTHORIZED"));
            mvc.perform(post("/api/agent/integration/agents/x/links").contentType(MediaType.APPLICATION_JSON).content("{}"))
                    .andExpect(status().isUnauthorized());
            verify(bindings, never()).links(any());
            verify(bindings, never()).link(any(), any());

            // 接入密钥不是登录态：登录态接口不在这个前缀下，不认它，没登录就是 401
            mvc.perform(get("/api/agents/agent-1/integration").header(HttpHeaders.AUTHORIZATION, INTEGRATION))
                    .andExpect(status().isUnauthorized());
        }
    }

    @Test
    void loggedInEndpointsRequireALoginAndTheirOwnPermissions() throws Exception {
        try (var context = context()) {
            PermissionContextService permissions = context.getBean(PermissionContextService.class);
            JwtTokenService jwt = context.getBean(JwtTokenService.class);
            ImBindingService bindings = context.getBean(ImBindingService.class);
            ImTaskService tasks = context.getBean(ImTaskService.class);
            MockMvc mvc = mvc(context);

            // 归属人：只有 agent:view
            login(jwt, permissions, "owner-session", "shihao", 1L, "agent:view");
            when(bindings.agentIm("agent-1", "shihao")).thenReturn(new ImAgentImView("agent-1", "周报助手", false, false, null));
            mvc.perform(get("/api/agents/agent-1/integration").header(HttpHeaders.AUTHORIZATION, SESSION))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.bound").value(false))
                    .andExpect(jsonPath("$.data.binding").isEmpty());
            // 没登录：401
            mvc.perform(get("/api/agents/agent-1/integration")).andExpect(status().isUnauthorized());
            // 归属人能看这个员工的关联（是不是归属人在服务里判断）；接入管理页的清单和解除关联要 agent:integration:manage，是 403
            when(bindings.agentLinks("agent-1", "shihao")).thenReturn(List.of());
            mvc.perform(get("/api/agents/agent-1/integration/links").header(HttpHeaders.AUTHORIZATION, SESSION))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data").isArray());
            mvc.perform(get("/api/agents/integration/links").header(HttpHeaders.AUTHORIZATION, SESSION))
                    .andExpect(status().isForbidden());
            mvc.perform(delete("/api/agents/agent-1/integration/links/7").header(HttpHeaders.AUTHORIZATION, SESSION))
                    .andExpect(status().isForbidden());
            // 归属人没有 agent:task:view、agent:integration:manage：任务列表、绑定列表、手工绑定都是 403，服务没被调到
            mvc.perform(get("/api/agents/agent-1/integration/tasks").header(HttpHeaders.AUTHORIZATION, SESSION))
                    .andExpect(status().isForbidden());
            mvc.perform(get("/api/agents/integration/bindings").header(HttpHeaders.AUTHORIZATION, SESSION))
                    .andExpect(status().isForbidden());
            mvc.perform(post("/api/agents/agent-1/integration/bind-manual").header(HttpHeaders.AUTHORIZATION, SESSION)
                            .contentType(MediaType.APPLICATION_JSON).content("{\"gateway\":\"http://platform.test\",\"token\":\"agt-secret\"}"))
                    .andExpect(status().isForbidden());
            mvc.perform(get("/api/agents/integration/identities").header(HttpHeaders.AUTHORIZATION, SESSION))
                    .andExpect(status().isForbidden());
            verify(tasks, never()).listTasks(any(), any(), anyInt(), anyInt());
            verify(bindings, never()).listBindings();
            verify(bindings, never()).bindManual(any(), any(), any(), any());
            verify(bindings, never()).activeLinks();
            verify(bindings, never()).revokeLinkByAdmin(any(), anyLong(), any());

            // 管理员：有 agent:integration:manage 和 agent:task:view
            login(jwt, permissions, "admin-session", "admin", 2L, "agent:view", "agent:task:view", "agent:integration:manage");
            when(bindings.listBindings()).thenReturn(List.of());
            when(tasks.listTasks(any(), any(), anyInt(), anyInt())).thenReturn(new AgentPage<>(0, List.of()));
            mvc.perform(get("/api/agents/integration/bindings").header(HttpHeaders.AUTHORIZATION, "Bearer admin-session"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.items").isArray());
            mvc.perform(get("/api/agents/agent-1/integration/tasks").header(HttpHeaders.AUTHORIZATION, "Bearer admin-session"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.total").value(0));
            mvc.perform(get("/api/agents/agent-1/integration").header(HttpHeaders.AUTHORIZATION, "Bearer admin-session"))
                    .andExpect(status().isOk());
            // 关联清单归接入管理：字面路径不会被 /api/agents/{agentId}/integration/links 当成 agentId=integration 接走；
            // 解除关联的操作人是登录的管理员
            when(bindings.activeLinks()).thenReturn(List.of());
            when(bindings.revokeLinkByAdmin("agent-1", 7L, "admin")).thenReturn(new ImLinkRemovedResponse(7L, true));
            mvc.perform(get("/api/agents/integration/links").header(HttpHeaders.AUTHORIZATION, "Bearer admin-session"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data").isArray());
            mvc.perform(delete("/api/agents/agent-1/integration/links/7").header(HttpHeaders.AUTHORIZATION, "Bearer admin-session"))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.linkId").value(7))
                    .andExpect(jsonPath("$.data.removed").value(true));
            verify(bindings).activeLinks();
            verify(bindings, never()).agentLinks(eq("integration"), any());
            verify(bindings).revokeLinkByAdmin("agent-1", 7L, "admin");
        }
    }

    private static void login(JwtTokenService jwt, PermissionContextService permissions, String session, String userName,
                              long id, String... authorities) {
        when(jwt.parseUsername(session)).thenReturn(userName);
        SysUserEntity user = new SysUserEntity();
        user.setId(id);
        user.setUserName(userName);
        when(permissions.requireActiveUser(userName)).thenReturn(user);
        when(permissions.authorities(id)).thenReturn(Arrays.stream(authorities)
                .map(authority -> (GrantedAuthority) new SimpleGrantedAuthority(authority)).toList());
    }

    private static MockMvc mvc(AnnotationConfigWebApplicationContext context) {
        return MockMvcBuilders.webAppContextSetup(context)
                .addFilters(context.getBean("springSecurityFilterChain", FilterChainProxy.class))
                .build();
    }

    private static AnnotationConfigWebApplicationContext context() {
        var context = new AnnotationConfigWebApplicationContext();
        context.setServletContext(new MockServletContext());
        context.register(ChainConfiguration.class);
        context.refresh();
        return context;
    }

    /** 真实的过滤链、方法安全和三个正式的控制器；密钥、登录态与服务是替身。 */
    @Configuration(proxyBeanMethods = false)
    @EnableWebSecurity
    @EnableWebMvc
    @Import({SecurityConfig.class, ImIntegrationController.class, AgentImController.class, ImAdminController.class,
            ImExceptionHandler.class})
    static class ChainConfiguration {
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
        SysConfigService sysConfigService() {
            return mock(SysConfigService.class);
        }

        @Bean
        ImIntegrationTokenFilter imIntegrationTokenFilter(SysConfigService sysConfigService) {
            return new ImIntegrationTokenFilter(sysConfigService, new ObjectMapper());
        }

        @Bean
        A2aCredentialAuthenticationFilter a2aCredentialAuthenticationFilter() {
            // 与生产过滤链相同，A2A 开关关闭，IM 请求不应进入 A2A 的鉴权与审计。
            return new A2aCredentialAuthenticationFilter(mock(A2aServices.class), mock(A2aTraffic.class),
                    new A2aProperties("", "", 20, 20, 1800, "", false, false),
                    new CollaborationSwitches(false, false, false, false, false),
                    mock(A2aAuditLogger.class), new ObjectMapper());
        }

        @Bean
        RestAuthenticationHandlers restAuthenticationHandlers() {
            return new RestAuthenticationHandlers(new ObjectMapper());
        }

        @Bean
        CorsConfigurationSource corsConfigurationSource() {
            return new UrlBasedCorsConfigurationSource();
        }

        @Bean
        ImBindingService imBindingService() {
            return mock(ImBindingService.class);
        }

        @Bean
        ImIdentityService imIdentityService() {
            return mock(ImIdentityService.class);
        }

        @Bean
        ImTaskService imTaskService() {
            return mock(ImTaskService.class);
        }
    }
}
