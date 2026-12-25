package cn.aslight.workhub.controller.im;

import cn.aslight.workhub.common.exception.GlobalExceptionHandler;
import cn.aslight.workhub.model.agent.AgentPage;
import cn.aslight.workhub.model.im.ImAgentImView;
import cn.aslight.workhub.model.im.ImAgentLinkView;
import cn.aslight.workhub.model.im.ImBindingDetailView;
import cn.aslight.workhub.model.im.ImGroupView;
import cn.aslight.workhub.model.im.ImLinkRemovedResponse;
import cn.aslight.workhub.model.im.ImManualBindRequest;
import cn.aslight.workhub.model.im.ImSharedRequest;
import cn.aslight.workhub.model.im.ImTaskView;
import cn.aslight.workhub.service.im.ImBindingService;
import cn.aslight.workhub.service.im.ImBindingService.BindingException;
import cn.aslight.workhub.service.im.ImTaskService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.Method;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * REQ-f28567e3 T-05、T-08：数字员工的 Agent 接入相关的登录态接口（Design 3.4）。契约、各自的权限注解、失败时的错误码；
 * 规则本身见 ImBindingServiceTest、ImTaskServiceTest。未登录、带了密钥但没登录态时进不来，见 bootstrap 模块的 ImIntegrationSecurityChainTest。
 */
class AgentImControllerTest {
    private static final LocalDateTime T0 = LocalDateTime.of(2026, 12, 24, 11, 30);
    private static final ImAgentImView UNBOUND = new ImAgentImView("agent-1", "周报助手", false, false, null);
    private static final ImAgentImView BOUND = new ImAgentImView("agent-1", "周报助手", true, true, new ImBindingDetailView(
            "agt_shihao_001", "石浩分身", "SERVER", "ACTIVE", true, T0, T0,
            List.of(new ImGroupView("grp_workhub", "WorkHub分身联调测试"))));
    private static final ImTaskView TASK = new ImTaskView(7L, "tsk_1", "grp_workhub", "WorkHub分身联调测试", "shihao", "石浩",
            "ACCEPTED", "@石浩分身 在吗", null, null, null, T0, T0, null, null, null);

