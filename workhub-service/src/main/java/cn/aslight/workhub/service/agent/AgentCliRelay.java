package cn.aslight.workhub.service.agent;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

import static cn.aslight.workhub.service.agent.AgentMemoryException.isolation;
import static cn.aslight.workhub.service.agent.AgentMemoryFiles.id;

/** 本轮的本机出口。只接受临时凭据，固定上游和模型。每次转发先核对同一执行实例。 */
final class AgentCliRelay implements AutoCloseable {
    private static final int MAX_REQUEST = 8 * 1024 * 1024;
    private static final Set<String> ROUTES = Set.of("/responses", "/chat/completions", "/messages");
    private final ObjectMapper json;
    private final HttpServer server;
    private final HttpClient client;
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore capacity = new Semaphore(12);
    private final Runnable authorize;
    private final String localKey = id() + id();
    private final URI mcp;
    private final String mcpKey;
    private volatile Upstream model;
    private volatile boolean closed;

    record Upstream(String url, String key, String name, String route) {
        Upstream {
            if (url == null || key == null || key.isBlank() || name == null || name.isBlank()
                    || !ROUTES.contains(route)) throw isolation();
            url = url.replaceFirst("/+$", "");
            URI uri = URI.create(url);
            if (uri.getHost() == null || uri.getUserInfo() != null || uri.getRawQuery() != null
                    || uri.getFragment() != null || !"https".equals(uri.getScheme())
                    && !("http".equals(uri.getScheme()) && "127.0.0.1".equals(uri.getHost()))) throw isolation();
        }

        @Override public String toString() { return "CLI model endpoint"; }
    }

    AgentCliRelay(ObjectMapper json, Runnable authorize, String mcpUrl, String mcpKey) throws IOException {
        this.json = json;
        this.authorize = authorize;
        this.mcp = mcpUrl == null ? null : URI.create(mcpUrl);
        this.mcpKey = mcpKey;
        if (mcp != null && (mcpKey == null || mcpKey.isBlank() || mcp.getUserInfo() != null || mcp.getHost() == null
                || !"https".equals(mcp.getScheme()) && !("http".equals(mcp.getScheme())
                && Set.of("127.0.0.1", "localhost", "[::1]").contains(mcp.getHost())))) throw isolation();
        client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(Duration.ofSeconds(15)).build();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 16);
        server.setExecutor(threads);
        server.createContext("/", this::handle);
        server.start();
    }

    int port() { return server.getAddress().getPort(); }
    String base() { return "http://127.0.0.1:" + port(); }
    String mcpUrl() { return mcp == null ? null : base() + "/mcp"; }
    String key() { return localKey; }
    void bind(Upstream upstream) { this.model = Objects.requireNonNull(upstream); }

    private void handle(HttpExchange exchange) {
        boolean acquired = capacity.tryAcquire();
        try (exchange) {
            try {
                if (!acquired || closed || !authorized(exchange)) throw isolation();
                forward(exchange);
            } catch (RuntimeException | IOException | InterruptedException ex) {
                if (ex instanceof InterruptedException) Thread.currentThread().interrupt();
                if (exchange.getResponseCode() == -1) exchange.sendResponseHeaders(403, -1);
            }
        } catch (IOException ignored) {
            // 轮次停止时正在读取流的客户端会断开。
        } finally {
            if (acquired) capacity.release();
        }
    }

    private boolean authorized(HttpExchange exchange) {
        var headers = exchange.getRequestHeaders();
        var bearer = headers.getOrDefault("Authorization", List.of());
        var apiKey = headers.getOrDefault("x-api-key", List.of());
        return bearer.size() + apiKey.size() == 1 && (bearer.contains("Bearer " + localKey) || apiKey.contains(localKey));
    }

    private void forward(HttpExchange exchange) throws IOException, InterruptedException {
        String path = exchange.getRequestURI().getRawPath();
        String method = exchange.getRequestMethod();
        boolean tool = "/mcp".equals(path);
        var upstream = model;
        if (exchange.getRequestURI().getRawQuery() != null || upstream == null) throw isolation();
        if (tool) {
            if (mcp == null || !Set.of("POST", "GET", "DELETE").contains(method)) throw isolation();
        } else if (!upstream.route().equals(path) || !"POST".equals(method)) throw isolation();

        var body = exchange.getRequestBody().readNBytes(MAX_REQUEST + 1);
        if (body.length > MAX_REQUEST) throw isolation();
        if (!tool) {
            var request = json.reader().with(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .with(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(body);
            if (!request.isObject() || !upstream.name().equals(request.path("model").asText())) throw isolation();
            // 只转发已解析的单个请求，避免重复字段在上游获得不同解释。
            body = json.writeValueAsBytes(request);
        }
        var target = tool ? mcp : URI.create(upstream.url() + path);
        String secret = tool ? mcpKey : upstream.key();
        var builder = HttpRequest.newBuilder(target).timeout(Duration.ofMinutes(10))
                .header("Content-Type", "application/json")
                .method(method, body.length == 0 ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
        if ("/messages".equals(path)) builder.header("x-api-key", secret);
        else builder.header("Authorization", "Bearer " + secret);
        for (String header : List.of("Accept", "Mcp-Session-Id", "MCP-Protocol-Version", "anthropic-version")) {
            String value = exchange.getRequestHeaders().getFirst(header);
            if (value != null) builder.header(header, value);
        }
        authorize.run();
        if (closed) throw isolation();
        var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        try (var input = response.body()) {
            authorize.run();
            if (closed || response.statusCode() >= 300 && response.statusCode() < 400) throw isolation();
            for (String header : List.of("Content-Type", "Mcp-Session-Id", "MCP-Protocol-Version")) {
                response.headers().firstValue(header).ifPresent(value -> exchange.getResponseHeaders().set(header, value));
            }
            exchange.sendResponseHeaders(response.statusCode(), response.statusCode() == 204 ? -1 : 0);
            var output = exchange.getResponseBody();
            byte[] chunk = new byte[8192];
            for (int count; !closed && (count = input.read(chunk)) != -1;) {
                output.write(chunk, 0, count);
                output.flush();
            }
        }
    }

    @Override public void close() {
        closed = true;
        server.stop(0);
        client.shutdownNow();
        threads.shutdownNow();
    }
}
