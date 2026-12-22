package cn.aslight.workhub.service.agent;

import cn.aslight.workhub.model.mcp.McpCatalogResponse;
import cn.aslight.workhub.service.mcp.McpResourceService;
import cn.aslight.workhub.service.mcp.McpRuntimeService;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.sun.net.httpserver.HttpExchange;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.mockito.Mockito.*;

/** 只在临时回环端点收发本次 memory_save。调用真实的工具注册、参数校验和轮次授权。 */
final class LocalMemoryMcp {
    static final String KEY = "fixture-mcp-only";
    private final ObjectMapper json = new ObjectMapper();
    private final McpRuntimeService runtime;
    private final AgentMcpAuthentication authentication;
    private final List<String> methods = new CopyOnWriteArrayList<>();
    final String turn;
    volatile String operation;

    LocalMemoryMcp(AgentMemoryService memory, AgentMcpAuthentication authentication, String turn) {
        this.authentication = authentication;
        this.turn = turn;
        var resources = mock(McpResourceService.class);
        when(resources.catalog()).thenReturn(new McpCatalogResponse(List.of(), List.of(), List.of(), List.of(), Map.of(), Map.of()));
        runtime = new McpRuntimeService(resources, null, null);
        runtime.setAgentMemoryService(memory);
    }

    List<String> methods() { return List.copyOf(methods); }

    void handle(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (!"POST".equals(exchange.getRequestMethod())) {
                exchange.sendResponseHeaders(405, -1);
                return;
            }
            String header = exchange.getRequestHeaders().getFirst("Authorization");
            var caller = header == null || !header.startsWith("Bearer ") ? null
                    : authentication.authenticate(KEY, header.substring("Bearer ".length()), turn);
            if (caller == null || !caller.isEmployee() || !("turn=" + turn).equals(exchange.getRequestURI().getRawQuery())) {
                exchange.sendResponseHeaders(403, -1);
                return;
            }
            var message = json.readTree(exchange.getRequestBody().readNBytes(1024 * 1024));
            if (!message.has("id")) {
                exchange.sendResponseHeaders(202, -1);
                return;
            }
            String method = message.path("method").asText();
            methods.add(method);
            if ("tools/call".equals(method) && !"memory_save".equals(message.at("/params/name").asText())) {
                exchange.sendResponseHeaders(403, -1);
                return;
            }
            var request = new MockHttpServletRequest();
            request.setParameter("turn", turn);
            var identity = UsernamePasswordAuthenticationToken.authenticated(caller.userName(), null, List.of());
            identity.setDetails(caller);
            SecurityContextHolder.getContext().setAuthentication(identity);
            RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
            try {
                var result = runtime.handle(message);
                if ("tools/list".equals(method) && result.at("/result/tools") instanceof ArrayNode list) {
                    for (int i = list.size() - 1; i >= 0; i--) {
                        if (!"memory_save".equals(list.get(i).path("name").asText())) list.remove(i);
                    }
                }
                if ("tools/call".equals(method) && !result.at("/result/isError").asBoolean()) {
                    var response = json.readTree(result.at("/result/content/0/text").asText());
                    if ("STAGED".equals(response.path("status").asText())) operation = response.path("operationId").asText();
                }
                var bytes = json.writeValueAsBytes(result);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            } finally {
                RequestContextHolder.resetRequestAttributes();
                SecurityContextHolder.clearContext();
            }
        }
    }
}
