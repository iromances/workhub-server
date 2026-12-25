package cn.aslight.workhub.controller.im;

import cn.aslight.workhub.common.exception.GlobalExceptionHandler;
import cn.aslight.workhub.model.im.ImBindingListItem;
import cn.aslight.workhub.model.im.ImIdentityBindRequest;
import cn.aslight.workhub.model.im.ImIdentityView;
import cn.aslight.workhub.model.im.ImUnmappedIdentityView;
import cn.aslight.workhub.service.im.ImBindingService;
import cn.aslight.workhub.service.im.ImIdentityService;
import cn.aslight.workhub.service.im.ImIdentityService.AlreadyMappedException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.AuthenticationCredentialsNotFoundException;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** REQ-f28567e3 T-04、T-05：Agent 接入管理里账号对应的三个接口和绑定列表。契约、权限注解和失败时的 HTTP 状态；规则本身见各服务的测试。 */
class ImAdminControllerTest {
    private static final LocalDateTime BOUND_AT = LocalDateTime.of(2026, 12, 24, 11, 30);
    private static final ImIdentityView VIEW =
            new ImIdentityView("zhang.san", "张三", null, "zhangsan", "张三", "ADMIN", BOUND_AT);

    private ImIdentityService identities;
    private ImBindingService bindings;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        identities = mock(ImIdentityService.class);
        bindings = mock(ImBindingService.class);
        mockMvc = MockMvcBuilders.standaloneSetup(new ImAdminController(identities, bindings))
                .setControllerAdvice(new GlobalExceptionHandler(), new ImExceptionHandler())
                .build();
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void identitiesListsMappedAndUnmappedUsers() throws Exception {
        when(identities.listBound()).thenReturn(List.of(VIEW));
        when(identities.listUnmapped()).thenReturn(List.of(new ImUnmappedIdentityView("lisi", "李四", BOUND_AT, 3)));

        mockMvc.perform(get("/api/agents/integration/identities").principal(new TestingAuthenticationToken("admin", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.mapped[0].platformUserId").value("zhang.san"))
                .andExpect(jsonPath("$.data.mapped[0].platformDisplayName").value("张三"))
                .andExpect(jsonPath("$.data.mapped[0].platformEmail").isEmpty())
                .andExpect(jsonPath("$.data.mapped[0].username").value("zhangsan"))
                .andExpect(jsonPath("$.data.mapped[0].userDisplayName").value("张三"))
                .andExpect(jsonPath("$.data.mapped[0].source").value("ADMIN"))
                .andExpect(jsonPath("$.data.mapped[0].boundAt").isNotEmpty())
                .andExpect(jsonPath("$.data.unmapped[0].platformUserId").value("lisi"))
                .andExpect(jsonPath("$.data.unmapped[0].platformDisplayName").value("李四"))
                .andExpect(jsonPath("$.data.unmapped[0].lastSeenAt").isNotEmpty())
                .andExpect(jsonPath("$.data.unmapped[0].taskCount").value(3));
    }

    @Test
    void bindPassesTheOperatorAndClientIpAndReturnsTheMapping() throws Exception {
        when(identities.bindByAdmin("zhang.san", "zhangsan", "admin", "10.9.8.7")).thenReturn(VIEW);

        mockMvc.perform(put("/api/agents/integration/identities/{userId}", "zhang.san")
                        .principal(new TestingAuthenticationToken("admin", null))
                        .header("X-Forwarded-For", "10.9.8.7, 10.0.0.1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"zhangsan\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.platformUserId").value("zhang.san"))
                .andExpect(jsonPath("$.data.username").value("zhangsan"))
                .andExpect(jsonPath("$.data.source").value("ADMIN"))
                .andExpect(jsonPath("$.data.boundAt").isNotEmpty());
        verify(identities).bindByAdmin("zhang.san", "zhangsan", "admin", "10.9.8.7");
    }

    @Test
    void bindRejectsABlankAccountAndAMissingOrDisabledAccountAsBadRequest() throws Exception {
        // 账号为空：请求体校验就挡住，不进服务
        mockMvc.perform(put("/api/agents/integration/identities/{userId}", "zhang.san")
                        .principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\" \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").isNotEmpty());
        verifyNoInteractions(identities);

        // 账号不存在或已停用
        when(identities.bindByAdmin(eq("zhang.san"), eq("nobody"), eq("admin"), any()))
                .thenThrow(new IllegalArgumentException("WorkHub 账号不存在或已停用：nobody"));
        mockMvc.perform(put("/api/agents/integration/identities/{userId}", "zhang.san")
                        .principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"nobody\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.message").value("WorkHub 账号不存在或已停用：nobody"))
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_VALIDATION_FAILED"));
    }

    @Test
    void duplicateMappingIs409() throws Exception {
        when(identities.bindByAdmin(any(), any(), any(), any())).thenThrow(
                new AlreadyMappedException("平台用户 zhang.san 已经对应账号 lisi，请先取消原对应", "zhang.san", "zhangsan"));

        mockMvc.perform(put("/api/agents/integration/identities/{userId}", "zhang.san")
                        .principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"zhangsan\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(1))
                .andExpect(jsonPath("$.message").value("平台用户 zhang.san 已经对应账号 lisi，请先取消原对应"))
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_IDENTITY_ALREADY_MAPPED"));
    }

    @Test
    void unbindReturnsWhetherAMappingWasRemoved() throws Exception {
        // 没有转发头时记请求方的地址
        when(identities.unbind(eq("zhang.san"), eq("admin"), eq("127.0.0.1"))).thenReturn(true, false);

        for (boolean removed : new boolean[]{true, false}) {
            mockMvc.perform(delete("/api/agents/integration/identities/{userId}", "zhang.san")
                            .principal(new TestingAuthenticationToken("admin", null)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.removed").value(removed));
        }
    }

    // ================= 绑定列表（T-05） =================

    @Test
    void bindingsWrapsTheListInItems() throws Exception {
        when(bindings.listBindings()).thenReturn(List.of(new ImBindingListItem("agent-1", "石浩分身", true, "shihao", "石浩",
                "agt_shihao_001", "石浩分身", "SERVER", "ACTIVE", true, BOUND_AT, false, BOUND_AT)));

        mockMvc.perform(get("/api/agents/integration/bindings").principal(new TestingAuthenticationToken("admin", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.items[0].agentId").value("agent-1"))
                .andExpect(jsonPath("$.data.items[0].agentEnabled").value(true))
                .andExpect(jsonPath("$.data.items[0].ownerDisplayName").value("石浩"))
                .andExpect(jsonPath("$.data.items[0].platformAgentId").value("agt_shihao_001"))
                .andExpect(jsonPath("$.data.items[0].status").value("ACTIVE"))
                .andExpect(jsonPath("$.data.items[0].online").value(true))
                .andExpect(jsonPath("$.data.items[0].shared").value(false));
    }

    @Test
    void endpointsRequireImManageAuthority() {
        Set<String> expected = Set.of("identities", "bindIdentity", "unbindIdentity", "bindings");
        int found = 0;
        for (Method method : ImAdminController.class.getDeclaredMethods()) {
            if (expected.contains(method.getName())) {
                var annotation = method.getAnnotation(PreAuthorize.class);
                assertNotNull(annotation, "缺少 @PreAuthorize: " + method.getName());
                assertEquals("hasAuthority('agent:integration:manage')", annotation.value(), method.getName());
                found++;
            }
        }
        assertEquals(expected.size(), found);

        // 方法权限真的生效：没有 agent:integration:manage 就进不去
        try (var context = new AnnotationConfigApplicationContext(SecurityConfig.class)) {
            var controller = context.getBean(ImAdminController.class);
            var service = context.getBean(ImIdentityService.class);
            var bindingService = context.getBean(ImBindingService.class);
            var request = new ImIdentityBindRequest("zhangsan");
            var admin = new TestingAuthenticationToken("admin", "pw", "agent:integration:manage");

            SecurityContextHolder.getContext().setAuthentication(new TestingAuthenticationToken("someone", "pw", "agent:view"));
            assertThrows(AccessDeniedException.class, controller::identities);
            assertThrows(AccessDeniedException.class, () -> controller.bindIdentity("zhang.san", request, admin, null));
            assertThrows(AccessDeniedException.class, () -> controller.unbindIdentity("zhang.san", admin, null));
            assertThrows(AccessDeniedException.class, controller::bindings);
            verifyNoInteractions(service, bindingService);

            SecurityContextHolder.clearContext();
            assertThrows(AuthenticationCredentialsNotFoundException.class, controller::identities);

            SecurityContextHolder.getContext().setAuthentication(admin);
            when(service.listBound()).thenReturn(List.of(VIEW));
            when(service.listUnmapped()).thenReturn(List.of());
            when(bindingService.listBindings()).thenReturn(List.of());
            assertEquals(1, controller.identities().data().mapped().size());
            assertEquals(0, controller.bindings().data().items().size());
            controller.bindIdentity("zhang.san", request, admin, null);
            controller.unbindIdentity("zhang.san", admin, null);
            verify(service).bindByAdmin("zhang.san", "zhangsan", "admin", null);
            verify(service).unbind("zhang.san", "admin", null);
        }
    }

    @Configuration
    @EnableMethodSecurity
    static class SecurityConfig {
        @Bean
        ImIdentityService identities() {
            return mock(ImIdentityService.class);
        }

        @Bean
        ImBindingService bindingService() {
            return mock(ImBindingService.class);
        }

        @Bean
        ImAdminController controller(ImIdentityService identities, ImBindingService bindingService) {
            return new ImAdminController(identities, bindingService);
        }
    }
}
