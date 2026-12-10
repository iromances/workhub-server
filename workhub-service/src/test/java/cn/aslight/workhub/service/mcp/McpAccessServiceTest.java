package cn.aslight.workhub.service.mcp;

import cn.aslight.workhub.config.McpProperties;
import cn.aslight.workhub.model.mcp.McpAccessResponse;
import cn.aslight.workhub.service.system.SystemAuditService;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;

class McpAccessServiceTest {

    private final SystemAuditService auditService = mock(SystemAuditService.class);

    private McpAccessService service(String configuredToken, String environmentToken, String publicBaseUrl) {
        McpProperties properties = new McpProperties();
        properties.setAccessToken(configuredToken);
        return new McpAccessService(properties, environmentToken, publicBaseUrl, auditService);
    }

    @Test
    void access_shouldRevealTokenOnlyToManagersAndAuditTheReveal() {
        McpAccessService service = service("shared-token", "", "https://workhub.example.com/");

        McpAccessResponse manager = service.access(Set.of("ops:mcp-resource:manage"), "admin", "10.0.0.1");
        assertEquals("shared-token", manager.token());
        assertEquals("/api/mcp/runtime", manager.path());
        assertEquals("https://workhub.example.com/", manager.publicBaseUrl());
        assertTrue(manager.tokenConfigured());

        McpAccessResponse viewer = service.access(Set.of("ops:mcp-resource:view"), "zhangsan", "10.0.0.2");
        assertNull(viewer.token());
        assertTrue(viewer.tokenConfigured());
        assertNull(service.access(Set.of(), "lisi", "10.0.0.3").token());

        verify(auditService, times(1)).operation("admin", "ops:mcp-resource:manage", "REVEAL_ACCESS_TOKEN",
                "MCP_ACCESS_TOKEN", null, null, null, "SUCCESS", null, "10.0.0.1");
        verifyNoMoreInteractions(auditService);
    }

    @Test
    void token_shouldPreferTheEnvironmentVariableLikeTheAuthenticationFilter() {
        assertEquals("shared-token", service("shared-token", "", null).token().orElseThrow());
        assertEquals("from-env", service("shared-token", "from-env", null).token().orElseThrow());
        assertTrue(service("", " ", null).token().isEmpty());
        assertTrue(service(null, "", null).token().isEmpty());
    }

    @Test
    void access_shouldReportMissingTokenInsteadOfFailing() {
        McpAccessResponse response = service(null, "", "  ").access(Set.of("ops:mcp-resource:manage"), "admin", null);

        assertFalse(response.tokenConfigured());
        assertNull(response.token());
        assertNull(response.publicBaseUrl());
        verifyNoInteractions(auditService);
    }
}
