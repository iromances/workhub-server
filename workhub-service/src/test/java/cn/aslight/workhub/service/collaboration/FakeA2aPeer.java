package cn.aslight.workhub.service.collaboration;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.function.Consumer;

/**
 * 本地的 A2A 对端替身：记下收到的每个请求，按脚本返回任务状态。
 * 默认只监听回环地址；卡片地址、监听地址与对外地址可以分别指定，用来模拟白名单内的其他主机。
 * 任务状态可以逐步改写，用来模拟对端完成、需要补充输入、失败、不可达、回执不符契约等情形。
 */
final class FakeA2aPeer implements AutoCloseable {
    static final String COMPLETED = "TASK_STATE_COMPLETED";
    static final String WORKING = "TASK_STATE_WORKING";
    static final String SUBMITTED = "TASK_STATE_SUBMITTED";
    static final String INPUT_REQUIRED = "TASK_STATE_INPUT_REQUIRED";
    static final String FAILED = "TASK_STATE_FAILED";
    static final String REJECTED = "TASK_STATE_REJECTED";
    static final String CANCELED = "TASK_STATE_CANCELED";
    static final String AUTH_REQUIRED = "TASK_STATE_AUTH_REQUIRED";
    private static final ObjectMapper JSON = new ObjectMapper();

    final HttpServer server;
    /** 卡片里登记的接口地址，也是登记连接时用的受信地址。 */
    final String base;
    /** message:send 收到的 message 对象，按先后。 */
    final List<JsonNode> messages = Collections.synchronizedList(new ArrayList<>());
    /** message:send 收到的完整请求体，按先后。 */
    final List<JsonNode> bodies = Collections.synchronizedList(new ArrayList<>());
    /** 收到的请求：方法加路径（含查询串），按先后。 */
    final List<String> requests = Collections.synchronizedList(new ArrayList<>());
    /** 收到的 Authorization 头，按先后。 */
    final List<String> authorizations = Collections.synchronizedList(new ArrayList<>());
    /** 对端任务号到消息历史与上下文号。 */
    final Map<String, List<JsonNode>> history = new ConcurrentHashMap<>();
    final Map<String, String> contexts = new ConcurrentHashMap<>();
    /** 各任务的当前状态。 */
    final Map<String, String> states = new ConcurrentHashMap<>();
    /** 之后各次 GET /tasks/{id} 依次返回的状态；脚本用完后沿用任务当前的状态。 */
    final ConcurrentLinkedDeque<String> polls = new ConcurrentLinkedDeque<>();
    /** 卡片声明的技能，逗号分隔。 */
    volatile String cardSkills = "task,alert-summary";
    /** message:send 返回的任务状态。 */
    volatile String replyState = WORKING;
    /** 取消后的状态；为空表示对端不响应取消。 */
    volatile String cancelState = CANCELED;
    volatile String failureReason = "RUN_FAILED";
    /** COMPLETED 时返回的成果；为空时是一段文本。 */
    volatile JsonNode artifacts;
    /** 需要输入、被拒绝或授权时对端给出的说明。 */
    volatile String question;
    /** 接下来这么多个请求一律回 500。 */
    volatile int failNext = 0;
    /** 接下来的一个请求回这段正文（模拟不符契约的 200 响应）。 */
    volatile String breakNext;
    /** 回显历史时把对象键序反过来：对端的序列化方式与 WorkHub 不同。 */
    volatile boolean reorderHistory;
    /** 回显历史时改掉消息正文：同号异文。 */
    volatile boolean tamperHistory;
    volatile boolean dropHistory;
    /** 回显历史时换掉消息号：内容相同但消息号不同。 */
    volatile boolean rewriteMessageId;
    /** 接下来的一个请求回 302 并给出另一个地址：对端不得被跟随。 */
    volatile boolean redirectNext;
    /** 发送消息的回包直接返回 Task（A2A 规范的写法），不包在 {"task": …} 里。 */
    volatile boolean bareReceipt;
    /** 收到 message:send 时（回包之前）调用：用来在请求处理中查看库里已提交的状态。 */
    volatile Consumer<JsonNode> onSend;

