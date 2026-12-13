package cn.aslight.workhub.config;

import cn.aslight.workhub.common.api.ApiResponse;
import cn.aslight.workhub.service.mcp.McpGovernanceConfigService;
import tools.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.access.AccessDeniedHandler;
import org.springframework.stereotype.Component;

/**
 * REST 鉴权失败处理器。
 */
@Component
public class RestAuthenticationHandlers implements AuthenticationEntryPoint, AccessDeniedHandler {

    private final ObjectMapper objectMapper;
    private McpGovernanceConfigService mcpGovernanceConfigService;

    public RestAuthenticationHandlers(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Autowired(required = false)
    public void setMcpGovernanceConfigService(McpGovernanceConfigService mcpGovernanceConfigService) {
        this.mcpGovernanceConfigService = mcpGovernanceConfigService;
    }

    @Override
    public void commence(HttpServletRequest request,
                         HttpServletResponse response,
                         AuthenticationException authException) throws IOException {
        if (request != null && "/api/mcp/runtime".equals(request.getRequestURI())) {
            String baseUrl = resolveBaseUrl(request);
            response.setHeader(HttpHeaders.WWW_AUTHENTICATE,
                    "Bearer resource_metadata=\"" + baseUrl + "/.well-known/oauth-protected-resource\"");
        }
        writeResponse(response, HttpServletResponse.SC_UNAUTHORIZED, "登录已失效，请重新登录");
    }

    private String resolveBaseUrl(HttpServletRequest request) {
        if (mcpGovernanceConfigService != null) {
            return mcpGovernanceConfigService.resolveBaseUrl(request);
        }
        String scheme = request.getScheme();
        String host = request.getServerName();
        int port = request.getServerPort();
        boolean defaultPort = ("http".equalsIgnoreCase(scheme) && port == 80)
                || ("https".equalsIgnoreCase(scheme) && port == 443)
                || port <= 0;
        return defaultPort ? scheme + "://" + host : scheme + "://" + host + ":" + port;
    }

    @Override
    public void handle(HttpServletRequest request,
                       HttpServletResponse response,
                       AccessDeniedException accessDeniedException) throws IOException {
        writeResponse(response, HttpServletResponse.SC_FORBIDDEN, "当前账号无权访问该资源");
    }

    private void writeResponse(HttpServletResponse response,
                               int status,
                               String message) throws IOException {
        response.setStatus(status);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.getWriter().write(objectMapper.writeValueAsString(ApiResponse.failure(message)));
    }
}
