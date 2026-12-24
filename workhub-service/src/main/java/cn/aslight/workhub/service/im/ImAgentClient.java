package cn.aslight.workhub.service.im;

import cn.aslight.workhub.service.im.ImAgentClientException.Category;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.ContentDisposition;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.channels.UnresolvedAddressException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * IM 平台「Agent Access v1.0」的出站客户端（REQ-f28567e3，字段按 2026-12-23 实测整理）。
 * WorkHub 主动调平台，每个分身用自己的接入密钥（{@code Authorization: Bearer}）。网关地址和密钥由调用方从绑定里取，
 * 任何一个方法都不发日志、不回显密钥。
 *
 * <p>返回可能包在 {@code {"data": ...}} 里，也可能就是对象本身，两种都接受（与官方本地助手的读法一致）。
 * 失败一律抛 {@link ImAgentClientException}，按类别处理：401 和 403 是密钥失效，409 是已被接单或已终态，
 * 连不上和超时分别有自己的类别，其余错误状态和认不出的返回体也各成一类。异常消息里不含密钥，也不带平台返回的原文。
 *
 * <p>连接超时 5 秒、请求超时 15 秒（覆盖到正文读完），不跟随重定向。接口返回的记录里带着群消息原文，不要整体写日志。
 */
@Component
public class ImAgentClient {

