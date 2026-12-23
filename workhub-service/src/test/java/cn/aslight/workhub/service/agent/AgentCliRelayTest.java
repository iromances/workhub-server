package cn.aslight.workhub.service.agent;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class AgentCliRelayTest {
    private static final String BODY = "{\"model\":\"fixture-model\",\"input\":\"private-body\"}";

    @Test void nativeMessagesValidatesBothLocalHeadersAndUsesOnlyTheBoundEndpoint() throws Exception {
        var paths = new ConcurrentLinkedQueue<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                var h = exchange.getRequestHeaders();
                paths.add(exchange.getRequestURI().toString());
                boolean correct = "bound".equals(h.getFirst("x-api-key")) && "Bearer bound".equals(h.getFirst("Authorization"));
                exchange.sendResponseHeaders(correct ? 204 : 403, -1);
            }
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
             var relay = new AgentCliRelay(new ObjectMapper(), () -> {}, url + "/mcp", "tool")) {
            String key = relay.key();
            for (String base : java.util.List.of(url + "/api", url + "/api/v1/")) {
                relay.bind(new AgentCliRelay.Upstream(base, "bound", "fixture-model", "/messages"));
                assertEquals(204, dual(client, relay.base() + "/v1/messages", key, key, BODY));
                assertEquals("/api/v1/messages", paths.remove());
            }
            String endpoint = relay.base() + "/v1/messages";
            assertEquals(403, dual(client, endpoint, "wrong", key, BODY));
            assertEquals(403, dual(client, endpoint, key, "wrong", BODY));
            assertEquals(403, dual(client, endpoint, key, key, BODY, key));
            assertEquals(403, dual(client, endpoint, key, key, "{\"model\":\"other\"}"));
            assertEquals(403, dual(client, endpoint + "?extra=1", key, key, BODY));
            assertEquals(403, dual(client, relay.mcpUrl(), key, key, BODY));
            relay.bind(new AgentCliRelay.Upstream(url, "bound", "fixture-model", "/chat/completions"));
            assertEquals(403, dual(client, endpoint, key, key, BODY));
            assertTrue(paths.isEmpty());
        } finally {
            server.stop(0);
        }
    }

    private static int dual(HttpClient client, String endpoint, String bearer, String key, String body,
                            String... extraKeys) throws Exception {
        var builder = HttpRequest.newBuilder(URI.create(endpoint)).header("Authorization", "Bearer " + bearer)
                .header("x-api-key", key);
        for (String extra : extraKeys) builder.header("x-api-key", extra);
        var request = builder.POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    @Test void methodAndNameReachOnlyTheBoundMcpEndpoint() throws Exception {
        var received = new ConcurrentLinkedQueue<Headers>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                received.add(exchange.getRequestHeaders());
                exchange.sendResponseHeaders(204, -1);
            }
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort();
        try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
             var relay = new AgentCliRelay(new ObjectMapper(), () -> {}, url + "/mcp?turn=fixture", "mcp-key")) {
            relay.bind(new AgentCliRelay.Upstream(url, "model-key", "fixture-model", "/messages"));
            assertEquals(204, send(client, relay.mcpUrl(), relay.key(), "{}"));
            var mcp = received.remove();
            assertEquals("tools/call", mcp.getFirst("Mcp-Method"));
            assertEquals("private-tool", mcp.getFirst("Mcp-Name"));
            assertEquals("Bearer mcp-key", mcp.getFirst("Authorization"));

            assertEquals(204, send(client, relay.base() + "/messages", relay.key(), BODY));
            var model = received.remove();
            assertNull(model.getFirst("Mcp-Method"));
            assertNull(model.getFirst("Mcp-Name"));
            assertEquals("model-key", model.getFirst("x-api-key"));
            assertNull(model.getFirst("Authorization"));

            assertEquals(403, send(client, relay.mcpUrl() + "?extra=private-query", relay.key(), "{}"));
            assertEquals(403, send(client, relay.base() + "/v1/messages", relay.key(), BODY));
            assertEquals(403, send(client, relay.base() + "/messages", "wrong", BODY));
            assertEquals(403, send(client, relay.base() + "/messages", relay.key(), "{\"model\":\"other\"}"));
            assertTrue(received.isEmpty());
        } finally {
            server.stop(0);
        }
    }

    @Test void diagnosticsContainOnlyCategoriesStatusAndCounters() throws Exception {
        var logger = (Logger) LoggerFactory.getLogger(AgentCliRelay.class);
        var capture = new ListAppender<ILoggingEvent>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 8);
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                exchange.sendResponseHeaders(429, -1);
            }
        });
        server.start();
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/private-path";
        capture.start();
        logger.addAppender(capture);
        String key;
        try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build();
             var relay = new AgentCliRelay(new ObjectMapper(), () -> {}, url + "?turn=private-turn", "private-key")) {
            relay.bind(new AgentCliRelay.Upstream(url, "private-key", "fixture-model", "/messages"));
            key = relay.key();
            assertEquals(429, send(client, relay.base() + "/messages", key, BODY));
            assertEquals(403, send(client, relay.mcpUrl() + "?private-query", key, "{}"));
            assertEquals(403, send(client, relay.base() + "/messages", key, "private-invalid-json"));
        } finally {
            logger.detachAppender(capture);
            capture.stop();
            server.stop(0);
        }
        assertTrue(capture.list.stream().allMatch(e -> e.getThrowableProxy() == null));
        var logs = capture.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        assertTrue(logs.stream().anyMatch(s -> s.contains("channel=MODEL stage=RESPONSE reason=HTTP upstreamStatus=429 elapsedMs=")));
        assertTrue(logs.stream().anyMatch(s -> s.contains("channel=MCP stage=QUERY reason=DENIED upstreamStatus=0 elapsedMs=")));
        assertTrue(logs.stream().anyMatch(s -> s.contains("model=2 mcp=1 failures=3 elapsedMs=")));
        assertFalse(logs.stream().anyMatch(s -> s.contains("private-") || s.contains("fixture-model")
                || s.contains("127.0.0.1") || s.contains(key)));
    }

    private static int send(HttpClient client, String endpoint, String key, String body) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(endpoint))
                .header("Authorization", "Bearer " + key)
                .header("Mcp-Method", "tools/call")
                .header("Mcp-Name", "private-tool")
                .POST(HttpRequest.BodyPublishers.ofString(body)).build();
        return client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
    }
}
