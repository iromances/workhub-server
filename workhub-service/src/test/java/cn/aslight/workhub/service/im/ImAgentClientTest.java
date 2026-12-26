package cn.aslight.workhub.service.im;

import cn.aslight.workhub.service.im.ImAgentClient.ImAcceptance;
import cn.aslight.workhub.service.im.ImAgentClient.ImActor;
import cn.aslight.workhub.service.im.ImAgentClient.ImAgentInfo;
import cn.aslight.workhub.service.im.ImAgentClient.ImAttachment;
import cn.aslight.workhub.service.im.ImAgentClient.ImDownloadedFile;
import cn.aslight.workhub.service.im.ImAgentClient.ImGroup;
import cn.aslight.workhub.service.im.ImAgentClient.ImHeartbeat;
import cn.aslight.workhub.service.im.ImAgentClient.ImMessage;
import cn.aslight.workhub.service.im.ImAgentClient.ImReceipt;
import cn.aslight.workhub.service.im.ImAgentClient.ImTask;
import cn.aslight.workhub.service.im.ImAgentClient.ImTaskContext;
import cn.aslight.workhub.service.im.ImAgentClient.ImTrigger;
import cn.aslight.workhub.service.im.ImAgentClientException.Category;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * REQ-f28567e3 T-02：接入平台出站客户端。用 JDK 自带的 HttpServer 起一个本地假接入平台，核对每个接口的请求与返回、
 * 失败归类、超时和密钥不外露。
 *
 * <p>样本的字段名按 2026-12-23 在真实平台上的实测整理（/me、心跳、任务列表、接单、上下文、交回），
 * 取值是为了测试编的，不是抓包原文。currentGroups 的元素、quotedMessage、receipt 没有实测样本，按官方本地助手读它们的写法取形。
 */
class ImAgentClientTest {
    private static final String TOKEN = "agt-secret-7f3a9c";
    private static final String TASK = "tsk_9efbc0cffacf4a6490364b42";
    private static final ObjectMapper JSON = new ObjectMapper();
    /** 超时类用例专用的短超时：连接 300 毫秒、请求 500 毫秒。 */
    private static final Duration SHORT_CONNECT = Duration.ofMillis(300);
    private static final Duration SHORT_REQUEST = Duration.ofMillis(500);
    /**
     * 其余用例用的宽超时。它们不测超时，不能因为机器负载高、第一次本地请求偶尔回得慢而误报
     * （2026-12-24 在满载的机器上重跑时，500 毫秒的请求超时就让一条与超时无关的用例报过错）。
     */
    private static final Duration LOOSE_CONNECT = Duration.ofSeconds(3);
    private static final Duration LOOSE_REQUEST = Duration.ofSeconds(5);

    private static final String ME = """
            {"agentId":"agt_shihao_001","displayName":"石浩分身","assistantType":"dsh","status":"active",
             "hookEnabled":false,"pullEnabled":true,
             "currentGroups":[{"groupId":"grp_workhub","groupName":"WorkHub分身联调测试"}],
             "heartbeatIntervalSeconds":15,"offlineAfterSeconds":45,"apiVersion":"1.0"}
            """;
    private static final String HEARTBEAT = """
            {"status":"online","serverTime":"2026-12-23T10:00:00Z","nextHeartbeatBefore":"2026-12-23T10:00:12Z"}
            """;
    private static final String TASKS = """
            {"items":[
              {"taskId":"tsk_001","agentId":"agt_shihao_001","groupId":"grp_workhub","status":"pending",
               "createdAt":"2026-12-23T09:59:00Z","acceptBefore":"2026-12-23T10:04:00Z","deadlineAt":null,
               "trigger":{"messageId":"msg_100","seq":100,"sentAt":"2026-12-23T09:59:00Z",
                          "sender":{"type":"user","id":"shihao","displayName":"石浩"},
                          "text":"@石浩分身 帮我查一下青松 12 月 30 日的排期",
                          "attachments":[{"fileId":"file_1","fileName":"排期.xlsx","sizeBytes":20480,
                                          "sha256":"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08",
                                          "mimeType":"application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"}],
                          "mentionedAgentIds":["agt_shihao_001"]},
               "quotedMessage":{"messageId":"msg_99","text":"上周的排期"},
               "receipt":{"messageId":"msg_101","sentAt":"2026-12-23T09:59:05Z"},
               "result":null},
              {"taskId":"tsk_002","agentId":"agt_shihao_001","groupId":"grp_other","status":"pending",
               "createdAt":"2026-12-23T09:59:30Z","acceptBefore":"2026-12-23T10:04:30Z","deadlineAt":null,
               "trigger":{"messageId":"msg_200","seq":200,"sentAt":"2026-12-23T09:59:30Z",
                          "sender":{"type":"user","id":"lisi","displayName":"李四"},"text":"在吗",
                          "attachments":[],"mentionedAgentIds":[]}}
            ]}
            """;
    private static final String TASK_DETAIL = """
            {"taskId":"%s","agentId":"agt_shihao_001","groupId":"grp_workhub","status":"accepted",
             "createdAt":"2026-12-23T09:59:00Z","acceptBefore":"2026-12-23T10:04:00Z",
             "deadlineAt":"2026-12-24T10:00:05Z",
             "trigger":{"messageId":"msg_100","seq":100,"sentAt":"2026-12-23T09:59:00Z",
                        "sender":{"type":"user","id":"shihao","displayName":"石浩"},"text":"@石浩分身 帮我查一下",
                        "attachments":[],"mentionedAgentIds":["agt_shihao_001"]},
             "quotedMessage":null,"receipt":null,"result":null}
            """.formatted(TASK);
    private static final String CONTEXT = """
            {"groupId":"grp_workhub","triggerMessageId":"msg_100","messages":[
              {"messageId":"msg_98","groupId":"grp_workhub","seq":98,"sentAt":"2026-12-23T09:58:00Z",
               "sender":{"type":"user","id":"wangwu","displayName":"王五"},"text":"青松那边 12 月 30 日上线",
               "attachments":[],"mentions":[]},
              {"messageId":"msg_99","groupId":"grp_workhub","seq":99,"sentAt":"2026-12-23T09:58:30Z",
               "sender":{"type":"user","id":"zhou","displayName":"周工"},"text":"对，周工这边没问题",
               "attachments":[{"fileId":"file_2","fileName":"说明.pdf","sizeBytes":1024,"sha256":"ff","mimeType":"application/pdf"}],
               "mentions":[{"type":"user","id":"wangwu","displayName":"王五"}],
               "quote":{"messageId":"msg_98","text":"青松那边 12 月 30 日上线","attachments":[]}}
            ]}
            """;
    private static final String ACCEPTED = """
            {"status":"accepted","deadlineAt":"2026-12-24T10:00:05Z"}
            """;
    private static final String COMPLETED = """
            {"status":"completed"}
            """;
    private static final byte[] FILE = "附件内容中文".getBytes(StandardCharsets.UTF_8);