    FakeA2aPeer() throws IOException { this("127.0.0.1", 0, null); }

    /** bindHost 是监听地址，port 为 0 时任选端口；advertised 为空时用回环地址加实际端口。 */
    FakeA2aPeer(String bindHost, int port, String advertised) throws IOException {
        server = HttpServer.create(new InetSocketAddress(bindHost, port), 0);
        int actual = server.getAddress().getPort();
        base = advertised == null ? "http://127.0.0.1:" + actual : advertised.replace("{port}", String.valueOf(actual));
        server.createContext("/", this::handle);
        server.start();
    }

    int port() { return server.getAddress().getPort(); }

    /** 模拟对端失联：停止监听。 */
    void stop() { server.stop(0); }

    String newTaskId() { return UUID.randomUUID().toString(); }

    /** 直接给出整张卡片（JSON 文本）：用来模拟协议版本、认证方式等不符的对端；为空时按 cardSkills 生成。 */
    volatile String cardOverride;

    JsonNode card() {
        if (cardOverride != null) return JSON.readTree(cardOverride);
        var card = JSON.createObjectNode().put("name", "测试对端").put("version", "1");
        card.putArray("supportedInterfaces").addObject().put("url", base).put("protocolBinding", "HTTP+JSON").put("protocolVersion", "1.0");
        card.putObject("securitySchemes").putObject("auth").putObject("httpAuthSecurityScheme").put("scheme", "bearer");
        var skills = card.putArray("skills");
        // 写成 id! 的技能不带 tags。
        for (String item : cardSkills.split(",")) {
            String id = item.strip();
            if (id.isEmpty()) continue;
            boolean tags = !id.endsWith("!");
            if (!tags) id = id.substring(0, id.length() - 1);
            var skill = skills.addObject().put("id", id).put("name", id);
            if (tags) skill.putArray("tags").add("tag");
        }
        return card;
    }

    /** 脚本：接下来各次 GET 依次返回这些状态。 */
    FakeA2aPeer polls(String... states) {
        polls.clear();
        for (String state : states) polls.addLast(state);
        return this;
    }

    /** 已收到的 message:send 次数。 */
    int sends() {
        return (int) requests.stream().filter(request -> request.startsWith("POST /message:send")).count();
    }

    /** 已收到的取消请求数。 */
    int cancels() {
        return (int) requests.stream().filter(request -> request.endsWith(":cancel")).count();
    }

    /** 已收到的任务查询数（不带 historyLength 的回查）。 */
    int pollsReceived() {
        return (int) requests.stream().filter(request -> request.startsWith("GET /tasks/") && !request.contains("historyLength")).count();
    }

    @Override
    public void close() { server.stop(0); }

