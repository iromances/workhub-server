package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.dao.agent.AgentMapper;
import cn.aslight.workhub.model.agent.AgentRunEntity;
import cn.aslight.workhub.model.mcp.McpCallerContext;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import tools.jackson.databind.ObjectMapper;

import java.time.LocalDateTime;
import java.time.ZoneOffset;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class AgentMcpAuthenticationTest {
    private final AgentMapper agents = mock(AgentMapper.class);
    private final AgentMcpAuthentication service = new AgentMcpAuthentication(agents, new ObjectMapper());
    private final AgentRunEntity run = mock(AgentRunEntity.class);

    @Test
    void aFailingTurnLookupDoesNotLeakTheExceptionOrCreateAnIdentity() {
        when(agents.findActiveRunByToolToken("turn")).thenThrow(new IllegalStateException("SYNTHETIC-SECRET"));
        assertNull(service.authenticate("service-secret", AgentMcpAuthentication.PREFIX + "x".repeat(43), "turn"));
        verify(agents).findActiveRunByToolToken("turn");
    }

    @Test
    void signedCredentialIsBoundToCurrentCliLeaseAndEmployee() {
        when(run.id()).thenReturn("r1");
        when(run.agentId()).thenReturn("a1");
        when(run.toolToken()).thenReturn("turn-a");
        when(run.status()).thenReturn("RUNNING");
        when(run.leaseUntil()).thenReturn(LocalDateTime.now(ZoneOffset.UTC).plusMinutes(1));
        when(run.providerBindingJson()).thenReturn("{\"providerConfigId\":1,\"channelType\":\"CLI\",\"configurationVersion\":1}");
        when(agents.findActiveRunByToolToken("turn-a")).thenReturn(run);
        String signed = AgentMcpAuthentication.issue("service-secret", run);
        assertNull(AgentMcpAuthentication.issue("", run));
        assertFalse(signed.contains("service-secret"));
        assertFalse(signed.contains("turn-a"));
        assertNull(service.authenticate("service-secret", signed, null));
        assertNull(service.authenticate("service-secret", signed, "turn-b"));
        assertNull(service.authenticate("wrong-service-secret", signed, "turn-a"));
        assertNull(service.authenticate("service-secret", "turn-a", "turn-a"));
        McpCallerContext employee = service.authenticate("service-secret", signed, "turn-a");
        assertTrue(employee.isEmployee());
        assertFalse(employee.isExternal());
        assertSame(run, service.requireActive(employee, "turn-a"));
        when(run.agentId()).thenReturn("a2");
        assertNull(service.authenticate("service-secret", signed, "turn-a"));
        assertThrows(AccessDeniedException.class, () -> service.requireActive(employee, "turn-a"));
        when(run.agentId()).thenReturn("a1");
        when(run.cancelRequested()).thenReturn(true);
        assertNull(service.authenticate("service-secret", signed, "turn-a"));
        when(run.cancelRequested()).thenReturn(false);
        when(run.status()).thenReturn("CANCELLING");
        assertNull(service.authenticate("service-secret", signed, "turn-a"));
        when(run.status()).thenReturn("RUNNING");
        when(run.providerBindingJson()).thenReturn("malformed");
        assertNull(service.authenticate("service-secret", signed, "turn-a"));
        when(run.providerBindingJson()).thenReturn("{\"channelType\":\"API\",\"configurationVersion\":1}");
        assertNull(service.authenticate("service-secret", signed, "turn-a"));
        when(run.providerBindingJson()).thenReturn("{\"channelType\":\"CLI\",\"configurationVersion\":1}");
        when(run.leaseUntil()).thenReturn(LocalDateTime.now(ZoneOffset.UTC).minusSeconds(1));
        assertThrows(AccessDeniedException.class, () -> service.requireActive(employee, "turn-a"));
        assertNull(service.authenticate("service-secret", signed, "turn-a"));
    }
}
