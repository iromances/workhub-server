package cn.aslight.workhub.controller.agent;

import cn.aslight.workhub.model.collaboration.A2a.CredentialInput;
import cn.aslight.workhub.model.collaboration.A2a.Service;
import cn.aslight.workhub.model.collaboration.A2a.ServiceOptions;
import cn.aslight.workhub.model.collaboration.A2a.ServiceView;
import cn.aslight.workhub.model.collaboration.Collaboration.Page;
import cn.aslight.workhub.service.agent.A2aTasks;
import cn.aslight.workhub.service.collaboration.A2aServices;
import cn.aslight.workhub.service.collaboration.CollaborationRules;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.LocalDateTime;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * REQ-79894896：员工 A2A 服务管理接口的路由与错误响应。服务层用替身，只验证路径、登录名与来源地址的传递、
 * 参数校验和错误映射；规则本身由 A2aServicesTest 覆盖，方法级权限由门户的安全配置负责。
 */
class A2aServiceControllerTest {
    private static final String ROOT = "/api/agents/agent-1/a2a";
    private static final String CODE = "k3Fq9Xw2Lm7Rt1Zb";
    private static final LocalDateTime AT = LocalDateTime.of(2026, 12, 24, 8, 0);
    private static final String SAVE = """
            {"requestKey":"k1","operatorUser":"bob","scope":{"businessLineCode":"BL000012","environmentCode":"TEST"},
             "allowText":true,"allowData":false,"allowedTools":[],"blockingWaitSeconds":25}
            """;
    private static final String ENABLE = "{\"requestKey\":\"k2\",\"expectedVersion\":3}";