    private void handle(HttpExchange exchange) throws IOException {
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        String query = exchange.getRequestURI().getRawQuery();
        byte[] body = exchange.getRequestBody().readAllBytes();
        requests.add(method + " " + path + (query == null ? "" : "?" + query));
        authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
        try {
            if (failNext > 0) {
                failNext--;
                reply(exchange, 500, "{\"error\":{\"code\":500}}");
                return;
            }
            // 回执坏掉时对端其实已经收件（任务与历史都已建立），只是回包不符契约。
            if (breakNext != null && !method.equals("POST")) {
                String broken = breakNext;
                breakNext = null;
                reply(exchange, 200, broken);
                return;
            }
            if (redirectNext) {
                redirectNext = false;
                exchange.getResponseHeaders().set("Location", base + "/elsewhere");
                reply(exchange, 302, "");
                return;
            }
            if (method.equals("GET") && path.equals("/.well-known/agent-card.json")) {
                reply(exchange, 200, card().toString());
                return;
            }
            if (method.equals("POST") && path.equals("/message:send")) {
                bodies.add(JSON.readTree(body));
                JsonNode message = bodies.getLast().path("message");
                messages.add(message);
                String taskId = message.path("taskId").asText("");
                List<JsonNode> story = taskId.isBlank() ? null : history.get(taskId);
                if (story == null) {
                    taskId = newTaskId();
                    story = Collections.synchronizedList(new ArrayList<>());
                    history.put(taskId, story);
                    contexts.put(taskId, newTaskId());
                }
                story.add(message);
                states.put(taskId, replyState);
                Consumer<JsonNode> hook = onSend;
                if (hook != null) hook.accept(message);
                if (breakNext != null) {
                    String broken = breakNext;
                    breakNext = null;
                    reply(exchange, 200, broken);
                    return;
                }
                // 与对接规范一致：发送消息的回包是 {"task": …}；查询与取消直接返回 Task。
                var answered = task(taskId, states.get(taskId), false);
                reply(exchange, 200, (bareReceipt ? answered : JSON.createObjectNode().set("task", answered)).toString());
                return;
            }
            if (method.equals("POST") && path.endsWith(":cancel")) {
                String taskId = path.substring("/tasks/".length(), path.length() - ":cancel".length());
                if (cancelState != null && states.containsKey(taskId)) states.put(taskId, cancelState);
                reply(exchange, states.containsKey(taskId) ? 200 : 404, states.containsKey(taskId)
                        ? task(taskId, states.get(taskId), false).toString() : "{\"error\":{\"code\":404,\"message\":\"TASK_NOT_FOUND\"}}");
                return;
            }
            if (method.equals("GET") && path.startsWith("/tasks/")) {
                String taskId = path.substring("/tasks/".length());
                if (!states.containsKey(taskId)) {
                    reply(exchange, 404, "{\"error\":{\"code\":404}}");
                    return;
                }
                boolean withHistory = query != null && query.contains("historyLength=");
                String scripted = withHistory ? null : polls.pollFirst();
                String state = scripted == null ? states.get(taskId) : scripted;
                if (scripted != null) states.put(taskId, scripted);
                reply(exchange, 200, task(taskId, state, withHistory).toString());
                return;
            }
            reply(exchange, 404, "{\"error\":{\"code\":404}}");
        } finally {
            exchange.close();
        }
    }

    private ObjectNode task(String taskId, String state, boolean withHistory) {
        var task = JSON.createObjectNode().put("id", taskId).put("contextId", contexts.get(taskId));
        var status = task.putObject("status").put("state", state);
        if (state.equals(COMPLETED)) {
            if (artifacts == null) task.putArray("artifacts").addObject().put("artifactId", newTaskId()).putArray("parts")
                    .addObject().put("text", "对端已完成");
            else task.set("artifacts", artifacts);
        }
        if (state.equals(FAILED)) task.putObject("metadata").put("reason", failureReason);
        if (!state.equals(COMPLETED) && !state.equals(CANCELED) && question != null)
            status.putObject("message").putArray("parts").addObject().put("text", question);
        if (withHistory) {
            ArrayNode echoed = task.putArray("history");
            if (!dropHistory) for (JsonNode message : history.get(taskId)) echoed.add(echo(message));
        }
        return task;
    }

    /** 回显一条收到的消息；可按键序反转或改正文，模拟对端的不同序列化方式或同号异文。 */
    private JsonNode echo(JsonNode message) {
        if (!reorderHistory && !tamperHistory && !rewriteMessageId) return message;
        var keys = new ArrayList<String>();
        message.properties().forEach(entry -> keys.add(entry.getKey()));
        if (reorderHistory) Collections.reverse(keys);
        var out = JSON.createObjectNode();
        for (String key : keys) {
            JsonNode value = message.get(key);
            if (tamperHistory && key.equals("parts")) {
                var part = (ObjectNode) value.path(0);
                var changed = JSON.createObjectNode();
                part.properties().forEach(entry -> changed.set(entry.getKey(), entry.getValue()));
                if (changed.has("text")) changed.put("text", changed.path("text").asText() + "（被改动）");
                value = JSON.createArrayNode().add(changed);
            }
            out.set(key, value);
        }
        if (rewriteMessageId) out.put("messageId", "00000000-0000-0000-0000-000000000000");
        return out;
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/a2a+json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
