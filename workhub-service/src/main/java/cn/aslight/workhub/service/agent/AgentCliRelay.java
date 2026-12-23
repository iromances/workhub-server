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
import java.util.concurrent.atomic.AtomicInteger;

import static cn.aslight.workhub.service.agent.AgentMemoryException.isolation;
import static cn.aslight.workhub.service.agent.AgentMemoryFiles.id;

/** 本轮的本机出口。只接受临时凭据，固定上游和模型。每次转发先核对同一执行实例。 */
final class AgentCliRelay implements AutoCloseable {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(AgentCliRelay.class);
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
    private final long started = System.nanoTime();
    private final AtomicInteger modelCalls = new AtomicInteger();
    private final AtomicInteger mcpCalls = new AtomicInteger();
    private final AtomicInteger failures = new AtomicInteger();
    private volatile Upstream model;
    private volatile boolean closed;

    // 诊断只保留固定阶段、类别和数字。异常原文可能包含完整 URL、请求头或正文。
    private enum Stage { ADMISSION, AUTH, QUERY, ROUTE, BODY, MODEL, HEADERS, AUTHORIZE, UPSTREAM, RECHECK, REDIRECT, RESPONSE, STREAM }

    private static final class Call {
        final long started = System.nanoTime();
        final boolean tool;
        Stage stage = Stage.ADMISSION;
        int status; // 0 表示尚未取得上游响应

        Call(boolean tool) { this.tool = tool; }
    }

    private void failed(Call call, Exception error) {
        failures.incrementAndGet();
        String reason = switch (error) {
            case null -> "HTTP";
            case InterruptedException ignored -> "INTERRUPTED";
            case HttpTimeoutException ignored -> "TIMEOUT";
            case javax.net.ssl.SSLException ignored -> "TLS";
            case ConnectException ignored -> "CONNECT";
            case IOException ignored -> "IO";
            case AgentMemoryException ignored -> "DENIED";
            default -> "ERROR";
        };
        log.warn("CLI 中继失败 channel={} stage={} reason={} upstreamStatus={} elapsedMs={}",
                call.tool ? "MCP" : "MODEL", call.stage, reason, call.status,
                TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - call.started));
    }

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
        var call = new Call("/mcp".equals(exchange.getRequestURI().getRawPath()));
        (call.tool ? mcpCalls : modelCalls).incrementAndGet();
        boolean acquired = capacity.tryAcquire();
        try (exchange) {
            try {
                if (!acquired || closed) throw isolation();
                call.stage = Stage.AUTH;
                if (!authorized(exchange)) throw isolation();
                forward(exchange, call);
                if (call.status >= 400) failed(call, null);
            } catch (RuntimeException | IOException | InterruptedException ex) {
                failed(call, ex);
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
        if (nativeMessages(model, exchange.getRequestURI().getRawPath())) {
            // ZCode 的 Messages 适配器同时发送这两个头。两者必须各出现一次且均为本轮凭据。
            return bearer.equals(List.of("Bearer " + localKey)) && apiKey.equals(List.of(localKey));
        }
        return bearer.size() + apiKey.size() == 1 && (bearer.contains("Bearer " + localKey) || apiKey.contains(localKey));
    }

    private static boolean nativeMessages(Upstream upstream, String path) {
        return upstream != null && "/messages".equals(upstream.route()) && "/v1/messages".equals(path);
    }

    private void forward(HttpExchange exchange, Call call) throws IOException, InterruptedException {
        String path = exchange.getRequestURI().getRawPath();
        String method = exchange.getRequestMethod();
        boolean tool = call.tool;
        var upstream = model;
        boolean messages = nativeMessages(upstream, path);
        call.stage = Stage.QUERY;
        if (exchange.getRequestURI().getRawQuery() != null) throw isolation();
        call.stage = Stage.ROUTE;
        if (upstream == null) throw isolation();
        if (tool) {
            if (mcp == null || !Set.of("POST", "GET", "DELETE").contains(method)) throw isolation();
        } else if (!"POST".equals(method) || !messages && !upstream.route().equals(path)) throw isolation();

        call.stage = Stage.BODY;
        var body = exchange.getRequestBody().readNBytes(MAX_REQUEST + 1);
        if (body.length > MAX_REQUEST) throw isolation();
        if (!tool) {
            var request = json.reader().with(tools.jackson.core.StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                    .with(tools.jackson.databind.DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readTree(body);
            call.stage = Stage.MODEL;
            if (!request.isObject() || !upstream.name().equals(request.path("model").asText())) throw isolation();
            // 只转发已解析的单个请求，避免重复字段在上游获得不同解释。
            body = json.writeValueAsBytes(request);
        }
        call.stage = Stage.HEADERS;
        // 目标始终由宿主已选的模型与协议决定。供应商地址可能已经包含版本段。
        String version = messages && !upstream.url().endsWith("/v1") ? "/v1" : "";
        var target = tool ? mcp : URI.create(upstream.url() + version + upstream.route());
        String secret = tool ? mcpKey : upstream.key();
        var builder = HttpRequest.newBuilder(target).timeout(Duration.ofMinutes(10))
                .header("Content-Type", "application/json")
                .method(method, body.length == 0 ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
        if (!tool && "/messages".equals(upstream.route())) builder.header("x-api-key", secret);
        if (tool || messages || !"/messages".equals(upstream.route())) builder.header("Authorization", "Bearer " + secret);
        var headers = tool
                ? List.of("Accept", "Mcp-Session-Id", "MCP-Protocol-Version", "anthropic-version", "Mcp-Method", "Mcp-Name")
                : List.of("Accept", "Mcp-Session-Id", "MCP-Protocol-Version", "anthropic-version");
        for (String header : headers) {
            String value = exchange.getRequestHeaders().getFirst(header);
            if (value != null) builder.header(header, value);
        }
        call.stage = Stage.AUTHORIZE;
        authorize.run();
        if (closed) throw isolation();
        call.stage = Stage.UPSTREAM;
        var response = client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
        call.status = response.statusCode();
        try (var input = response.body()) {
            call.stage = Stage.RECHECK;
            authorize.run();
            if (closed) throw isolation();
            call.stage = Stage.REDIRECT;
            if (call.status >= 300 && call.status < 400) throw isolation();
            call.stage = Stage.RESPONSE;
            for (String header : List.of("Content-Type", "Mcp-Session-Id", "MCP-Protocol-Version")) {
                response.headers().firstValue(header).ifPresent(value -> exchange.getResponseHeaders().set(header, value));
            }
            exchange.sendResponseHeaders(response.statusCode(), response.statusCode() == 204 ? -1 : 0);
            var output = exchange.getResponseBody();
            byte[] chunk = new byte[8192];
            call.stage = Stage.STREAM;
            for (int count; !closed && (count = input.read(chunk)) != -1;) {
                output.write(chunk, 0, count);
                output.flush();
            }
            call.stage = Stage.RESPONSE;
        }
    }

    @Override public void close() {
        closed = true;
        server.stop(0);
        client.shutdownNow();
        threads.shutdownNow();
        log.info("CLI 中继汇总 model={} mcp={} failures={} elapsedMs={}", modelCalls.get(), mcpCalls.get(),
                failures.get(), TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
    }
}