    public static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    public static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);
    /** 分身接口的路径前缀。网关地址带不带它都可以。 */
    public static final String API_PREFIX = "/agent/v1";
    public static final String REASON_AGENT_FAILED = "agent_failed";
    public static final String REASON_UNSUPPORTED = "unsupported";
    public static final String REASON_INTERNAL_ERROR = "internal_error";
    /** 平台对失败说明的长度上限（字符数）。 */
    public static final int MAX_FAILURE_MESSAGE_LENGTH = 500;
    /** 单个附件默认的读取上限；超过的附件不进内存，调用方可按需放宽。 */
    public static final long DEFAULT_MAX_FILE_BYTES = 50L * 1024 * 1024;

    /** 接单、交回、报失败的幂等键：同一个任务重试或重启后用同一个键。 */
    public static final String IDEMPOTENCY_ACCEPT_PREFIX = "wh-accept-";
    public static final String IDEMPOTENCY_COMPLETE_PREFIX = "wh-complete-";
    public static final String IDEMPOTENCY_FAIL_PREFIX = "wh-fail-";

    private static final Set<String> FAILURE_REASONS = Set.of(REASON_AGENT_FAILED, REASON_UNSUPPORTED, REASON_INTERNAL_ERROR);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final DateTimeFormatter SENT_AT =
            DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);

    private final HttpClient http;
    private final Duration requestTimeout;

    @Autowired
    public ImAgentClient() {
        this(defaultHttpClient(), REQUEST_TIMEOUT);
    }

    /** 测试和特殊场景用：自定义 HttpClient（连接超时随它）和请求超时。 */
    ImAgentClient(HttpClient http, Duration requestTimeout) {
        this.http = Objects.requireNonNull(http, "http");
        if (requestTimeout == null || requestTimeout.isZero() || requestTimeout.isNegative()) {
            throw new IllegalArgumentException("请求超时必须大于 0");
        }
        this.requestTimeout = requestTimeout;
    }

    private static HttpClient defaultHttpClient() {
        return HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    // ================= 分身接口 =================

    /** 分身自己的信息：编号、显示名、状态、所在的群、心跳间隔等。新建绑定后用它核对平台认出的编号。 */
    public ImAgentInfo me(String gateway, String token) {
        return ImAgentInfo.from(object(get(root(gateway), token(token), "/me"), "分身信息"));
    }

    /** 发心跳。instanceId 是本实例的标识（{@code workhub-<主机名>}），多个实例都发也无害。 */
    public ImHeartbeat heartbeat(String gateway, String token, String instanceId) {
        String root = root(gateway);
        String secret = token(token);
        String instance = require(instanceId, "心跳的实例标识为空");
        return ImHeartbeat.from(post(root, secret, "/heartbeat",
                Map.of("instanceId", instance, "sentAt", SENT_AT.format(Instant.now())), null));
    }

    /** 待接的任务。limit 是最多取几条（连接器用 50）。 */
    public List<ImTask> listPendingTasks(String gateway, String token, int limit) {
        if (limit < 1) {
            throw new IllegalArgumentException("拉取任务的条数必须大于 0");
        }
        JsonNode data = get(root(gateway), token(token), "/tasks?status=pending&limit=" + limit);
        JsonNode items = data.isArray() ? data : data.path("items");
        if (!items.isArray()) {
            throw bad("IM 平台返回的任务列表里没有 items 数组");
        }
        List<ImTask> tasks = new ArrayList<>();
        for (JsonNode item : items) {
            tasks.add(ImTask.from(requireObject(item, "任务")));
        }
        return List.copyOf(tasks);
    }

    /** 查一个任务的当前状态（接单遇到 409 后用它判断是被自己接了，还是已被处理）。 */
    public ImTask getTask(String gateway, String token, String taskId) {
        String root = root(gateway);
        String secret = token(token);
        return ImTask.from(object(get(root, secret, "/tasks/" + encode(taskId(taskId))), "任务"));
    }

    /** 接单。幂等键固定，重复发不会重复接；平台同时在群里发「已收到」。已被接或已终态时抛 409 类别。 */
    public ImAcceptance accept(String gateway, String token, String taskId) {
        String root = root(gateway);
        String secret = token(token);
        String id = taskId(taskId);
        return ImAcceptance.from(post(root, secret, "/tasks/" + encode(id) + "/accept", Map.of(),
                IDEMPOTENCY_ACCEPT_PREFIX + id));
    }

    /** 同群的历史消息。新群里没有历史时 messages 是空数组，这是正常情况。 */
    public ImTaskContext context(String gateway, String token, String taskId) {
        JsonNode context = object(get(root(gateway), token(token), "/tasks/" + encode(taskId(taskId)) + "/context"), "群上下文");
        JsonNode messages = context.path("messages");
        if (!messages.isArray()) {
            throw bad("IM 平台返回的群上下文里没有 messages 数组");
        }
        return ImTaskContext.from(context, messages);
    }

    /** 下载附件。地址只由网关和附件编号拼出来，不使用报文里带的下载地址。 */
    public ImDownloadedFile downloadFile(String gateway, String token, String fileId) {
        return downloadFile(gateway, token, fileId, DEFAULT_MAX_FILE_BYTES);
    }

    /** 下载附件，超过 maxBytes 的不读进内存，按「返回体认不出」类别报错。 */
    public ImDownloadedFile downloadFile(String gateway, String token, String fileId, long maxBytes) {
        String root = root(gateway);
        String secret = token(token);
        if (maxBytes <= 0) {
            throw new IllegalArgumentException("附件大小上限必须大于 0");
        }
        HttpResponse<byte[]> response = send(secret,
                request(root, secret, "/files/" + encode(id(fileId, "附件编号"))).GET().build(), maxBytes);
        return new ImDownloadedFile(response.body(), contentType(response), fileName(response));
    }

    /** 交回结果。一个任务只能交一条；幂等键固定。 */
    public ImReceipt complete(String gateway, String token, String taskId, String text) {
        String root = root(gateway);
        String secret = token(token);
        String id = taskId(taskId);
        String content = require(text, "交回的结果为空");
        return ImReceipt.from(post(root, secret, "/tasks/" + encode(id) + "/complete", Map.of("text", content),
                IDEMPOTENCY_COMPLETE_PREFIX + id));
    }

    /** 报失败。reason 只能是 agent_failed、unsupported、internal_error；message 超过 500 个字符时截到 500。 */
    public ImReceipt fail(String gateway, String token, String taskId, String reason, String message) {
        String root = root(gateway);
        String secret = token(token);
        String id = taskId(taskId);
        if (reason == null || !FAILURE_REASONS.contains(reason)) {
            throw new IllegalArgumentException("失败原因只能是 agent_failed、unsupported 或 internal_error");
        }
        String note = clip(message == null ? "" : message.strip(), MAX_FAILURE_MESSAGE_LENGTH);
        return ImReceipt.from(post(root, secret, "/tasks/" + encode(id) + "/fail",
                Map.of("reason", reason, "message", note), IDEMPOTENCY_FAIL_PREFIX + id));
    }

    /**
     * 把平台给的时间解析成时间点。平台时间是 ISO 8601，可能带 Z、带时区偏移，或者两者都没有；没有时区的按 UTC。
     * 空白返回 null；认不出的格式抛 IllegalArgumentException。
     */
    public static Instant parsePlatformTime(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String text = raw.strip().replace(' ', 'T');
        try {
            return Instant.parse(text);
        } catch (RuntimeException ignored) {
            // 换下一种写法再试
        }
        try {
            return OffsetDateTime.parse(text).toInstant();
        } catch (RuntimeException ignored) {
            // 换下一种写法再试
        }
        try {
            return LocalDateTime.parse(text).toInstant(ZoneOffset.UTC);
        } catch (RuntimeException ignored) {
            throw new IllegalArgumentException("认不出的 IM 平台时间格式");
        }
    }

    // ================= 返回的数据（字段按 2026-12-23 实测整理） =================

    /** GET /agent/v1/me。 */
    public record ImAgentInfo(String agentId, String displayName, String assistantType, String status,
                              boolean hookEnabled, boolean pullEnabled, List<ImGroup> currentGroups,
                              long heartbeatIntervalSeconds, long offlineAfterSeconds, String apiVersion) {
        static ImAgentInfo from(JsonNode node) {
            List<ImGroup> groups = new ArrayList<>();
            for (JsonNode item : node.path("currentGroups")) {
                if (item.isTextual()) {
                    groups.add(new ImGroup(item.asText(), null));
                } else if (item.isObject()) {
                    // 群元素的写法没有实测样本：编号和名称的键名两种都认
                    groups.add(new ImGroup(firstText(item, "groupId", "id"), firstText(item, "name", "groupName")));
                }
            }
            return new ImAgentInfo(requiredText(node, "agentId", "分身信息"), text(node, "displayName"),
                    text(node, "assistantType"), text(node, "status"), flag(node, "hookEnabled"), flag(node, "pullEnabled"),
                    List.copyOf(groups), numberOf(node, "heartbeatIntervalSeconds"), numberOf(node, "offlineAfterSeconds"),
                    text(node, "apiVersion"));
        }
    }

    /** 分身所在的群。 */
    public record ImGroup(String id, String name) {
    }

    /** POST /agent/v1/heartbeat。heartbeatIntervalSeconds 为 0 表示平台这次没有返回。 */
    public record ImHeartbeat(String status, String serverTime, String nextHeartbeatBefore, long heartbeatIntervalSeconds) {
        static ImHeartbeat from(JsonNode node) {
            return node == null ? new ImHeartbeat(null, null, null, 0)
                    : new ImHeartbeat(text(node, "status"), text(node, "serverTime"),
                    text(node, "nextHeartbeatBefore"), numberOf(node, "heartbeatIntervalSeconds"));
        }

        public boolean online() {
            return "online".equalsIgnoreCase(status);
        }
    }

    /** 任务。时间是平台给的 ISO 8601 字符串，用 {@link #parsePlatformTime} 解析。 */
    public record ImTask(String taskId, String agentId, String groupId, String status, String createdAt, String acceptBefore,
                         String deadlineAt, ImTrigger trigger, JsonNode quotedMessage, JsonNode receipt, JsonNode result) {
        static ImTask from(JsonNode node) {
            return new ImTask(requiredText(node, "taskId", "任务"), text(node, "agentId"), text(node, "groupId"),
                    text(node, "status"), text(node, "createdAt"), text(node, "acceptBefore"), text(node, "deadlineAt"),
                    node.path("trigger").isObject() ? ImTrigger.from(node.path("trigger")) : null,
                    raw(node, "quotedMessage"), raw(node, "receipt"), raw(node, "result"));
        }

        @Override
        public String toString() {
            return "ImTask[taskId=" + taskId + ", status=" + status + ", groupId=" + groupId + "]";
        }
    }

    /** 触发这次任务的那条 @：发送人只有类型、标识和显示名，没有邮箱。 */
    public record ImTrigger(String messageId, Long seq, String sentAt, ImActor sender, String text,
                            List<ImAttachment> attachments, List<String> mentionedAgentIds) {
        static ImTrigger from(JsonNode node) {
            // 记录自己有 text 和 attachments 两个成分，读字段的外层方法要写全类名
            return new ImTrigger(ImAgentClient.text(node, "messageId"), number(node, "seq"), ImAgentClient.text(node, "sentAt"),
                    node.path("sender").isObject() ? ImActor.from(node.path("sender")) : null, ImAgentClient.text(node, "text"),
                    ImAgentClient.attachments(node), strings(node.path("mentionedAgentIds")));
        }

        /** 不带 @ 的原文，避免整体写日志时把群消息带出去。 */
        @Override
        public String toString() {
            return "ImTrigger[messageId=" + messageId + ", seq=" + seq + ", sender=" + (sender == null ? null : sender.id()) + "]";
        }
    }

    /** 发送人，或消息里 @ 到的对象：type、id、displayName。 */
    public record ImActor(String type, String id, String displayName) {
        static ImActor from(JsonNode node) {
            return new ImActor(text(node, "type"), text(node, "id"), text(node, "displayName"));
        }
    }

    /** 附件的描述。sha256 是平台给的校验值，sizeBytes 是字节数。 */
    public record ImAttachment(String fileId, String fileName, Long sizeBytes, String sha256, String mimeType) {
        static ImAttachment from(JsonNode node) {
            return new ImAttachment(text(node, "fileId"), text(node, "fileName"), number(node, "sizeBytes"),
                    text(node, "sha256"), text(node, "mimeType"));
        }
    }

    /** GET /agent/v1/tasks/{id}/context。 */
    public record ImTaskContext(String groupId, String triggerMessageId, List<ImMessage> messages) {
        static ImTaskContext from(JsonNode context, JsonNode messages) {
            List<ImMessage> list = new ArrayList<>();
            for (JsonNode item : messages) {
                list.add(ImMessage.from(requireObject(item, "群消息")));
            }
            return new ImTaskContext(text(context, "groupId"), text(context, "triggerMessageId"), List.copyOf(list));
        }

        @Override
        public String toString() {
            return "ImTaskContext[groupId=" + groupId + ", messages=" + (messages == null ? 0 : messages.size()) + "]";
        }
    }

    /** 群里的一条消息。mentions 是这条消息 @ 到的对象，quote 是它引用的消息。 */
    public record ImMessage(String messageId, String groupId, Long seq, String sentAt, ImActor sender, String text,
                            List<ImAttachment> attachments, List<ImActor> mentions, JsonNode quote) {
        static ImMessage from(JsonNode node) {
            List<ImActor> mentions = new ArrayList<>();
            for (JsonNode item : node.path("mentions")) {
                if (item.isObject()) {
                    mentions.add(ImActor.from(item));
                }
            }
            // 记录自己有 text 和 attachments 两个成分，读字段的外层方法要写全类名
            return new ImMessage(ImAgentClient.text(node, "messageId"), ImAgentClient.text(node, "groupId"), number(node, "seq"),
                    ImAgentClient.text(node, "sentAt"),
                    node.path("sender").isObject() ? ImActor.from(node.path("sender")) : null, ImAgentClient.text(node, "text"),
                    ImAgentClient.attachments(node), List.copyOf(mentions), raw(node, "quote"));
        }

        /** 不带消息原文。 */
        @Override
        public String toString() {
            return "ImMessage[messageId=" + messageId + ", seq=" + seq + ", sender=" + (sender == null ? null : sender.id()) + "]";
        }
    }

    /** POST /agent/v1/tasks/{id}/accept：status 为 accepted，deadlineAt 是接单后 24 小时的截止时间。 */
    public record ImAcceptance(String status, String deadlineAt) {
        static ImAcceptance from(JsonNode node) {
            return node == null ? new ImAcceptance(null, null) : new ImAcceptance(text(node, "status"), text(node, "deadlineAt"));
        }

        public boolean accepted() {
            return "accepted".equalsIgnoreCase(status);
        }
    }

    /** 交回与报失败的回执。平台返回空正文时 status 为 null，按成功处理。 */
    public record ImReceipt(String status) {
        static ImReceipt from(JsonNode node) {
            return new ImReceipt(node == null ? null : text(node, "status"));
        }
    }

    /** 下载到的附件。 */
    public record ImDownloadedFile(byte[] bytes, String contentType, String fileName) {
        public int size() {
            return bytes == null ? 0 : bytes.length;
        }

        @Override
        public String toString() {
            return "ImDownloadedFile[fileName=" + fileName + ", size=" + size() + "]";
        }
    }

    // ================= 请求与失败归类 =================

    private JsonNode get(String root, String token, String path) {
        HttpRequest request = request(root, token, path).header("Accept", "application/json").GET().build();
        return parse(send(token, request, Long.MAX_VALUE), true);
    }

    /** 发 JSON 请求。idempotencyKey 为 null 时不带 Idempotency-Key。 */
    private JsonNode post(String root, String token, String path, Map<String, Object> body, String idempotencyKey) {
        HttpRequest.Builder builder = request(root, token, path)
                .header("Accept", "application/json")
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofByteArray(JSON.writeValueAsBytes(body)));
        if (idempotencyKey != null) {
            builder.header("Idempotency-Key", idempotencyKey);
        }
        return parse(send(token, builder.build(), Long.MAX_VALUE), false);
    }

    private HttpRequest.Builder request(String root, String token, String path) {
        return HttpRequest.newBuilder().uri(URI.create(root + API_PREFIX + path))
                .timeout(requestTimeout)
                .header("Authorization", "Bearer " + token);
    }

    /**
     * 发送并把失败归类。请求超时覆盖到正文读完为止；不保留原始异常，它的消息里可能带着请求内容。
     *
     * @param maxBytes 正文最多读多少字节，超过即停止
     */
    private HttpResponse<byte[]> send(String token, HttpRequest request, long maxBytes) {
        CompletableFuture<HttpResponse<byte[]>> pending = http.sendAsync(request, info -> new BoundedBody(maxBytes));
        try {
            HttpResponse<byte[]> response = pending.get(requestTimeout.toMillis(), TimeUnit.MILLISECONDS);
            int status = response.statusCode();
            if (status >= 200 && status < 300) {
                return response;
            }
            RemoteError error = remoteError(response.body());
            throw failure(status, error, token);
        } catch (ImAgentClientException failure) {
            pending.cancel(true);
            throw failure;
        } catch (TimeoutException timeout) {
            pending.cancel(true);
            throw new ImAgentClientException(Category.TIMEOUT,
                    "IM 平台响应超时：" + requestTimeout.toMillis() + " 毫秒内没有返回完整响应", 0, null, null);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            pending.cancel(true);
            throw new ImAgentClientException(Category.UNREACHABLE, "等待 IM 平台响应时被中断", 0, null, null);
        } catch (ExecutionException failure) {
            throw transportFailure(failure.getCause());
        }
    }

    /** 平台返回非 2xx。错误体形如 {"error":{"code","message"}} 或 {"code","message"}； message 可能带原文，只放在 remoteMessage 里。 */
    private static ImAgentClientException failure(int status, RemoteError error, String token) {
        Category category = status == 401 || status == 403 ? Category.TOKEN_INVALID
                : status == 409 ? Category.ALREADY_TAKEN : Category.REMOTE_ERROR;
        String message = switch (category) {
            case TOKEN_INVALID -> "IM 平台拒绝了分身密钥（HTTP " + status + "），密钥已失效或被撤销";
            case ALREADY_TAKEN -> "IM 平台返回冲突（HTTP 409）：任务已被接单或已是终态，不再接受这次操作";
            default -> "IM 平台返回错误（HTTP " + status + (error.code() == null ? "" : "，" + error.code()) + "）";
        };
        return new ImAgentClientException(category, scrub(message, token), status, scrub(error.code(), token),
                scrub(error.message(), token));
    }

    private static ImAgentClientException transportFailure(Throwable cause) {
        if (carries(cause, FileTooLarge.class)) {
            return new ImAgentClientException(Category.BAD_RESPONSE, "IM 平台返回的附件超过大小上限", 0, null, null);
        }
        // 连接超时是 HttpTimeoutException 的子类，要先判
        if (carries(cause, HttpConnectTimeoutException.class)) {
            return new ImAgentClientException(Category.UNREACHABLE, "IM 平台不可达：连接超时", 0, null, null);
        }
        if (carries(cause, HttpTimeoutException.class)) {
            return new ImAgentClientException(Category.TIMEOUT, "IM 平台响应超时：限定时间内没有返回", 0, null, null);
        }
        String detail;
        if (carries(cause, UnresolvedAddressException.class)) {
            detail = "网关地址解析不了";
        } else if (carries(cause, ConnectException.class)) {
            detail = "连接被拒绝";
        } else if (carries(cause, IOException.class)) {
            detail = "连接中断";
        } else {
            detail = "请求没有发出（" + (cause == null ? "未知原因" : cause.getClass().getSimpleName()) + "）";
        }
        return new ImAgentClientException(Category.UNREACHABLE, "IM 平台不可达：" + detail, 0, null, null);
    }

    private record RemoteError(String code, String message) {
    }

    private static RemoteError remoteError(byte[] body) {
        try {
            JsonNode root = body == null || body.length == 0 ? null : JSON.readTree(body);
            if (root == null || !root.isObject()) {
                return new RemoteError(null, null);
            }
            JsonNode error = root.path("error").isObject() ? root.path("error") : root;
            return new RemoteError(text(error, "code"), clip(text(error, "message"), 200));
        } catch (RuntimeException malformed) {
            return new RemoteError(null, null);
        }
    }

    /** 2xx 的正文：读成 JSON，并去掉 {"data": ...} 的外层。GET 类必须有正文；接单、交回、报失败平台可能返回空正文，此时返回 null。 */
    private static JsonNode parse(HttpResponse<byte[]> response, boolean bodyRequired) {
        byte[] body = response.body();
        if (body == null || body.length == 0 || blank(body)) {
            if (bodyRequired) {
                throw bad("IM 平台返回了空正文");
            }
            return null;
        }
        try {
            JsonNode node = JSON.readTree(body);
            if (node == null || !(node.isObject() || node.isArray())) {
                throw bad("IM 平台返回的正文不是 JSON 对象或数组");
            }
            return envelope(node);
        } catch (JacksonException malformed) {
            // 不带上原始异常：它的消息里会摘一段正文，可能带着群消息原文
            throw bad("IM 平台返回的正文不是合法的 JSON");
        }
    }

    /** 平台的返回可能包在 {"data": ...} 里，也可能就是对象本身。 */
    private static JsonNode envelope(JsonNode node) {
        JsonNode data = node.isObject() ? node.path("data") : null;
        return data != null && (data.isObject() || data.isArray()) ? data : node;
    }

    private static JsonNode object(JsonNode node, String what) {
        return requireObject(node, what);
    }

    private static JsonNode requireObject(JsonNode node, String what) {
        if (!node.isObject()) {
            throw bad("IM 平台返回的" + what + "不是 JSON 对象");
        }
        return node;
    }

    private static ImAgentClientException bad(String message) {
        return new ImAgentClientException(Category.BAD_RESPONSE, message, 0, null, null);
    }

    /** 把异常链上偶然出现的密钥抹掉，保证异常消息里没有密钥。 */
    private static String scrub(String text, String token) {
        return text != null && token != null && !token.isBlank() && text.contains(token) ? text.replace(token, "***") : text;
    }

    private static boolean carries(Throwable failure, Class<? extends Throwable> type) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (type.isInstance(cause)) {
                return true;
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return false;
    }

    private static boolean blank(byte[] body) {
        for (byte b : body) {
            if (b != ' ' && b != '\n' && b != '\r' && b != '\t') {
                return false;
            }
        }
        return true;
    }

    private static String contentType(HttpResponse<byte[]> response) {
        return response.headers().firstValue("Content-Type").orElse("application/octet-stream");
    }

    private static String fileName(HttpResponse<byte[]> response) {
        try {
            String name = response.headers().firstValue("Content-Disposition")
                    .map(ContentDisposition::parse).map(ContentDisposition::getFilename).orElse(null);
            if (name == null) {
                return null;
            }
            name = name.replace('\\', '/');
            name = name.substring(name.lastIndexOf('/') + 1).replaceAll("[\\p{Cntrl}:]", "_").trim();
            return name.isBlank() || name.equals(".") || name.equals("..") ? null : name;
        } catch (RuntimeException unusable) {
            return null;
        }
    }

    // ================= 入参与字段的读写 =================

    /** 网关的根地址：去掉末尾的斜杠和 /agent/v1，剩下的部分再拼接口路径。 */
    private static String root(String gateway) {
        String value = require(gateway, "IM 网关地址为空");
        if (!value.startsWith("http://") && !value.startsWith("https://")) {
            throw new IllegalArgumentException("IM 网关地址必须以 http:// 或 https:// 开头");
        }
        String root = value.replaceAll("/+$", "");
        if (root.endsWith(API_PREFIX)) {
            root = root.substring(0, root.length() - API_PREFIX.length()).replaceAll("/+$", "");
        }
        return root;
    }

    /** 密钥去掉首尾空白后必须是可见的 ASCII 字符：它能进请求头，也不会在请求头里折行。 */
    private static String token(String token) {
        String value = require(token, "分身密钥为空");
        for (int index = 0; index < value.length(); index++) {
            char symbol = value.charAt(index);
            if (symbol < 0x21 || symbol > 0x7E) {
                throw new IllegalArgumentException("分身密钥含有空白或非 ASCII 字符");
            }
        }
        return value;
    }

    private static String taskId(String taskId) {
        return id(taskId, "任务号");
    }

    /** 编号里不能有空白和控制字符：任务号会进幂等键的请求头，任务号和附件编号会进路径。 */
    private static String id(String value, String label) {
        String text = require(value, "IM " + label + "为空");
        for (int index = 0; index < text.length(); index++) {
            char symbol = text.charAt(index);
            if (Character.isWhitespace(symbol) || Character.isISOControl(symbol)) {
                throw new IllegalArgumentException("IM " + label + "含有空白或控制字符");
            }
        }
        return text;
    }

    private static String require(String value, String message) {
        String text = value == null ? "" : value.strip();
        if (text.isEmpty()) {
            throw new IllegalArgumentException(message);
        }
        return text;
    }

    private static String encode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** 截到 length 个字符，不从代理对（如 emoji）中间切开。 */
    private static String clip(String text, int length) {
        if (text == null || text.length() <= length) {
            return text;
        }
        if (length <= 0) {
            return "";
        }
        int end = Character.isHighSurrogate(text.charAt(length - 1)) ? length - 1 : length;
        return text.substring(0, end);
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isTextual() && !value.asText().isBlank() ? value.asText() : null;
    }

    private static String firstText(JsonNode node, String... fields) {
        for (String field : fields) {
            String value = text(node, field);
            if (value != null) {
                return value;
            }
        }
        return null;
    }

    private static String requiredText(JsonNode node, String field, String what) {
        String value = text(node, field);
        if (value == null) {
            throw bad("IM 平台返回的" + what + "缺少 " + field);
        }
        return value;
    }

    /** 整数：数字直接取，数字字符串也认；其余返回 null。 */
    private static Long number(JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (value.isNumber()) {
            return value.asLong();
        }
        if (value.isTextual() && value.asText().strip().matches("-?\\d{1,18}")) {
            return Long.parseLong(value.asText().strip());
        }
        return null;
    }

    private static long numberOf(JsonNode node, String field) {
        Long value = number(node, field);
        return value == null ? 0 : value;
    }

    private static boolean flag(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isBoolean() ? value.asBoolean() : "true".equalsIgnoreCase(value.asText(""));
    }

    private static List<String> strings(JsonNode array) {
        List<String> values = new ArrayList<>();
        for (JsonNode item : array) {
            if (item.isTextual()) {
                values.add(item.asText());
            }
        }
        return values.isEmpty() ? List.of() : List.copyOf(values);
    }

    private static List<ImAttachment> attachments(JsonNode node) {
        List<ImAttachment> attachments = new ArrayList<>();
        for (JsonNode item : node.path("attachments")) {
            if (item.isObject() && text(item, "fileId") != null) {
                attachments.add(ImAttachment.from(item));
            }
        }
        return attachments.isEmpty() ? List.of() : List.copyOf(attachments);
    }

    /** 结构没有实测样本的字段原样保留，交给后面的任务按需要读。 */
    private static JsonNode raw(JsonNode node, String field) {
        JsonNode value = node.path(field);
        return value.isMissingNode() || value.isNull() ? null : value;
    }

    /** 读到上限就停。超过上限时以 {@link FileTooLarge} 结束，正文不会整个进内存。 */
    private static final class BoundedBody implements HttpResponse.BodySubscriber<byte[]> {
        private final long limit;
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private Flow.Subscription subscription;

        BoundedBody(long limit) {
            this.limit = limit;
        }

        @Override
        public CompletionStage<byte[]> getBody() {
            return body;
        }

        @Override
        public synchronized void onSubscribe(Flow.Subscription incoming) {
            if (subscription != null) {
                incoming.cancel();
                return;
            }
            subscription = incoming;
            incoming.request(Long.MAX_VALUE);
        }

        @Override
        public synchronized void onNext(List<ByteBuffer> chunks) {
            if (subscription == null) {
                return;
            }
            for (ByteBuffer chunk : chunks) {
                if (buffer.size() + (long) chunk.remaining() > limit) {
                    buffer.reset();
                    subscription.cancel();
                    subscription = null;
                    body.completeExceptionally(new FileTooLarge(limit));
                    return;
                }
                byte[] bytes = new byte[chunk.remaining()];
                chunk.get(bytes);
                buffer.writeBytes(bytes);
            }
        }

        @Override
        public synchronized void onError(Throwable throwable) {
            if (subscription != null) {
                subscription = null;
                body.completeExceptionally(throwable);
            }
        }

        @Override
        public synchronized void onComplete() {
            if (subscription != null) {
                subscription = null;
                body.complete(buffer.toByteArray());
            }
        }
    }

    private static final class FileTooLarge extends IOException {
        FileTooLarge(long limit) {
            super("body exceeds " + limit + " bytes");
        }
    }
}