    private final ImBindingService bindings = mock(ImBindingService.class);
    private final ImTaskService tasks = mock(ImTaskService.class);
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(new AgentImController(bindings, tasks))
                .setControllerAdvice(new GlobalExceptionHandler(), new ImExceptionHandler())
                .build();
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void imReturnsTheStatusAndAnUnboundAgentIsNotANotFound() throws Exception {
        when(bindings.agentIm("agent-1", "shihao")).thenReturn(UNBOUND);
        mockMvc.perform(get("/api/agents/{agentId}/integration", "agent-1").principal(new TestingAuthenticationToken("shihao", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.agentId").value("agent-1"))
                .andExpect(jsonPath("$.data.agentName").value("周报助手"))
                .andExpect(jsonPath("$.data.shared").value(false))
                .andExpect(jsonPath("$.data.bound").value(false))
                .andExpect(jsonPath("$.data.binding").isEmpty());

        when(bindings.agentIm("agent-1", "shihao")).thenReturn(BOUND);
        mockMvc.perform(get("/api/agents/{agentId}/integration", "agent-1").principal(new TestingAuthenticationToken("shihao", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.shared").value(true))
                .andExpect(jsonPath("$.data.bound").value(true))
                .andExpect(jsonPath("$.data.binding.platformAgentId").value("agt_shihao_001"))
                .andExpect(jsonPath("$.data.binding.platformAgentName").value("石浩分身"))
                .andExpect(jsonPath("$.data.binding.runMode").value("SERVER"))
                .andExpect(jsonPath("$.data.binding.status").value("ACTIVE"))
                .andExpect(jsonPath("$.data.binding.online").value(true))
                .andExpect(jsonPath("$.data.binding.lastHeartbeatAt").isNotEmpty())
                .andExpect(jsonPath("$.data.binding.boundAt").isNotEmpty())
                .andExpect(jsonPath("$.data.binding.groups[0].id").value("grp_workhub"));
    }

    @Test
    void sharedPassesTheFlagAndReturnsTheView() throws Exception {
        when(bindings.setShared("agent-1", true, "shihao")).thenReturn(BOUND);

        mockMvc.perform(put("/api/agents/{agentId}/integration/shared", "agent-1")
                        .principal(new TestingAuthenticationToken("shihao", null))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"shared\":true}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.shared").value(true))
                .andExpect(jsonPath("$.data.bound").value(true));
        verify(bindings).setShared("agent-1", true, "shihao");

        // 缺 shared：400，带上 errorCode，不进服务
        mockMvc.perform(put("/api/agents/{agentId}/integration/shared", "agent-1")
                        .principal(new TestingAuthenticationToken("shihao", null))
                        .contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_VALIDATION_FAILED"));
    }

    @Test
    void bindManualForwardsTheGatewayAndTokenAndNeverEchoesTheToken() throws Exception {
        when(bindings.bindManual("agent-1", "http://platform.test/agent/v1", "agt-secret-7f3a9c", "admin")).thenReturn(BOUND);

        mockMvc.perform(post("/api/agents/{agentId}/integration/bind-manual", "agent-1")
                        .principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"gateway\":\"http://platform.test/agent/v1\",\"token\":\"agt-secret-7f3a9c\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.bound").value(true))
                .andExpect(content().string(not(containsString("agt-secret-7f3a9c"))));

        // 已绑过：409 带上 errorCode
        when(bindings.bindManual(any(), any(), any(), any()))
                .thenThrow(BindingException.alreadyBound("数字员工 agent-1 已经绑定了平台 Agent agt_shihao_001"));
        mockMvc.perform(post("/api/agents/{agentId}/integration/bind-manual", "agent-1")
                        .principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"gateway\":\"http://platform.test/agent/v1\",\"token\":\"agt-secret-7f3a9c\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("数字员工 agent-1 已经绑定了平台 Agent agt_shihao_001"))
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_ALREADY_BOUND"));

        // 密钥是空白：400，不进服务
        mockMvc.perform(post("/api/agents/{agentId}/integration/bind-manual", "agent-1")
                        .principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"gateway\":\"http://platform.test\",\"token\":\" \"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_VALIDATION_FAILED"));
    }

    @Test
    void tasksReturnsTheProjectsPagingStructureNewestFirst() throws Exception {
        when(tasks.listTasks("agent-1", "shihao", 1, 20)).thenReturn(new AgentPage<>(3, List.of(TASK)));

        mockMvc.perform(get("/api/agents/{agentId}/integration/tasks", "agent-1").principal(new TestingAuthenticationToken("shihao", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(3))
                .andExpect(jsonPath("$.data.items[0].id").value(7))
                .andExpect(jsonPath("$.data.items[0].platformTaskId").value("tsk_1"))
                .andExpect(jsonPath("$.data.items[0].platformGroupName").value("WorkHub分身联调测试"))
                .andExpect(jsonPath("$.data.items[0].requesterUserName").value("shihao"))
                .andExpect(jsonPath("$.data.items[0].requesterDisplayName").value("石浩"))
                .andExpect(jsonPath("$.data.items[0].status").value("ACCEPTED"))
                .andExpect(jsonPath("$.data.items[0].triggerText").value("@石浩分身 在吗"))
                .andExpect(jsonPath("$.data.items[0].conversationId").isEmpty())
                .andExpect(jsonPath("$.data.items[0].runId").isEmpty())
                .andExpect(jsonPath("$.data.items[0].acceptedAt").isNotEmpty());

        // page 从 1 起，size 原样交给服务去限制
        when(tasks.listTasks("agent-1", "shihao", 2, 50)).thenReturn(new AgentPage<>(0, List.of()));
        mockMvc.perform(get("/api/agents/{agentId}/integration/tasks", "agent-1").param("page", "2").param("size", "50")
                        .principal(new TestingAuthenticationToken("shihao", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(0));
        verify(tasks).listTasks("agent-1", "shihao", 1, 20);
        verify(tasks).listTasks("agent-1", "shihao", 2, 50);
    }

    @Test
    void serviceFailuresCarryTheImErrorCodes() throws Exception {
        when(bindings.agentIm("no-such-agent", "shihao")).thenThrow(new IllegalArgumentException("数字员工不存在：no-such-agent"));
        mockMvc.perform(get("/api/agents/{agentId}/integration", "no-such-agent").principal(new TestingAuthenticationToken("shihao", null)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("数字员工不存在：no-such-agent"))
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_VALIDATION_FAILED"));

        // 「不是归属人」沿用数字员工接口的 403，没有 errorCode
        when(bindings.agentIm("agent-1", "wangwu")).thenThrow(new AccessDeniedException("无权访问该数字员工"));
        mockMvc.perform(get("/api/agents/{agentId}/integration", "agent-1").principal(new TestingAuthenticationToken("wangwu", null)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.data").doesNotExist());
    }

    // ================= T-23a：关联（Design 3.12） =================

    @Test
    void linksReturnsTheAgentsLinksAndCarriesTheImErrorCodes() throws Exception {
        LocalDateTime at = LocalDateTime.of(2026, 12, 25, 11, 30);
        String url = "/api/agents/{agentId}/integration/links";
        when(bindings.agentLinks("agent-1", "shihao")).thenReturn(List.of(new ImAgentLinkView(7L, "agent-1", "LOCAL", "peer-local-1",
                "本地助手", "http://10.10.8.21:18080/agent/peer", "shihao", "ACTIVE", "workhub-agent-integration", at, at)));

        mockMvc.perform(get(url, "agent-1").principal(new TestingAuthenticationToken("shihao", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data[0].linkId").value(7))
                .andExpect(jsonPath("$.data[0].agentId").value("agent-1"))
                .andExpect(jsonPath("$.data[0].peerType").value("LOCAL"))
                .andExpect(jsonPath("$.data[0].peerAgentId").value("peer-local-1"))
                .andExpect(jsonPath("$.data[0].peerAgentName").value("本地助手"))
                .andExpect(jsonPath("$.data[0].peerUsername").value("shihao"))
                .andExpect(jsonPath("$.data[0].status").value("ACTIVE"))
                .andExpect(jsonPath("$.data[0].createdAt").isNotEmpty())
                .andExpect(jsonPath("$.data[0].credentialHash").doesNotExist())
                .andExpect(jsonPath("$.data[0].credential").doesNotExist());
        verify(bindings).agentLinks("agent-1", "shihao");

        // 没有关联时是空数组
        when(bindings.agentLinks("agent-1", "shihao")).thenReturn(List.of());
        mockMvc.perform(get(url, "agent-1").principal(new TestingAuthenticationToken("shihao", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isArray())
                .andExpect(jsonPath("$.data").isEmpty());

        // 不是归属人：沿用数字员工接口的 403，没有 errorCode（是不是归属人在服务里判断）
        when(bindings.agentLinks("agent-1", "wangwu")).thenThrow(new AccessDeniedException("无权访问该数字员工"));
        mockMvc.perform(get(url, "agent-1").principal(new TestingAuthenticationToken("wangwu", null)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.data").doesNotExist());
        // 员工不存在：400，带上 errorCode
        when(bindings.agentLinks("no-such-agent", "shihao")).thenThrow(new IllegalArgumentException("数字员工不存在：no-such-agent"));
        mockMvc.perform(get(url, "no-such-agent").principal(new TestingAuthenticationToken("shihao", null)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("数字员工不存在：no-such-agent"))
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_VALIDATION_FAILED"));
    }

    @Test
    void revokeLinkPassesTheAgentIdLinkIdAndOperatorAndReturnsWhetherItWasRemoved() throws Exception {
        String url = "/api/agents/{agentId}/integration/links/{linkId}";
        when(bindings.revokeLinkByAdmin("agent-1", 7L, "admin")).thenReturn(new ImLinkRemovedResponse(7L, true),
                new ImLinkRemovedResponse(7L, false));

        for (boolean removed : new boolean[]{true, false}) {
            mockMvc.perform(delete(url, "agent-1", 7).principal(new TestingAuthenticationToken("admin", null)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.code").value(0))
                    .andExpect(jsonPath("$.data.linkId").value(7))
                    .andExpect(jsonPath("$.data.removed").value(removed));
        }
        verify(bindings, times(2)).revokeLinkByAdmin("agent-1", 7L, "admin");

        // linkId 不是这个员工的关联：404，带上 errorCode
        when(bindings.revokeLinkByAdmin("agent-1", 8L, "admin")).thenThrow(BindingException.agentNotFound("关联不存在：8"));
        mockMvc.perform(delete(url, "agent-1", 8).principal(new TestingAuthenticationToken("admin", null)))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("关联不存在：8"))
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_NOT_FOUND"));
        // linkId 不是数字：400
        mockMvc.perform(delete(url, "agent-1", "x").principal(new TestingAuthenticationToken("admin", null)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("linkId 格式不正确"))
                .andExpect(jsonPath("$.data.errorCode").value("AGENT_VALIDATION_FAILED"));
    }

    @Test
    void endpointsCarryTheirOwnPermissionsAndEnforceThemAtRuntime() {
        Map<String, String> expected = Map.of("im", "hasAuthority('agent:view')", "shared", "hasAuthority('agent:view')",
                "bindManual", "hasAuthority('agent:integration:manage')", "tasks", "hasAuthority('agent:task:view')",
                "links", "hasAuthority('agent:view')", "revokeLink", "hasAuthority('agent:integration:manage')");
        int found = 0;
        for (Method method : AgentImController.class.getDeclaredMethods()) {
            String expression = expected.get(method.getName());
            if (expression == null) continue;
            var annotation = method.getAnnotation(PreAuthorize.class);
            assertNotNull(annotation, "缺少 @PreAuthorize: " + method.getName());
            assertEquals(expression, annotation.value(), method.getName());
            found++;
        }
        assertEquals(expected.size(), found);

        try (var context = new AnnotationConfigApplicationContext(SecurityConfig.class)) {
            var controller = context.getBean(AgentImController.class);
            var bindingService = context.getBean(ImBindingService.class);
            var taskService = context.getBean(ImTaskService.class);
            var owner = new TestingAuthenticationToken("shihao", "pw", "agent:view");
            var manager = new TestingAuthenticationToken("admin", "pw", "agent:view", "agent:integration:manage");
            var operator = new TestingAuthenticationToken("ops", "pw", "agent:task:view");

            // 归属人只有 agent:view：能看状态、能改开放给接入平台、能看关联；不能手工绑定、不能解除关联，也看不到任务
            SecurityContextHolder.getContext().setAuthentication(owner);
            when(bindingService.agentIm("agent-1", "shihao")).thenReturn(UNBOUND);
            assertEquals(UNBOUND, controller.im("agent-1", owner).data());
            when(bindingService.setShared("agent-1", true, "shihao")).thenReturn(BOUND);
            assertEquals(BOUND, controller.shared("agent-1", new ImSharedRequest(true), owner).data());
            when(bindingService.agentLinks("agent-1", "shihao")).thenReturn(List.of());
            assertEquals(List.of(), controller.links("agent-1", owner).data());
            assertThrows(AccessDeniedException.class, () -> controller.bindManual("agent-1",
                    new ImManualBindRequest("http://platform.test", "agt-secret"), owner));
            assertThrows(AccessDeniedException.class, () -> controller.tasks("agent-1", 1, 20, owner));
            assertThrows(AccessDeniedException.class, () -> controller.revokeLink("agent-1", 7L, owner));
            verify(bindingService, never()).bindManual(any(), any(), any(), any());
            verify(bindingService, never()).revokeLinkByAdmin(any(), anyLong(), any());
            verify(taskService, never()).listTasks(any(), any(), anyInt(), anyInt());

            // 持 agent:integration:manage：能手工绑定、能解除关联
            SecurityContextHolder.getContext().setAuthentication(manager);
            when(bindingService.bindManual("agent-1", "http://platform.test", "agt-secret", "admin")).thenReturn(BOUND);
            assertEquals(BOUND,
                    controller.bindManual("agent-1", new ImManualBindRequest("http://platform.test", "agt-secret"), manager).data());
            when(bindingService.revokeLinkByAdmin("agent-1", 7L, "admin")).thenReturn(new ImLinkRemovedResponse(7L, true));
            assertEquals(new ImLinkRemovedResponse(7L, true), controller.revokeLink("agent-1", 7L, manager).data());

            // 只有 agent:task:view：能看任务，其余都不行
            SecurityContextHolder.getContext().setAuthentication(operator);
            when(taskService.listTasks("agent-1", "ops", 1, 20)).thenReturn(new AgentPage<>(0, List.of()));
            assertEquals(0, controller.tasks("agent-1", 1, 20, operator).data().total());
            assertThrows(AccessDeniedException.class, () -> controller.im("agent-1", operator));
            assertThrows(AccessDeniedException.class, () -> controller.shared("agent-1", new ImSharedRequest(false), operator));
            assertThrows(AccessDeniedException.class, () -> controller.links("agent-1", operator));
            assertThrows(AccessDeniedException.class, () -> controller.revokeLink("agent-1", 7L, operator));
            assertThrows(AccessDeniedException.class, () -> controller.bindManual("agent-1",
                    new ImManualBindRequest("http://platform.test", "agt-secret"), operator));
        }
    }

    @Configuration
    @EnableMethodSecurity
    static class SecurityConfig {
        @Bean
        ImBindingService bindingService() {
            return mock(ImBindingService.class);
        }

        @Bean
        ImTaskService taskService() {
            return mock(ImTaskService.class);
        }

        @Bean
        AgentImController controller(ImBindingService bindingService, ImTaskService taskService) {
            return new AgentImController(bindingService, taskService);
        }
    }
}