    private A2aServices services;
    private A2aTasks tasks;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        services = mock(A2aServices.class);
        tasks = mock(A2aTasks.class);
        mvc = MockMvcBuilders.standaloneSetup(new A2aServiceController(services, tasks))
                .setControllerAdvice(new A2aErrors())
                // 独立装配不经过安全链：把请求上的登录身份放进安全上下文，控制器按它取登录名。
                .addFilters((request, response, chain) -> {
                    if (request instanceof HttpServletRequest http && http.getUserPrincipal() instanceof Authentication authentication) {
                        SecurityContextHolder.getContext().setAuthentication(authentication);
                    }
                    try { chain.doFilter(request, response); } finally { SecurityContextHolder.clearContext(); }
                })
                .build();
    }

    @AfterEach
    void clear() { SecurityContextHolder.clearContext(); }

    @Test
    void routesPassTheLoginNameAndTheRemoteAddressAndReturnTheServiceLayerResults() throws Exception {
        when(services.view(eq("agent-1"), eq("alice"), any())).thenReturn(view());
        mvc.perform(get(ROOT).principal(alice())).andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(0))
                .andExpect(jsonPath("$.data.agentId").value("agent-1"))
                .andExpect(jsonPath("$.data.serviceId").value("svc-1"))
                .andExpect(jsonPath("$.data.serviceCode").value(CODE));

        when(services.save(eq("agent-1"), any(), eq("alice"), any(), eq("10.0.0.8"))).thenReturn(view());
        mvc.perform(put(ROOT).principal(alice()).with(from("10.0.0.8")).contentType(MediaType.APPLICATION_JSON).content(SAVE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.serviceId").value("svc-1"));
        verify(services).save(eq("agent-1"), argThat(body -> "bob".equals(body.operatorUser()) && body.expectedVersion() == null),
                eq("alice"), any(), eq("10.0.0.8"));

        when(services.setEnabled(eq("agent-1"), any(), eq(true), eq("alice"), any(), eq("10.0.0.8"))).thenReturn(view());
        mvc.perform(post(ROOT + "/enable").principal(alice()).with(from("10.0.0.8"))
                        .contentType(MediaType.APPLICATION_JSON).content(ENABLE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(true));
        verify(services).setEnabled(eq("agent-1"), argThat(body -> body.expectedVersion() == 3L), eq(true), eq("alice"), any(), eq("10.0.0.8"));

        // 其余读取路径都落到服务层。
        when(services.skills("agent-1", "alice")).thenReturn(List.of());
        when(services.credentials("agent-1", "alice")).thenReturn(List.of());
        mvc.perform(get(ROOT + "/skills").principal(alice())).andExpect(status().isOk());
        mvc.perform(get(ROOT + "/credentials").principal(alice())).andExpect(status().isOk());
        verify(services).skills("agent-1", "alice");
        verify(services).credentials("agent-1", "alice");
    }

    @Test
    void recentTasksArePagedThroughTheServiceOfThisEmployee() throws Exception {
        when(services.service("agent-1", "alice")).thenReturn(service());
        when(tasks.page("svc-1", 2, 5)).thenReturn(new Page<>(List.of(), 0, 2, 5));
        mvc.perform(get(ROOT + "/tasks").principal(alice()).param("page", "2").param("size", "5"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.page").value(2))
                .andExpect(jsonPath("$.data.size").value(5))
                .andExpect(jsonPath("$.data.total").value(0));
    }

    @Test
    void failuresKeepTheirStatusAndCarryTheServerReason() throws Exception {
        // 字段校验不通过：缺经办人，统一回「请求字段或格式无效」。
        mvc.perform(put(ROOT).principal(alice()).contentType(MediaType.APPLICATION_JSON).content("""
                {"requestKey":"k1","scope":{"businessLineCode":"BL000012","environmentCode":"TEST"},"allowedTools":[]}
                """))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(4400))
                .andExpect(jsonPath("$.message").value("请求字段或格式无效"));
        // 报文解析不了。
        mvc.perform(put(ROOT).principal(alice()).contentType(MediaType.APPLICATION_JSON).content("{"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("请求字段或格式无效"));
        // 服务端按状态码拒绝，原因原样带回。
        when(services.save(eq("agent-1"), any(), eq("alice"), any(), any()))
                .thenThrow(CollaborationRules.conflict("数据已更新，请刷新后重新核对"));
        mvc.perform(put(ROOT).principal(alice()).contentType(MediaType.APPLICATION_JSON).content(SAVE))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(4409))
                .andExpect(jsonPath("$.message").value("数据已更新，请刷新后重新核对"));
        // 开启条件不满足：服务层抛的参数异常是 400，原因原样带回。
        when(services.setEnabled(eq("agent-1"), any(), eq(true), eq("alice"), any(), any()))
                .thenThrow(new IllegalArgumentException("数字员工已停用，不能开启 A2A 服务"));
        mvc.perform(post(ROOT + "/enable").principal(alice()).contentType(MediaType.APPLICATION_JSON).content(ENABLE))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("数字员工已停用，不能开启 A2A 服务"));
        // 不是归属人也没有 agent:manage：403，不回显内部原因。
        when(services.view(eq("agent-1"), eq("mallory"), any())).thenThrow(new AccessDeniedException("无权管理"));
        mvc.perform(get(ROOT).principal(user("mallory"))).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("未获得此操作的权限"));
        // 并发重复：409。
        when(services.createCredential(eq("agent-1"), any(CredentialInput.class), eq("alice"), anyString()))
                .thenThrow(new DuplicateKeyException("duplicate"));
        mvc.perform(post(ROOT + "/credentials").principal(alice()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"requestKey\":\"k3\",\"name\":\"财务对端\",\"serviceIds\":[\"svc-1\"]}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("记录已经存在，请刷新核对"));
    }

    private static UsernamePasswordAuthenticationToken alice() { return user("alice"); }

    private static UsernamePasswordAuthenticationToken user(String name) {
        return UsernamePasswordAuthenticationToken.authenticated(name, null, List.of());
    }

    private static RequestPostProcessor from(String address) {
        return request -> { request.setRemoteAddr(address); return request; };
    }

    private static Service service() {
        return new Service("svc-1", "agent-1", CODE, true, "bob", "BL000012", "TEST", true, true, "[]", 25, 3, "admin", "admin", AT, AT);
    }

    private static ServiceView view() {
        return new ServiceView("agent-1", "巡检员", true, true, CODE, "svc-1", "http://10.0.0.8:8080/a2a/" + CODE, null, "bob", null,
                true, false, List.of(), 25, 3L, "alice", AT, new ServiceOptions(List.of(), List.of(), true, false));
    }
}
