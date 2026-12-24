package cn.aslight.workhub.service.im;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 测试里的假 IM 平台（REQ-f28567e3 T-05、T-08）：用 JDK 自带的 HttpServer 起在本地，按「方法 路径」配路由，
 * 记下每一个收到的请求。字段名按 2026-12-23 在真实平台上的实测整理，取值是编的。
 */
final class ImFakePlatform implements AutoCloseable {

    /** 收到的一个请求。body 是请求体原文（心跳、接单等是 JSON；拉任务是空的）。 */
    record Recorded(String method, String path, String query, Headers headers, String body) {
        String header(String name) {
            return headers.getFirst(name);
        }

        boolean hasHeader(String name) {
            return headers.containsKey(name);
        }
    }

    record Reply(int status, String body) {
        static Reply json(int status, String body) {
            return new Reply(status, body);
        }
    }

    interface Route {
        Reply handle(Recorded recorded) throws Exception;
    }

    final String base;
    final List<Recorded> requests = new CopyOnWriteArrayList<>();
    private final Map<String, Route> routes = new ConcurrentHashMap<>();
    private final HttpServer server;
    private final ExecutorService workers;

    private ImFakePlatform(HttpServer server, ExecutorService workers) {
        this.server = server;
        this.workers = workers;
        this.base = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    static ImFakePlatform start() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(workers);
        ImFakePlatform platform = new ImFakePlatform(server, workers);
        server.createContext("/", platform::handle);
        server.start();
        return platform;
    }

    /** 配一条返回 200 和一段 JSON 的路由（按「方法 路径」精确匹配，后配的覆盖先配的）。 */
    ImFakePlatform json(String method, String path, String body) {
        return route(method, path, recorded -> Reply.json(200, body));
    }

    /** 配一条精确到路径的路由，用来模拟 401、500、超时等应答。 */
    ImFakePlatform route(String method, String path, Route route) {
        routes.put(method + " " + path, route);
        return this;
    }

    /** 配一条兜底路由：这个方法下没有精确匹配的路径都走它。 */
    ImFakePlatform route(String method, Route route) {
        routes.put(method + " *", route);
        return this;
    }

    /** 平台上的分身信息。 */
    ImFakePlatform me(String agentId, String displayName) {
        return json("GET", "/agent/v1/me", """
                {"agentId":"%s","displayName":"%s","assistantType":"dsh","status":"active","hookEnabled":false,"pullEnabled":true,
                 "currentGroups":[{"groupId":"grp_workhub","groupName":"WorkHub分身联调测试"}],
                 "heartbeatIntervalSeconds":15,"offlineAfterSeconds":45,"apiVersion":"1.0"}
                """.formatted(agentId, displayName));
    }

    /** 一条待接的任务。 */
    static String task(String taskId, String senderId, String senderName, String text) {
        return """
                {"taskId":"%s","agentId":"agt_shihao_001","groupId":"grp_workhub","status":"pending",
                 "createdAt":"2026-12-24T09:59:00Z","acceptBefore":"2026-12-24T10:04:00Z","deadlineAt":null,
                 "trigger":{"messageId":"msg_%s","seq":100,"sentAt":"2026-12-24T09:59:00Z",
                            "sender":{"type":"user","id":"%s","displayName":"%s"},
                            "text":"%s","attachments":[],"mentionedAgentIds":["agt_shihao_001"]},
                 "quotedMessage":null,"receipt":null,"result":null}
                """.formatted(taskId, taskId, senderId, senderName, text);
    }

    ImFakePlatform tasks(String... tasks) {
        return json("GET", "/agent/v1/tasks", "{\"items\":[" + String.join(",", tasks) + "]}");
    }

    ImFakePlatform heartbeatOnline() {
        return json("POST", "/agent/v1/heartbeat",
                "{\"status\":\"online\",\"serverTime\":\"2026-12-24T10:00:00Z\",\"nextHeartbeatBefore\":\"2026-12-24T10:00:12Z\"}");
    }

    ImFakePlatform accept(String taskId) {
        return json("POST", "/agent/v1/tasks/" + taskId + "/accept", "{\"status\":\"accepted\",\"deadlineAt\":\"2026-12-25T10:00:05Z\"}");
    }

    List<Recorded> requests(String method, String path) {
        return requests.stream().filter(request -> request.method().equals(method) && request.path().equals(path)).toList();
    }

    int count(String method, String path) {
        return requests(method, path).size();
    }

    Recorded last(String method, String path) {
        List<Recorded> found = requests(method, path);
        return found.isEmpty() ? null : found.getLast();
    }

    /** 忘掉已经记下的请求，方便数「从现在起又发了几个」。 */
    void forgetRequests() {
        requests.clear();
    }

    @Override
    public void close() {
        server.stop(0);
        workers.shutdownNow();
    }

    private void handle(HttpExchange exchange) throws IOException {
        Recorded recorded = new Recorded(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
                exchange.getRequestURI().getRawQuery(), exchange.getRequestHeaders(),
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        requests.add(recorded);
        Reply reply;
        try {
            Route route = routes.get(recorded.method() + " " + recorded.path());
            if (route == null) route = routes.get(recorded.method() + " *");
            reply = route == null                    ? Reply.json(404, "{\"error\":{\"code\":\"NOT_FOUND\",\"message\":\"no route\"}}")
                    : route.handle(recorded);
        } catch (Exception failure) {
            reply = Reply.json(500, "{\"error\":{\"code\":\"STUB\",\"message\":\"stub failed\"}}");
        }
        byte[] body = reply.body() == null ? new byte[0] : reply.body().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(reply.status(), body.length == 0 ? -1 : body.length);
        if (body.length > 0) {
            exchange.getResponseBody().write(body);
        }
        exchange.close();
    }
}
