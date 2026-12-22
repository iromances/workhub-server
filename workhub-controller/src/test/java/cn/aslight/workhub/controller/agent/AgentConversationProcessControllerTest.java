package cn.aslight.workhub.controller.agent;

import cn.aslight.workhub.model.agent.AgentChatProcess;
import cn.aslight.workhub.service.agent.AgentChatStreamService;
import cn.aslight.workhub.service.agent.AgentConversationService;
import cn.aslight.workhub.service.agent.AgentProcessStream;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AgentConversationProcessControllerTest {
    private static final String BASE = "/api/agents/a/conversations/c";
    private final TestingAuthenticationToken owner = new TestingAuthenticationToken("owner", null);
    private final AgentProcessStream process = mock(AgentProcessStream.class);
    private final AgentChatStreamService legacy = mock(AgentChatStreamService.class);
    private final AgentConversationController controller = new AgentConversationController(
            mock(AgentConversationService.class), process, legacy);

    @Test
    void cursorAndProtocolAreOptInAndUseAuthenticatedActor() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        when(legacy.stream("a", "c", "r", "owner")).thenReturn(new SseEmitter());
        when(process.stream("a", "c", "r", "owner", 18L)).thenReturn(new SseEmitter());
        mvc.perform(get(BASE + "/stream").param("runId", "r").principal(owner))
                .andExpect(request().asyncStarted());
        verifyNoInteractions(process);
        mvc.perform(get(BASE + "/stream").param("runId", "r").param("processVersion", "2")
                        .param("after", "18").principal(owner))
                .andExpect(request().asyncStarted());
        verify(process).stream("a", "c", "r", "owner", 18L);
        verify(legacy).stream("a", "c", "r", "owner");
    }

    @Test
    void readPageDefaultsAndViewPermissionMatchStream() throws Exception {
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        when(process.page("a", "c", "r", "owner", 0L, 50, null))
                .thenReturn(new AgentChatProcess.Page("r", "m", List.of(), 8, 8, false, true, "COMPLETED", 1240));
        mvc.perform(get(BASE + "/process").param("runId", "r").principal(owner))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.nextAfter").value(8))
                .andExpect(jsonPath("$.data.messageId").value("m")).andExpect(jsonPath("$.data.incomplete").value(true));
        mvc.perform(get(BASE + "/process").principal(owner)).andExpect(status().isBadRequest());
        for (var method : AgentConversationController.class.getDeclaredMethods()) {
            if (List.of("process", "stream").contains(method.getName())) {
                assertEquals("hasAuthority('agent:task:view')", method.getAnnotation(PreAuthorize.class).value());
            }
        }
    }
}
