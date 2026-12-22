package cn.aslight.workhub.controller.agent;

import cn.aslight.workhub.model.agent.AgentConfigurationModelsResponse;
import cn.aslight.workhub.service.agent.AgentConfigurationModelService;
import cn.aslight.workhub.service.agent.AgentOptionsService;
import cn.aslight.workhub.service.agent.AgentOrganizationService;
import cn.aslight.workhub.service.agent.AgentWorkbenchService;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AgentConfigurationModelsControllerTest {
    @Test
    void configurationModelsUseViewPermissionAndSupportCreationAndRefreshOnEdit() throws Exception {
        var models = mock(AgentConfigurationModelService.class);
        var controller = new AgentController(mock(AgentWorkbenchService.class), mock(AgentOptionsService.class),
                mock(AgentOrganizationService.class), models);
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        var principal = new TestingAuthenticationToken("owner", null);
        var choices = List.of(new AgentConfigurationModelsResponse.Model("glm", List.of("high", "max"), "high"));
        when(models.options(null, false, "owner"))
                .thenReturn(new AgentConfigurationModelsResponse(choices, false, null, null, false));
        when(models.options("a1", true, "owner"))
                .thenReturn(new AgentConfigurationModelsResponse(choices, true, "glm", "max", true));

        mvc.perform(get("/api/agents/configuration-models").principal(principal))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.models[0].name").value("glm"))
                .andExpect(jsonPath("$.data.models[0].reasoningLevels[1]").value("max"))
                .andExpect(jsonPath("$.data.models[0].defaultReasoningLevel").value("high"))
                .andExpect(jsonPath("$.data.partial").value(false));
        mvc.perform(get("/api/agents/configuration-models").param("agentId", "a1")
                        .param("forceRefresh", "true").principal(principal))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.currentModel").value("glm"))
                .andExpect(jsonPath("$.data.currentReasoningLevel").value("max"))
                .andExpect(jsonPath("$.data.currentAvailable").value(true))
                .andExpect(jsonPath("$.data.partial").value(true));
        assertEquals("hasAuthority('agent:view')", AgentController.class
                .getMethod("configurationModels", String.class, boolean.class, Authentication.class)
                .getAnnotation(PreAuthorize.class).value());
    }
}
