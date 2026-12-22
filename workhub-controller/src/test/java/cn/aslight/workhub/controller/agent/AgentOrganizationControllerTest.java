package cn.aslight.workhub.controller.agent;

import cn.aslight.workhub.common.exception.GlobalExceptionHandler;
import cn.aslight.workhub.model.agent.AgentOrganizationResponse;
import cn.aslight.workhub.model.agent.AgentRelationView;
import cn.aslight.workhub.model.agent.AgentScope;
import org.springframework.security.access.AccessDeniedException;
import cn.aslight.workhub.service.agent.AgentOptionsService;
import cn.aslight.workhub.service.agent.AgentConfigurationModelService;
import cn.aslight.workhub.service.agent.AgentOrganizationService;
import cn.aslight.workhub.service.agent.AgentWorkbenchService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** REQ-2f35ccc2 T-02：组织关系三个接口的契约与权限注解；可见性与管理权在服务内校验。 */
class AgentOrganizationControllerTest {
    private static final AgentRelationView VIEW = new AgentRelationView("r1", "agent-2", "保费巡检员", true, "BL000012",
            List.of(new AgentScope("BL000012", "PROD")), false, true, "复查其巡检报告");
    private AgentOrganizationService organization;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        organization = mock(AgentOrganizationService.class);
        mockMvc = MockMvcBuilders.standaloneSetup(new AgentController(mock(AgentWorkbenchService.class),
                mock(AgentOptionsService.class), organization, mock(AgentConfigurationModelService.class)))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void organizationListsSuperiorsSubordinatesAndRecentTasks() throws Exception {
        var task = new cn.aslight.workhub.model.agent.AgentOrgTaskView("t1", "ASSIGN", "SENT",
                new cn.aslight.workhub.model.agent.AgentCounterpartView("agent-2", "保费巡检员", true), new AgentScope("BL000012", "PROD"),
                "复查对账差异", "OPEN", "QUEUED", true, true, java.time.LocalDateTime.of(2026, 12, 18, 12, 0), null, null, "c1");
        when(organization.organization("agent-1", "admin"))
                .thenReturn(new AgentOrganizationResponse(List.of(), List.of(VIEW), List.of(task), true));
        mockMvc.perform(get("/api/agents/{id}/organization", "agent-1").principal(new TestingAuthenticationToken("admin", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.superiors").isEmpty())
                .andExpect(jsonPath("$.data.subordinates[0].relationId").value("r1"))
                .andExpect(jsonPath("$.data.subordinates[0].agentId").value("agent-2"))
                .andExpect(jsonPath("$.data.subordinates[0].name").value("保费巡检员"))
                .andExpect(jsonPath("$.data.subordinates[0].enabled").value(true))
                .andExpect(jsonPath("$.data.subordinates[0].businessLineCode").value("BL000012"))
                .andExpect(jsonPath("$.data.subordinates[0].scopes[0].businessLineCode").value("BL000012"))
                .andExpect(jsonPath("$.data.subordinates[0].scopes[0].environmentCode").value("PROD"))
                .andExpect(jsonPath("$.data.subordinates[0].unrestricted").value(false))
                .andExpect(jsonPath("$.data.subordinates[0].scopeAvailable").value(true))
                .andExpect(jsonPath("$.data.subordinates[0].duty").value("复查其巡检报告"))
                .andExpect(jsonPath("$.data.tasks[0].direction").value("SENT"))
                .andExpect(jsonPath("$.data.tasks[0].status").value("OPEN"))
                .andExpect(jsonPath("$.data.tasks[0].overdue").value(true))
                .andExpect(jsonPath("$.data.tasks[0].conversationId").value("c1"))
                .andExpect(jsonPath("$.data.editable").value(true));
    }

    @Test
    void addSubordinateBindsTheRequestAndRemoveReturnsNoData() throws Exception {
        when(organization.addSubordinate(eq("agent-1"), any(), eq("admin"))).thenReturn(VIEW);
        mockMvc.perform(post("/api/agents/{id}/subordinates", "agent-1").principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"agentId\":\"agent-2\",\"businessLineCode\":\"BL000012\",\"duty\":\"复查其巡检报告\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.relationId").value("r1"))
                .andExpect(jsonPath("$.data.scopes[0].environmentCode").value("PROD"));
        verify(organization).addSubordinate(eq("agent-1"), argThat(request -> "agent-2".equals(request.agentId())
                && "BL000012".equals(request.businessLineCode()) && "复查其巡检报告".equals(request.duty())), eq("admin"));
        // 业务线与职责说明可以省略：表示不限业务线
        mockMvc.perform(post("/api/agents/{id}/subordinates", "agent-1").principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"agentId\":\"agent-2\"}"))
                .andExpect(status().isOk());
        verify(organization).addSubordinate(eq("agent-1"), argThat(request ->
                "agent-2".equals(request.agentId()) && request.businessLineCode() == null && request.duty() == null), eq("admin"));
        // agentId 必填
        mockMvc.perform(post("/api/agents/{id}/subordinates", "agent-1").principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"businessLineCode\":\"BL000012\"}"))
                .andExpect(status().isBadRequest());

        // 解除：从下属一侧也可以发起，成功时没有数据
        mockMvc.perform(delete("/api/agents/{id}/organization/{relationId}", "agent-2", "r1")
                        .principal(new TestingAuthenticationToken("admin", null)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());
        verify(organization).remove("agent-2", "r1", "admin");
    }

    @Test
    void failuresKeepTheReasonAsBadRequestOrForbidden() throws Exception {
        when(organization.addSubordinate(any(), any(), any())).thenThrow(new IllegalArgumentException("组织关系成环或超过五级"));
        mockMvc.perform(post("/api/agents/{id}/subordinates", "agent-1").principal(new TestingAuthenticationToken("admin", null))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"agentId\":\"agent-2\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("组织关系成环或超过五级"));
        org.mockito.Mockito.doThrow(new IllegalArgumentException("组织关系不存在")).when(organization).remove(any(), any(), any());
        mockMvc.perform(delete("/api/agents/{id}/organization/{relationId}", "agent-1", "r1")
                        .principal(new TestingAuthenticationToken("admin", null)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("组织关系不存在"));
        when(organization.organization(any(), any())).thenThrow(new AccessDeniedException("无权访问该数字员工"));
        mockMvc.perform(get("/api/agents/{id}/organization", "agent-1").principal(new TestingAuthenticationToken("bob", null)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("无权访问该数字员工"));
    }

    @Test
    void endpointsRequireAgentViewAndLeaveManagementToTheService() {
        Set<String> expected = Set.of("organization", "addSubordinate", "removeRelation");
        int found = 0;
        for (Method method : AgentController.class.getDeclaredMethods()) {
            if (expected.contains(method.getName())) {
                var annotation = method.getAnnotation(PreAuthorize.class);
                assertNotNull(annotation, "缺少 @PreAuthorize: " + method.getName());
                assertEquals("hasAuthority('agent:view')", annotation.value(), method.getName());
                found++;
            }
        }
        assertEquals(expected.size(), found);
    }
}