    private HttpServer server;
    private ExecutorService workers;
    private String base;
    private final Map<String, Route> routes = new ConcurrentHashMap<>();
    private final List<Recorded> requests = new CopyOnWriteArrayList<>();
    private ImAgentClient client;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        workers = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(workers);
        server.createContext("/", this::handle);
        server.start();
        base = "http://127.0.0.1:" + server.getAddress().getPort();
        client = clientWith(LOOSE_CONNECT, LOOSE_REQUEST);

        json("GET /agent/v1/me", ME);
        json("POST /agent/v1/heartbeat", HEARTBEAT);
        json("GET /agent/v1/tasks", TASKS);
        json("GET /agent/v1/tasks/" + TASK, TASK_DETAIL);
        json("POST /agent/v1/tasks/" + TASK + "/accept", ACCEPTED);
        json("GET /agent/v1/tasks/" + TASK + "/context", CONTEXT);
        routes.put("GET /agent/v1/files/file_1", recorded -> new Reply(200, FILE, "application/octet-stream",
                Map.of("Content-Disposition", List.of("attachment; filename=\"schedule.xlsx\""))));
        json("POST /agent/v1/tasks/" + TASK + "/complete", COMPLETED);
        json("POST /agent/v1/tasks/" + TASK + "/fail", "{\"status\":\"failed\"}");
    }

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
        if (workers != null) {
            workers.shutdownNow();
        }
    }

    // ================= 各接口：发出去的请求与读回来的字段 =================

    @Test
    void meReadsEveryFieldAndSendsTheBearerToken() {
        ImAgentInfo me = client.me(base, TOKEN);

        assertEquals("agt_shihao_001", me.agentId());
        assertEquals("石浩分身", me.displayName());
        assertEquals("dsh", me.assistantType());
        assertEquals("active", me.status());
        assertFalse(me.hookEnabled());
        assertTrue(me.pullEnabled());
        assertEquals(15, me.heartbeatIntervalSeconds());
        assertEquals(45, me.offlineAfterSeconds());
        assertEquals("1.0", me.apiVersion());
        assertEquals(List.of(new ImGroup("grp_workhub", "WorkHub分身联调测试")), me.currentGroups());

        Recorded request = requests.getFirst();
        assertEquals("GET", request.method());
        assertEquals("/agent/v1/me", request.path());
        assertEquals("Bearer " + TOKEN, request.header("Authorization"));
        assertEquals("application/json", request.header("Accept"));
        assertEquals("", request.body());
    }

    @Test
    void groupElementsWithoutARealSampleAreReadInSeveralShapes() {
        json("GET /agent/v1/me", "{\"agentId\":\"a\",\"currentGroups\":[\"g1\",\"g2\"]}");
        assertEquals(List.of(new ImGroup("g1", null), new ImGroup("g2", null)), client.me(base, TOKEN).currentGroups());
        json("GET /agent/v1/me", "{\"agentId\":\"a\"}");
        assertEquals(List.of(), client.me(base, TOKEN).currentGroups());
        json("GET /agent/v1/me", "{\"agentId\":\"a\",\"currentGroups\":[{\"id\":\"g\",\"name\":\"n\"}]}");
        assertEquals(List.of(new ImGroup("g", "n")), client.me(base, TOKEN).currentGroups());
    }

    @Test
    void heartbeatPostsTheInstanceAndAUtcSentAtAndReadsTheReply() {
        ImHeartbeat heartbeat = client.heartbeat(base, TOKEN, "workhub-host-1");

        assertTrue(heartbeat.online());
        assertEquals("2026-12-23T10:00:00Z", heartbeat.serverTime());
        assertEquals("2026-12-23T10:00:12Z", heartbeat.nextHeartbeatBefore());
        assertEquals(0, heartbeat.heartbeatIntervalSeconds(), "平台这次没有返回间隔");

        Recorded request = requests.getFirst();
        assertEquals("POST /agent/v1/heartbeat", request.method() + " " + request.path());
        assertEquals("Bearer " + TOKEN, request.header("Authorization"));
        assertEquals("application/json; charset=utf-8", request.header("Content-type"));
        assertFalse(request.hasHeader("Idempotency-key"), "心跳不带幂等键");
        JsonNode body = JSON.readTree(request.body());
        assertEquals("workhub-host-1", body.path("instanceId").asText());
        assertTrue(body.path("sentAt").asText().matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z"), request.body());
        assertTrue(Duration.between(Instant.parse(body.path("sentAt").asText()), Instant.now()).abs().compareTo(Duration.ofMinutes(1)) < 0,
                "sentAt 是当前的 UTC 时间");
    }

    @Test
    void pendingTasksAreReadFromItemsWithEveryFieldOfTheTaskAndItsTrigger() {
        List<ImTask> tasks = client.listPendingTasks(base, TOKEN, 50);

        assertEquals(2, tasks.size());
        ImTask first = tasks.getFirst();
        assertEquals("tsk_001", first.taskId());
        assertEquals("agt_shihao_001", first.agentId());
        assertEquals("grp_workhub", first.groupId());
        assertEquals("pending", first.status());
        assertEquals("2026-12-23T09:59:00Z", first.createdAt());
        assertEquals("2026-12-23T10:04:00Z", first.acceptBefore());
        assertNull(first.deadlineAt());
        assertEquals("msg_99", first.quotedMessage().path("messageId").asText());
        assertEquals("msg_101", first.receipt().path("messageId").asText());
        assertNull(first.result(), "JSON 的 null 读成空");

        ImTrigger trigger = first.trigger();
        assertEquals("msg_100", trigger.messageId());
        assertEquals(100L, trigger.seq());
        assertEquals("2026-12-23T09:59:00Z", trigger.sentAt());
        assertEquals("@石浩分身 帮我查一下青松 12 月 30 日的排期", trigger.text());
        // 发送人只有类型、标识和显示名，没有邮箱
        assertEquals(new ImActor("user", "shihao", "石浩"), trigger.sender());
        assertEquals(List.of(new ImAttachment("file_1", "排期.xlsx", 20480L,
                        "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08",
                        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet")),
                trigger.attachments());
        assertEquals(List.of("agt_shihao_001"), trigger.mentionedAgentIds());
        assertFalse(first.toString().contains("青松"), "toString 不带 @ 的原文");
        assertFalse(trigger.toString().contains("青松"), "toString 不带 @ 的原文");

        ImTask second = tasks.get(1);
        assertEquals("tsk_002", second.taskId());
        assertEquals(new ImActor("user", "lisi", "李四"), second.trigger().sender());
        assertEquals(List.of(), second.trigger().attachments());
        assertNull(second.quotedMessage(), "没有这个字段时为空");

        Recorded request = requests.getFirst();
        assertEquals("GET /agent/v1/tasks", request.method() + " " + request.path());
        assertEquals("status=pending&limit=50", request.query());
    }

    @Test
    void taskAndContextAreReadWithAllTheirFields() {
        ImTask task = client.getTask(base, TOKEN, TASK);
        assertEquals(TASK, task.taskId());
        assertEquals("accepted", task.status());
        assertEquals("2026-12-24T10:00:05Z", task.deadlineAt());
        assertEquals("/agent/v1/tasks/" + TASK, requests.getFirst().path());

        ImTaskContext context = client.context(base, TOKEN, TASK);
        assertEquals("grp_workhub", context.groupId());
        assertEquals("msg_100", context.triggerMessageId());
        assertEquals(2, context.messages().size());
        ImMessage first = context.messages().getFirst();
        assertEquals("msg_98", first.messageId());
        assertEquals("grp_workhub", first.groupId());
        assertEquals(98L, first.seq());
        assertEquals("2026-12-23T09:58:00Z", first.sentAt());
        assertEquals(new ImActor("user", "wangwu", "王五"), first.sender());
        assertEquals("青松那边 12 月 30 日上线", first.text());
        assertEquals(List.of(), first.attachments());
        assertEquals(List.of(), first.mentions());
        assertNull(first.quote());
        ImMessage second = context.messages().get(1);
        assertEquals(new ImActor("user", "zhou", "周工"), second.sender());
        assertEquals(List.of(new ImActor("user", "wangwu", "王五")), second.mentions());
        assertEquals("msg_98", second.quote().path("messageId").asText());
        assertEquals(List.of(new ImAttachment("file_2", "说明.pdf", 1024L, "ff", "application/pdf")), second.attachments());
        assertFalse(context.toString().contains("青松"), "toString 不带群消息原文");
        assertFalse(second.toString().contains("青松"), "toString 不带群消息原文");
    }

    @Test
    void contextOfANewGroupHasNoHistory() {
        json("GET /agent/v1/tasks/" + TASK + "/context", "{\"groupId\":\"grp_new\",\"messages\":[]}");
        assertEquals(List.of(), client.context(base, TOKEN, TASK).messages());
    }

    @Test
    void acceptSendsAFixedIdempotencyKeyAndReadsTheDeadline() {
        ImAcceptance acceptance = client.accept(base, TOKEN, TASK);

        assertTrue(acceptance.accepted());
        assertEquals("2026-12-24T10:00:05Z", acceptance.deadlineAt());
        Recorded request = requests.getFirst();
        assertEquals("POST /agent/v1/tasks/" + TASK + "/accept", request.method() + " " + request.path());
        assertEquals("wh-accept-" + TASK, request.header("Idempotency-key"));
        assertEquals("Bearer " + TOKEN, request.header("Authorization"));
        assertEquals("{}", request.body());
    }

    @Test
    void completeSendsTheTextAndFailSendsTheReasonBothWithFixedIdempotencyKeys() {
        ImReceipt completed = client.complete(base, TOKEN, TASK, "查到了：12 月 30 日上线");
        assertEquals("completed", completed.status());
        Recorded complete = requests.getFirst();
        assertEquals("POST /agent/v1/tasks/" + TASK + "/complete", complete.method() + " " + complete.path());
        assertEquals("wh-complete-" + TASK, complete.header("Idempotency-key"));
        assertEquals("application/json; charset=utf-8", complete.header("Content-type"));
        assertEquals("查到了：12 月 30 日上线", JSON.readTree(complete.body()).path("text").asText());

        ImReceipt failed = client.fail(base, TOKEN, TASK, ImAgentClient.REASON_UNSUPPORTED, "你的平台账号还没有对应 WorkHub 账号");
        assertEquals("failed", failed.status());
        Recorded fail = requests.get(1);
        assertEquals("POST /agent/v1/tasks/" + TASK + "/fail", fail.method() + " " + fail.path());
        assertEquals("wh-fail-" + TASK, fail.header("Idempotency-key"));
        JsonNode body = JSON.readTree(fail.body());
        assertEquals("unsupported", body.path("reason").asText());
        assertEquals("你的平台账号还没有对应 WorkHub 账号", body.path("message").asText());
    }

    @Test
    void failClipsTheMessageToFiveHundredCharactersAndRejectsOtherReasons() {
        client.fail(base, TOKEN, TASK, "agent_failed", "对".repeat(500));
        assertEquals("对".repeat(500), sentMessage(0), "正好 500 个字符不变");

        // 第 500 和 501 个字符是一个 emoji：不把它从中间切开，截到 499 个字符
        client.fail(base, TOKEN, TASK, "agent_failed", "错".repeat(499) + "\uD83D\uDE00" + "尾巴");
        assertEquals("错".repeat(499), sentMessage(1));

        client.fail(base, TOKEN, TASK, "internal_error", null);
        assertEquals("", sentMessage(2), "没有说明时传空串");

        assertThrows(IllegalArgumentException.class, () -> client.fail(base, TOKEN, TASK, "expired", "x"));
        assertThrows(IllegalArgumentException.class, () -> client.fail(base, TOKEN, TASK, null, "x"));
        assertEquals(3, requests.size(), "原因不合法时不发请求");
    }

    @Test
    void downloadFileReturnsTheBytesWithTypeAndAPlainFileName() {
        ImDownloadedFile file = client.downloadFile(base, TOKEN, "file_1");

        assertArrayEquals(FILE, file.bytes());
        assertEquals(FILE.length, file.size());
        assertEquals("application/octet-stream", file.contentType());
        assertEquals("schedule.xlsx", file.fileName());
        Recorded request = requests.getFirst();
        assertEquals("GET /agent/v1/files/file_1", request.method() + " " + request.path());
        assertEquals("Bearer " + TOKEN, request.header("Authorization"));

        routes.put("GET /agent/v1/files/file_1", recorded -> new Reply(200, FILE, "text/plain",
                Map.of("Content-Disposition", List.of("attachment; filename=\"../../etc/passwd\""))));
        assertEquals("passwd", client.downloadFile(base, TOKEN, "file_1").fileName(), "只取文件名，不带路径");
    }

    @Test
    void attachmentOverTheLimitIsRejected() {
        assertTrue(FILE.length > 8, "样本比 8 字节长");
        ImAgentClientException failure = assertThrows(ImAgentClientException.class,
                () -> client.downloadFile(base, TOKEN, "file_1", 8));

        assertEquals(Category.BAD_RESPONSE, failure.category());
        assertTrue(failure.getMessage().contains("超过大小上限"), failure.getMessage());
        assertArrayEquals(FILE, client.downloadFile(base, TOKEN, "file_1", FILE.length).bytes(), "刚好到上限的能读全");
    }

    // ================= 包着 data 的返回、空正文 =================

    @Test
    void repliesWrappedInDataAndEmptyReceiptsAreAccepted() {
        json("GET /agent/v1/me", "{\"data\":" + ME.strip() + "}");
        assertEquals("agt_shihao_001", client.me(base, TOKEN).agentId());
        json("GET /agent/v1/tasks", "{\"data\":" + TASKS.strip() + "}");
        assertEquals(2, client.listPendingTasks(base, TOKEN, 50).size());
        json("GET /agent/v1/tasks", TASKS.strip());
        assertEquals(2, client.listPendingTasks(base, TOKEN, 50).size(), "不包 data 也行");
        json("POST /agent/v1/tasks/" + TASK + "/accept", "{\"data\":" + ACCEPTED.strip() + "}");
        assertTrue(client.accept(base, TOKEN, TASK).accepted());

        // 交回类接口平台可能返回空正文：按成功处理
        for (String key : List.of("POST /agent/v1/tasks/" + TASK + "/complete", "POST /agent/v1/tasks/" + TASK + "/fail")) {
            routes.put(key, recorded -> new Reply(200, null, null));
        }
        assertNull(client.complete(base, TOKEN, TASK, "结果").status());
        assertNull(client.fail(base, TOKEN, TASK, "agent_failed", "原因").status());
        routes.put("POST /agent/v1/heartbeat", recorded -> new Reply(204, null, null));
        assertFalse(client.heartbeat(base, TOKEN, "workhub-host-1").online());
    }

    // ================= 失败归类 =================

    @Test
    void unauthorizedAndForbiddenMeanTheTokenIsInvalid() {
        error("GET /agent/v1/me", 401, "UNAUTHORIZED", "invalid agent token");
        ImAgentClientException unauthorized = assertThrows(ImAgentClientException.class, () -> client.me(base, TOKEN));
        error("POST /agent/v1/heartbeat", 403, "FORBIDDEN", "agent disabled");
        ImAgentClientException forbidden = assertThrows(ImAgentClientException.class,
                () -> client.heartbeat(base, TOKEN, "workhub-host-1"));

        for (ImAgentClientException failure : List.of(unauthorized, forbidden)) {
            assertEquals(Category.TOKEN_INVALID, failure.category(), failure.getMessage());
            assertTrue(failure.tokenInvalid());
            assertTrue(failure.getMessage().contains("分身密钥"), failure.getMessage());
            assertFalse(failure.getMessage().contains(TOKEN), failure.getMessage());
            assertFalse(String.valueOf(failure.remoteMessage()).contains(TOKEN), failure.remoteMessage());
            assertNull(failure.getCause(), "不保留原始异常");
        }
        assertEquals(401, unauthorized.status());
        assertEquals("UNAUTHORIZED", unauthorized.remoteCode());
        assertEquals("invalid agent token", unauthorized.remoteMessage());
        assertEquals(403, forbidden.status());
    }

    @Test
    void conflictMeansAlreadyTakenOnAcceptCompleteAndFail() {
        error("POST /agent/v1/tasks/" + TASK + "/accept", 409, "TASK_ALREADY_ACCEPTED", "accepted by other instance");
        error("POST /agent/v1/tasks/" + TASK + "/complete", 409, "TASK_TERMINAL", "task already completed");
        error("POST /agent/v1/tasks/" + TASK + "/fail", 409, "TASK_TERMINAL", "task already completed");

        for (Runnable call : List.<Runnable>of(
                () -> client.accept(base, TOKEN, TASK),
                () -> client.complete(base, TOKEN, TASK, "结果"),
                () -> client.fail(base, TOKEN, TASK, "agent_failed", "原因"))) {
            ImAgentClientException failure = assertThrows(ImAgentClientException.class, call::run);
            assertEquals(Category.ALREADY_TAKEN, failure.category(), failure.getMessage());
            assertEquals(409, failure.status());
            assertTrue(failure.getMessage().contains("已被接单或已是终态"), failure.getMessage());
        }
    }

    @Test
    void otherErrorStatusesAreRemoteErrorsCarryingStatusAndCode() {
        error("GET /agent/v1/tasks/" + TASK, 404, "TASK_NOT_FOUND", "no such task");
        error("POST /agent/v1/tasks/" + TASK + "/complete", 422, "TASK_EXPIRED", "accept window passed");
        error("GET /agent/v1/tasks", 429, "RATE_LIMITED", "slow down");
        routes.put("GET /agent/v1/me", recorded -> new Reply(500, "{\"code\":\"INTERNAL\",\"message\":\"boom\"}", "application/json"));
        routes.put("POST /agent/v1/heartbeat", recorded -> new Reply(502, "<html>bad gateway</html>", "text/html"));

        ImAgentClientException notFound = assertThrows(ImAgentClientException.class, () -> client.getTask(base, TOKEN, TASK));
        assertEquals(Category.REMOTE_ERROR, notFound.category());
        assertEquals(404, notFound.status());
        assertEquals("TASK_NOT_FOUND", notFound.remoteCode());
        assertEquals("no such task", notFound.remoteMessage());
        assertTrue(notFound.getMessage().contains("404") && notFound.getMessage().contains("TASK_NOT_FOUND"), notFound.getMessage());
        assertFalse(notFound.getMessage().contains("no such task"), "平台返回的说明不进 getMessage()");
        assertEquals(422, assertThrows(ImAgentClientException.class, () -> client.complete(base, TOKEN, TASK, "结果")).status());
        assertEquals(429, assertThrows(ImAgentClientException.class, () -> client.listPendingTasks(base, TOKEN, 50)).status());
        ImAgentClientException flat = assertThrows(ImAgentClientException.class, () -> client.me(base, TOKEN));
        assertEquals("INTERNAL", flat.remoteCode(), "错误体不带 error 外层时直接读 code");
        assertEquals("boom", flat.remoteMessage());
        ImAgentClientException html = assertThrows(ImAgentClientException.class, () -> client.heartbeat(base, TOKEN, "workhub-host-1"));
        assertEquals(502, html.status());
        assertNull(html.remoteCode(), "错误体不是 JSON 时没有 code");
    }

    @Test
    void payloadsThatDoNotMatchTheProtocolAreBadResponses() {
        routes.put("GET /agent/v1/me", recorded -> new Reply(200, "<html>login</html>", "text/html"));
        assertBad(() -> client.me(base, TOKEN), "不是合法的 JSON");

        json("GET /agent/v1/me", "{}");
        assertBad(() -> client.me(base, TOKEN), "缺少 agentId");

        json("GET /agent/v1/tasks", "{\"total\":0}");
        assertBad(() -> client.listPendingTasks(base, TOKEN, 50), "没有 items");
        json("GET /agent/v1/tasks", "{\"items\":{}}");
        assertBad(() -> client.listPendingTasks(base, TOKEN, 50), "items 不是数组");
        json("GET /agent/v1/tasks", "{\"items\":[{\"status\":\"pending\"}]}");
        assertBad(() -> client.listPendingTasks(base, TOKEN, 50), "任务缺少 taskId");

        json("GET /agent/v1/tasks/" + TASK + "/context", "{\"groupId\":\"grp_workhub\"}");
        assertBad(() -> client.context(base, TOKEN, TASK), "没有 messages");

        routes.put("GET /agent/v1/me", recorded -> new Reply(200, null, null));
        assertBad(() -> client.me(base, TOKEN), "GET 返回空正文");
    }

    @Test
    void invalidArgumentsAreRejectedBeforeAnyRequest() {
        for (Runnable call : List.<Runnable>of(
                () -> client.listPendingTasks(base, TOKEN, 0),
                () -> client.getTask(base, TOKEN, " "),
                () -> client.complete(base, TOKEN, TASK, "  "),
                () -> client.heartbeat(base, TOKEN, ""),
                () -> client.downloadFile(base, TOKEN, "file_1", 0))) {
            IllegalArgumentException rejected = assertThrows(IllegalArgumentException.class, call::run);
            assertFalse(rejected.getMessage().contains(TOKEN), rejected.getMessage());
        }
        assertEquals(0, requests.size(), "入参不合法时不发请求");
    }

    private static void assertBad(Runnable call, String what) {
        ImAgentClientException failure = assertThrows(ImAgentClientException.class, call::run, what);
        assertEquals(Category.BAD_RESPONSE, failure.category(), what + "：" + failure.getMessage());
        assertEquals(0, failure.status());
    }

    // ================= 不可达与超时 =================

    @Test
    void requestTimeoutIsItsOwnCategory() {
        routes.put("GET /agent/v1/me", recorded -> {
            Thread.sleep(3000);
            return new Reply(200, ME, "application/json");
        });
        ImAgentClient quick = clientWith(SHORT_CONNECT, SHORT_REQUEST);

        long start = System.nanoTime();
        ImAgentClientException failure = assertThrows(ImAgentClientException.class, () -> quick.me(base, TOKEN));

        assertEquals(Category.TIMEOUT, failure.category(), failure.getMessage());
        assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(3)) < 0, "请求超时 500 毫秒后不再等");
        assertTrue(failure.getMessage().contains("超时"), failure.getMessage());
        assertNull(failure.getCause());
    }

    @Test
    void unreachableGatewayIsOneCategoryWhetherRefusedOrTimingOut() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closedPort = socket.getLocalPort();
        }
        ImAgentClient quick = clientWith(SHORT_CONNECT, SHORT_REQUEST);

        ImAgentClientException refused = assertThrows(ImAgentClientException.class,
                () -> quick.me("http://127.0.0.1:" + closedPort, TOKEN));
        assertEquals(Category.UNREACHABLE, refused.category(), refused.getMessage());
        assertTrue(refused.getMessage().contains("不可达"), refused.getMessage());

        // 192.0.2.0/24 是文档专用网段，正常不会有人应答：连接超时与被拒绝算同一类
        long start = System.nanoTime();
        ImAgentClientException timingOut = assertThrows(ImAgentClientException.class,
                () -> quick.me("http://192.0.2.1:81", TOKEN));
        assertEquals(Category.UNREACHABLE, timingOut.category(), timingOut.getMessage());
        assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(5)) < 0, "连接超时 300 毫秒后不再等");
        assertTrue(timingOut.getMessage().contains("连接超时") || timingOut.getMessage().contains("不可达"), timingOut.getMessage());
    }

    /** 按给定的连接、请求超时建客户端，写法与生产客户端一致（HTTP/1.1、不跟随重定向）。 */
    private static ImAgentClient clientWith(Duration connect, Duration request) {
        return new ImAgentClient(HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                // 显式直连：开发机常驻代理（http.proxyHost）的 nonProxyHosts 往往不含 127.0.0.1，
                // 连本机已关闭端口会被代理转成超时，「连接被拒」用例就再也到不了 UNREACHABLE 分支
                .proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(connect).followRedirects(HttpClient.Redirect.NEVER).build(), request);
    }

    @Test
    void redirectsAreNotFollowedEvenWithTheDefaultClient() {
        routes.put("GET /agent/v1/me", recorded -> new Reply(302, null, null,
                Map.of("Location", List.of(base + "/agent/v1/heartbeat"))));

        ImAgentClientException failure = assertThrows(ImAgentClientException.class, () -> new ImAgentClient().me(base, TOKEN));

        assertEquals(Category.REMOTE_ERROR, failure.category());
        assertEquals(302, failure.status());
        assertEquals(1, requests.size(), "只发了这一次，没有跟着 Location 再发");
        assertEquals(5, ImAgentClient.CONNECT_TIMEOUT.toSeconds());
        assertEquals(15, ImAgentClient.REQUEST_TIMEOUT.toSeconds());
    }

    @Test
    void defaultClientWorksWithTheProductionTimeouts() {
        assertEquals("agt_shihao_001", new ImAgentClient().me(base, TOKEN).agentId());
        assertEquals("agt_shihao_001", new ImAgentClient().me(base + "/agent/v1", TOKEN).agentId());
    }

    // ================= 地址、编号与密钥 =================

    @Test
    void gatewayMayEndWithASlashOrTheAgentPrefixAndIdsAreEncoded() {
        String odd = "a/b?c&d=e";
        json("POST /agent/v1/tasks/a%2Fb%3Fc%26d%3De/accept", ACCEPTED);

        assertEquals("agt_shihao_001", client.me(base + "/agent/v1", TOKEN).agentId());
        assertEquals("agt_shihao_001", client.me(base + "/agent/v1/", TOKEN).agentId());
        assertEquals("agt_shihao_001", client.me(base + "/", TOKEN).agentId());
        assertEquals("agt_shihao_001", client.me(" " + base + "  ", TOKEN).agentId(), "首尾空白去掉");
        for (Recorded request : requests) {
            assertEquals("/agent/v1/me", request.path());
        }

        assertTrue(client.accept(base, TOKEN, odd).accepted());
        assertEquals("/agent/v1/tasks/a%2Fb%3Fc%26d%3De/accept", requests.getLast().path());
        assertEquals("wh-accept-" + odd, requests.getLast().header("Idempotency-key"));

        assertEquals(Instant.parse("2026-12-23T10:00:00Z"), ImAgentClient.parsePlatformTime("2026-12-23T10:00:00Z"));
        assertEquals(Instant.parse("2026-12-23T02:00:00Z"), ImAgentClient.parsePlatformTime("2026-12-23T10:00:00+08:00"));
        assertEquals(Instant.parse("2026-12-23T10:00:00.123Z"), ImAgentClient.parsePlatformTime("2026-12-23T10:00:00.123Z"));
        assertEquals(Instant.parse("2026-12-23T10:00:00Z"), ImAgentClient.parsePlatformTime("2026-12-23 10:00:00"), "没有时区的按 UTC");
        assertNull(ImAgentClient.parsePlatformTime(" "));
        assertThrows(IllegalArgumentException.class, () -> ImAgentClient.parsePlatformTime("昨天"));
    }

    @Test
    void theSecretNeverAppearsInAnyExceptionMessage() {
        error("GET /agent/v1/me", 500, "ECHO", "saw token " + TOKEN);
        error("POST /agent/v1/tasks/" + TASK + "/complete", 401, "UNAUTHORIZED", TOKEN + " rejected");
        error("POST /agent/v1/tasks/" + TASK + "/fail", 409, "TASK_TERMINAL", "token " + TOKEN);

        for (Runnable call : List.<Runnable>of(
                () -> client.me(base, TOKEN),
                () -> client.complete(base, TOKEN, TASK, "结果"),
                () -> client.fail(base, TOKEN, TASK, "agent_failed", "原因"))) {
            ImAgentClientException failure = assertThrows(ImAgentClientException.class, call::run);
            assertFalse(failure.getMessage().contains(TOKEN), failure.getMessage());
            assertFalse(String.valueOf(failure.remoteCode()).contains(TOKEN), failure.remoteCode());
            assertFalse(String.valueOf(failure.remoteMessage()).contains(TOKEN), failure.remoteMessage());
        }
    }

    @Test
    void invalidGatewayTokenOrIdIsRejectedWithoutEchoingTheInput() {
        String multiline = "abc\ndef";
        for (Runnable call : List.<Runnable>of(
                () -> client.me(base, multiline),
                () -> client.me(base, "abc def"),
                () -> client.me(base, "口令"),
                () -> client.me(base, " "),
                () -> client.me(" ", TOKEN),
                () -> client.me("10.10.117.251:11010", TOKEN),
                () -> client.me("ftp://127.0.0.1:1", TOKEN),
                () -> client.getTask(base, TOKEN, "a\tb"))) {
            IllegalArgumentException rejected = assertThrows(IllegalArgumentException.class, call::run);
            assertFalse(rejected.getMessage().contains(multiline), rejected.getMessage());
            assertFalse(rejected.getMessage().contains("abc def"), rejected.getMessage());
            assertFalse(rejected.getMessage().contains("口令"), rejected.getMessage());
            assertFalse(rejected.getMessage().contains("10.10.117.251") || rejected.getMessage().contains("ftp://"), rejected.getMessage());
            assertFalse(rejected.getMessage().contains("a\tb"), rejected.getMessage());
        }
        assertEquals(0, requests.size(), "入参不合法时不发请求");
    }

    // ================= 假平台 =================

    interface Route {
        Reply handle(Recorded recorded) throws Exception;
    }

    record Recorded(String method, String path, String query, Headers headers, String body) {
        String header(String name) {
            return headers.getFirst(name);
        }

        boolean hasHeader(String name) {
            return headers.containsKey(name);
        }
    }

    private record Reply(int status, byte[] body, String contentType, Map<String, List<String>> headers) {
        Reply(int status, String body, String contentType) {
            this(status, body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8), contentType, Map.of());
        }
    }

    private String sentMessage(int index) {
        return JSON.readTree(requests.get(index).body()).path("message").asText();
    }

    private void json(String key, String body) {
        routes.put(key, recorded -> new Reply(200, body, "application/json"));
    }

    private void error(String key, int status, String code, String message) {
        routes.put(key, recorded -> new Reply(status,
                "{\"error\":{\"code\":\"" + code + "\",\"message\":\"" + message + "\"}}", "application/json"));
    }

    private void handle(HttpExchange exchange) throws IOException {
        Recorded recorded = new Recorded(exchange.getRequestMethod(), exchange.getRequestURI().getRawPath(),
                exchange.getRequestURI().getRawQuery(), exchange.getRequestHeaders(),
                new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        requests.add(recorded);
        Reply reply;
        try {
            Route route = routes.get(recorded.method() + " " + recorded.path());
            reply = route == null
                    ? new Reply(404, "{\"error\":{\"code\":\"NOT_FOUND\",\"message\":\"no route\"}}", "application/json")
                    : route.handle(recorded);
        } catch (Exception failure) {
            reply = new Reply(500, "{\"error\":{\"code\":\"STUB\",\"message\":\"stub failed\"}}", "application/json");
        }
        if (reply.contentType() != null) {
            reply.headers().forEach((name, values) -> exchange.getResponseHeaders().add(name, String.join(",", values)));
            exchange.getResponseHeaders().add("Content-Type", reply.contentType());
        }
        byte[] body = reply.body() == null ? new byte[0] : reply.body();
        exchange.sendResponseHeaders(reply.status(), body.length == 0 ? -1 : body.length);
        if (body.length > 0) {
            exchange.getResponseBody().write(body);
        }
        exchange.close();
    }
}
