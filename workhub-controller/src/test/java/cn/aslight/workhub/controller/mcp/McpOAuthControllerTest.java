package cn.aslight.workhub.controller.mcp;

import cn.aslight.workhub.model.mcp.McpOAuthAuthorizeContextResponse;
import cn.aslight.workhub.service.mcp.McpGovernanceConfigService;
import cn.aslight.workhub.service.mcp.McpOAuthService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;

import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class McpOAuthControllerTest {

    private McpOAuthService oauthService;
    private McpGovernanceConfigService governanceConfigService;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        oauthService = mock(McpOAuthService.class);
        governanceConfigService = mock(McpGovernanceConfigService.class);
        when(governanceConfigService.resolveBaseUrl(any())).thenReturn("http://10.10.1.9:8080");
        mockMvc = MockMvcBuilders.standaloneSetup(new McpOAuthController(oauthService, governanceConfigService, "")).build();
    }

    @Test
    void wellKnownMetadata_shouldReturnRfc9728AndRfc8414() throws Exception {
        when(oauthService.protectedResourceMetadata("http://10.10.1.9:8080"))
                .thenReturn(Map.of("resource", "http://10.10.1.9:8080/api/mcp/runtime"));
        when(oauthService.authorizationServerMetadata("http://10.10.1.9:8080"))
                .thenReturn(Map.of("issuer", "http://10.10.1.9:8080", "authorization_endpoint", "http://10.10.1.9:8080/oauth2/authorize"));

        mockMvc.perform(get("/.well-known/oauth-protected-resource"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.resource").value("http://10.10.1.9:8080/api/mcp/runtime"));

        mockMvc.perform(get("/.well-known/oauth-authorization-server"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.issuer").value("http://10.10.1.9:8080"));
    }

    @Test
    void registerAndAuthorizeHtmlAndTokenExchange_shouldWork() throws Exception {
        when(oauthService.registerClient(any())).thenReturn(Map.of("client_id", "wh_cli_123", "client_name", "Codex"));
        mockMvc.perform(post("/oauth2/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"client_name\":\"Codex\",\"redirect_uris\":[\"http://127.0.0.1/cb\"]}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.client_id").value("wh_cli_123"));

        when(oauthService.buildAuthorizeContext("wh_cli_123", "http://127.0.0.1/cb", "mcp:read", "st1", null))
                .thenReturn(new McpOAuthAuthorizeContextResponse(
                        true, "WORKHUB_PASSWORD", "wh_cli_123", "Codex<script>", "INTERNAL_CLIENT",
                        "http://127.0.0.1/cb", "mcp:read", "st1", null, null, false, null,
                        List.of(), List.of(), List.of(), false, true
                ));

        mockMvc.perform(get("/oauth2/authorize")
                        .param("client_id", "wh_cli_123")
                        .param("redirect_uri", "http://127.0.0.1/cb")
                        .param("response_type", "code")
                        .param("state", "st1")
                        .param("code_challenge", "abc"))
                .andExpect(status().isOk())
                .andExpect(content().string(containsString("Codex&lt;script&gt;")))
                .andExpect(content().string(containsString("登录并同意授权")));

        when(oauthService.authenticateAndAuthorize(
                eq("wh_cli_123"), eq("http://127.0.0.1/cb"), eq("mcp:read"), eq("st1"),
                eq("abc"), eq("S256"), any(), eq(true), any(), any(), any()))
                .thenReturn("http://127.0.0.1/cb?code=wh_code_1&state=st1");

        mockMvc.perform(post("/oauth2/authorize/decision")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("client_id", "wh_cli_123")
                        .param("redirect_uri", "http://127.0.0.1/cb")
                        .param("state", "st1")
                        .param("code_challenge", "abc")
                        .param("decision", "approve")
                        .param("username", "dev_li")
                        .param("password", "Pass@123"))
                .andExpect(status().isFound())
                .andExpect(header().string("Location", "http://127.0.0.1/cb?code=wh_code_1&state=st1"));

        when(oauthService.exchangeToken(eq("authorization_code"), eq("wh_code_1"), eq("http://127.0.0.1/cb"),
                eq("wh_cli_123"), any(), eq("verifier"), any(), any()))
                .thenReturn(Map.of("access_token", "wh_at_1", "token_type", "Bearer", "expires_in", 3600));

        mockMvc.perform(post("/oauth2/token")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("grant_type", "authorization_code")
                        .param("code", "wh_code_1")
                        .param("redirect_uri", "http://127.0.0.1/cb")
                        .param("client_id", "wh_cli_123")
                        .param("code_verifier", "verifier"))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", containsString("no-store")))
                .andExpect(jsonPath("$.access_token").value("wh_at_1"));

        mockMvc.perform(post("/oauth2/revoke")
                        .contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("token", "wh_at_1"))
                .andExpect(status().isOk());
        verify(oauthService).revokeRawToken("wh_at_1");
    }
}
