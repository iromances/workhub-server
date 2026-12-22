package cn.aslight.workhub.controller.agent;

import cn.aslight.workhub.common.exception.GlobalExceptionHandler;
import cn.aslight.workhub.model.agent.*;
import cn.aslight.workhub.model.agent.AgentMemoryEntryResponse.*;
import cn.aslight.workhub.model.agent.AgentMemoryRequests.*;
import cn.aslight.workhub.service.agent.*;
import org.junit.jupiter.api.*;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.TestingAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.ObjectMapper;
import java.util.List;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class AgentMemoryControllerTest {
    private static final String BASE = "/api/agents/a";
    private static final String PATH = BASE + "/memory";
    private static final String JSON = "{\"name\":\"note\",\"content\":\"v1\"}";
    private final TestingAuthenticationToken alice = new TestingAuthenticationToken("alice", null);
    private final AgentMemoryService memory = mock(AgentMemoryService.class);
    private final AgentMemoryGrants grants = mock(AgentMemoryGrants.class);
    private final AgentMemoryMigrations plans = mock(AgentMemoryMigrations.class);
    private final AgentConversationService chats = mock(AgentConversationService.class);
    private final AgentMemoryRejections rejections = mock(AgentMemoryRejections.class);
    private MockMvc mvc;

    @BeforeEach void init() {
        mvc = MockMvcBuilders.standaloneSetup(new AgentMemoryController(memory), new AgentMemoryGrantController(grants),
                new AgentMemoryMigrationController(plans), new AgentConversationController(chats,
                        mock(AgentProcessStream.class), mock(AgentChatStreamService.class)))
                .setControllerAdvice(new AgentMemoryAdvice(new ObjectMapper(), rejections), new AgentMemoryAdvice.Management(rejections),
                        new GlobalExceptionHandler()).build();
    }

    @Test void existingPageKeepsItsOriginalRequestsAndResponses() throws Exception {
        var result = new AgentMemoryEntryResponse("note", "", "reference", "v1", 42L, null);
        when(memory.list("a", "alice", null)).thenReturn(List.of(result));
        when(memory.create("a", new CreateRequest("note", null, null, "v1"), "alice", null, null, null)).thenReturn(result);
        mvc.perform(get(PATH).principal(alice)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].content").value("v1")).andExpect(jsonPath("$.data[0].sizeBytes").value(42));
        mvc.perform(post(PATH).principal(alice).contentType(MediaType.APPLICATION_JSON).content(JSON))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0)).andExpect(jsonPath("$.data.name").value("note"));
        mvc.perform(put(PATH + "/note").principal(alice).contentType(MediaType.APPLICATION_JSON).content("{\"content\":\"v2\"}"))
                .andExpect(status().isOk());
        verify(memory).update("a", "note", new UpdateRequest(null, null, "v2"), "alice", null, null, null);
        mvc.perform(delete(PATH + "/note").principal(alice)).andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0));
        verify(memory).delete("a", "note", "alice", null, null, null);
    }

    @Test void explicitScopeVersionAndKeyAreKeptTogether() throws Exception {
        mvc.perform(post(PATH).principal(alice).param("businessLineCode", "L").param("environmentCode", "TEST")
                        .header("If-Match", "\"2\"").header("Idempotency-Key", "k")
                        .contentType(MediaType.APPLICATION_JSON).content(JSON)).andExpect(status().isOk());
        verify(memory).create("a", new CreateRequest("note", null, null, "v1"), "alice", new AgentScope("L", "TEST"), 2L, "k");
        mvc.perform(post(BASE + "/conversations").principal(alice).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"memoryScope":{"businessLineCode":"L","environmentCode":"TEST"}}
                        """)).andExpect(status().isOk());
        verify(chats).create("a", new AgentConversationCreateRequest(null, null, null, new AgentScope("L", "TEST")), "alice");
        mvc.perform(post(BASE + "/conversations/c/memory-saves").principal(alice).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"name":"n","messageId":"m","content":"v","expectedGeneration":2,"requestKey":"k"}
                        """)).andExpect(status().isOk());
        verify(memory).saveMessage("a", "c", new Save("m", "n", null, null, "v", 2L, "k"), "alice");
    }

    @Test void noAmbiguousScopeOrIdentityOverrides() throws Exception {
        for (String query : List.of("?environmentCode=TEST", "?businessLineCode=L&environmentCode=*",
                "?businessLineCode=L&environmentCode=TEST&environmentCode=PROD", "?actor=admin")) {
            mvc.perform(get(PATH + query).principal(alice)).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.message").value(AgentMemoryException.invalidScope().getMessage()));
        }
        for (String body : List.of("{\"name\":\"note\",\"content\":\"v1\",\"agentId\":\"b\"}",
                "{\"name\":\"note\",\"name\":\"other\",\"content\":\"v1\"}", JSON + "{}", "{\"name\":\"x\"}")) {
            mvc.perform(post(PATH).principal(alice).contentType(MediaType.APPLICATION_JSON).content(body))
                    .andExpect(status().isBadRequest());
        }
        mvc.perform(post(BASE + "/conversations").principal(alice).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"memoryScope":{"businessLineCode":"L","environmentCode":"TEST","token":"other"}}
                        """)).andExpect(status().isBadRequest());
        mvc.perform(delete(PATH + "/note").principal(alice).header("If-Match", "*")).andExpect(status().isBadRequest());
        mvc.perform(post(BASE + "/memory-migrations/preview").principal(alice).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"sourceIds":["LOCAL"],"requestKey":"k","expectedGeneration":0,"root":"/private"}
                        """)).andExpect(status().isBadRequest());
        verifyNoInteractions(memory, chats, plans);
        verify(rejections, times(4)).record("a", "alice", "INVALID_SCOPE");
    }

    @Test void grantAndMigrationOperationsUseOnlyAuthenticatedActor() throws Exception {
        mvc.perform(post(BASE + "/memory-grants/g/review").principal(alice).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"decision":"APPROVE","reason":"ok","expectedGrantVersion":2,"requestKey":"k"}
                        """)).andExpect(status().isOk());
        verify(grants).decide("a", "g", new Decision("APPROVE", "ok", 2L, "k"), false, "alice");
        mvc.perform(post(BASE + "/memory-migrations/p/apply").principal(alice).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"planHash":"hash","requestKey":"k","expectedGeneration":0}
                        """)).andExpect(status().isOk());
        verify(plans).apply("a", "p", new Apply("hash", 0L, "k"), "alice");
    }

    @Test void errorStatusAndSafeEnvelopeArePreserved() throws Exception {
        var missing = mock(AgentMemoryException.class);
        var conflict = mock(AgentMemoryException.class);
        when(missing.status()).thenReturn(404);
        when(missing.getMessage()).thenReturn("MEMORY_NOT_FOUND");
        when(conflict.status()).thenReturn(409);
        when(conflict.getMessage()).thenReturn("ACTIVE_RUN");
        when(memory.list("a", "alice", null)).thenThrow(missing).thenThrow(conflict)
                .thenThrow(new AccessDeniedException("sensitive")).thenThrow(new IllegalStateException("/private/sensitive"));
        for (int status : List.of(404, 409, 403, 503)) {
            var result = mvc.perform(get(PATH).principal(alice)).andExpect(status().is(status))
                    .andExpect(jsonPath("$.code").value(1)).andReturn();
            Assertions.assertFalse(result.getResponse().getContentAsString().contains("sensitive"));
        }
    }
}
