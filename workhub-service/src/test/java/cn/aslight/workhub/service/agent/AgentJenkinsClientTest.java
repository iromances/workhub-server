package cn.aslight.workhub.service.agent;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import cn.aslight.workhub.service.agent.AgentJenkinsClient.InputReceipt;
import cn.aslight.workhub.service.agent.AgentJenkinsClient.InputStatus;
import org.junit.jupiter.api.*;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** 真实 loopback HTTP 验证认证、队列/构建回执和未知响应；不连接真实 Jenkins。 */
class AgentJenkinsClientTest {
    private HttpServer server;
    private ExecutorService executor;
    private AgentJenkinsClient client;
    private AgentJenkinsClient.Target target;
    private final Map<String, Reply> replies = new ConcurrentHashMap<>();
    private final List<Request> requests = new CopyOnWriteArrayList<>();
    private final ObjectMapper json = new ObjectMapper();
    private final Map<String, String> parameters = Map.of("REQUEST_ID", "request-1", "COMMIT_SHA", "a".repeat(40));
    private final String job = "/jenkins/job/team/job/app/";

    @BeforeEach void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        executor = Executors.newVirtualThreadPerTaskExecutor(); server.setExecutor(executor);
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            requests.add(new Request(exchange.getRequestMethod(), exchange.getRequestURI().getPath(), body,
                    exchange.getRequestHeaders().getFirst("Authorization")));
            Reply reply = replies.getOrDefault(exchange.getRequestURI().getPath(), new Reply(404, "{}", null, 0));
            try (exchange) {
                if (reply.delay > 0) Thread.sleep(reply.delay);
                if (reply.location != null) exchange.getResponseHeaders().set("Location", reply.location);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                byte[] response = reply.body.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(reply.status, response.length); exchange.getResponseBody().write(response);
            } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
            catch (java.io.IOException ignored) { /* 超时测试由客户端主动断开本地连接。 */ }
        });
        server.start();
        target = new AgentJenkinsClient.Target(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/jenkins/"), List.of("team", "app"), "fixture", "dummy-token");
        client = new AgentJenkinsClient(json, Duration.ofSeconds(2));
    }
    @AfterEach void stop() { client.close(); server.stop(0); executor.shutdownNow(); }

    @Test void probeReadsParameterDefinitionsWithoutTriggeringBuild() {
        reply(job + "api/json", Map.of("fullName", "team/app", "buildable", true,
                "actions", List.of(Map.of("parameterDefinitions", List.of(Map.of("name", "REQUEST_ID"), Map.of("name", "COMMIT_SHA"))))));
        var probe = client.probe(target);
        assertTrue(probe.buildable()); assertEquals("team/app", probe.jobName());
        assertEquals(List.of("COMMIT_SHA", "REQUEST_ID"), probe.parameterNames());
        assertEquals(1, requests.size()); assertEquals("GET", requests.getFirst().method);
        assertTrue(requests.getFirst().authorization.startsWith("Basic "));
        assertFalse(target.toString().contains("dummy-token"));
        assertFalse(json.writeValueAsString(target).contains("dummy-token"));
    }

    @Test void onlyOneSuccessfulConfiguredStageFromTheExactRunProvesHealth() {
        var path = job + "124/wfapi/describe";
        var passed = Map.of("name","健康核验","status","SUCCESS");
        assertFalse(client.healthStageSucceeded(target, 124, "健康核验"));
        reply(path, Map.of("id", "124", "status","SUCCESS", "stages",List.of(passed)));
        assertTrue(client.healthStageSucceeded(target, 124, "健康核验"));
        assertFalse(client.healthStageSucceeded(target, 124, "健康"));
        for (Object run : List.of(
                Map.of("id","123","status","SUCCESS","stages",List.of(passed)),
                Map.of("id","124","status","FAILED","stages",List.of(passed)),
                Map.of("id","124","status","SUCCESS","stages",List.of(passed,passed)),
                Map.of("id","124","status","SUCCESS","stages",List.of(Map.of("name","健康核验","status","NOT_EXECUTED"))))) {
            reply(path, run);
            assertFalse(client.healthStageSucceeded(target, 124, "健康核验"));
        }
        assertTrue(requests.stream().allMatch(request -> "GET".equals(request.method())));
    }

    @Test void parameterDefinitionsExposeTypeChoicesAndDefaultButNeverPasswordOrFileValues() {
        reply(job + "api/json", Map.of("buildable", true,
                "property", List.of(Map.of("parameterDefinitions", List.of(
                        Map.of("name", "NAMESPACE", "type", "ChoiceParameterDefinition", "choices", List.of("test-ol", "sit-ol"),
                                "defaultParameterValue", Map.of("value", "test-ol"), "description", "选环境"),
                        Map.of("name", "DEPLOY_TOKEN", "type", "PasswordParameterDefinition",
                                "defaultParameterValue", Map.of("value", "should-not-leak")),
                        Map.of("name", "KEY_FILE", "type", "FileParameterDefinition"),
                        Map.of("type", "StringParameterDefinition"),
                        Map.of("name", "NOTE", "type", "TextParameterDefinition", "description", "x".repeat(400)))))));
        var definitions = client.parameterDefinitions(target);
        assertEquals(List.of("NAMESPACE", "DEPLOY_TOKEN", "KEY_FILE", "NOTE"),
                definitions.stream().map(item -> item.get("name")).toList(), "没有名称的条目跳过");
        var namespace = definitions.getFirst();
        assertEquals("ChoiceParameterDefinition", namespace.get("type"));
        assertEquals(List.of("test-ol", "sit-ol"), namespace.get("choices"));
        assertEquals("test-ol", namespace.get("defaultValue"));
        assertEquals("选环境", namespace.get("description"));
        for (var item : definitions.subList(1, 3)) {
            assertEquals(Set.of("name", "type"), item.keySet(), "密码与文件类只给名称和类型：" + item.get("name"));
        }
        assertEquals(300, ((String) definitions.get(3).get("description")).length(), "说明截到 300 字符");
        assertEquals(1, requests.size(), "只取一次 Job 定义");
    }

    @Test void submitsExactParametersOnceAndReturnsBoundedQueueIdentity() {
        replies.put(job + "buildWithParameters", new Reply(201, "{}", target.baseUri() + "queue/item/12/", 0));
        assertEquals(12, client.submit(target, parameters));
        assertEquals(1, requests.size()); assertEquals("POST", requests.getFirst().method);
        assertEquals("COMMIT_SHA=" + "a".repeat(40) + "&REQUEST_ID=request-1", requests.getFirst().body);
    }

    @Test void rejectsCrossOriginQueueWithoutFollowingOrLeakingCredentials() {
        replies.put(job + "buildWithParameters", new Reply(201, "{}", "https://untrusted.example/queue/item/12/", 0));
        assertThrows(AgentJenkinsClient.SubmissionUnknown.class, () -> client.submit(target, parameters));
        assertEquals(1, requests.size());
    }

    @Test void distinguishesRejectedSubmissionFromUnknownAndNeverRetriesEither() {
        replies.put(job + "buildWithParameters", new Reply(403, "{}", null, 0));
        assertThrows(AgentJenkinsClient.SubmissionRejected.class, () -> client.submit(target, parameters));
        replies.put(job + "buildWithParameters", new Reply(500, "{}", null, 0));
        assertThrows(AgentJenkinsClient.SubmissionUnknown.class, () -> client.submit(target, parameters));
        assertEquals(2, requests.size());
    }

    @Test void queueAndBuildRequireMatchingJobAndActualParameters() {
        reply("/jenkins/queue/item/12/api/json", Map.of("id", 12, "task", Map.of("url", target.jobUri("").toString()),
                "executable", Map.of("number", 21, "url", target.jobUri("21/").toString()), "actions", actions(parameters)));
        var queue = client.queue(target, 12, parameters);
        assertEquals("STARTED", queue.state()); assertEquals(21, queue.buildNumber()); assertTrue(queue.parametersMatch());
        reply(job + "21/api/json", Map.of("number", 21, "url", target.jobUri("21/").toString(), "building", false,
                "result", "SUCCESS", "queueId", 12, "actions", actions(Map.of("REQUEST_ID", "request-1", "COMMIT_SHA", "b".repeat(40)))));
        var build = client.build(target, 21, parameters);
        assertEquals("SUCCESS", build.result()); assertFalse(build.parametersMatch());
        reply("/jenkins/queue/item/12/api/json", Map.of("id", 12, "task", Map.of("url", target.baseUri() + "job/wrong/"), "actions", actions(parameters)));
        assertThrows(AgentJenkinsClient.ClientFailure.class, () -> client.queue(target, 12, parameters));
    }

    @Test void expiredQueueRecoversBuildByCorrelationButZeroMatchesRemainUnknown() {
        assertEquals("EXPIRED", client.queue(target, 12, parameters).state());
        reply("/jenkins/queue/api/json", Map.of("items", List.of()));
        reply(job + "api/json", Map.of("builds", List.of(build(21, 12, parameters))));
        var found = client.find(target, "REQUEST_ID", "request-1", parameters);
        assertEquals("FOUND", found.state()); assertEquals(List.of(21L), found.buildNumbers());
        reply(job + "api/json", Map.of("builds", List.of()));
        assertEquals("NOT_FOUND_IN_WINDOW", client.find(target, "REQUEST_ID", "request-1", parameters).state());
        assertTrue(requests.stream().noneMatch(request -> "POST".equals(request.method)));
    }

    @Test void comparesNativeBooleanParametersWithoutLosingExactCommitChecks() {
        var expected = new TreeMap<>(parameters); expected.put("RESTART", "false");
        reply(job + "21/api/json", Map.of("number", 21, "url", target.jobUri("21/").toString(), "building", true,
                "actions", List.of(Map.of("parameters", List.of(Map.of("name", "REQUEST_ID", "value", "request-1"),
                        Map.of("name", "COMMIT_SHA", "value", "a".repeat(40)), Map.of("name", "RESTART", "value", false))))));
        assertTrue(client.build(target, 21, expected).parametersMatch());
        expected.put("RESTART", "true"); assertFalse(client.build(target, 21, expected).parametersMatch());
    }

    @Test void detectsDuplicateBuildsOrChangedFixedParametersDuringRecovery() {
        reply("/jenkins/queue/api/json", Map.of("items", List.of()));
        reply(job + "api/json", Map.of("builds", List.of(build(21, 12, parameters), build(22, 13, parameters))));
        assertEquals("DUPLICATE", client.find(target, "REQUEST_ID", "request-1", parameters).state());
        reply(job + "api/json", Map.of("builds", List.of(build(21, 12, Map.of("REQUEST_ID", "request-1", "COMMIT_SHA", "b".repeat(40))))));
        assertEquals("PARAMETER_MISMATCH", client.find(target, "REQUEST_ID", "request-1", parameters).state());
    }

    @Test void readsActualDeploymentReceiptSeparatelyAndCannotTraverseArtifacts() {
        reply(job + "21/artifact/reports/deployment.json", Map.of("requestId", "request-1", "actualSha", "a".repeat(40)));
        assertEquals("a".repeat(40), client.receipt(target, 21, "reports/deployment.json").path("actualSha").asText());
        assertThrows(IllegalArgumentException.class, () -> client.receipt(target, 21, "../config.xml"));
        assertThrows(IllegalArgumentException.class, () -> client.receipt(target, 21, "reports/%2e%2e/x"));
        assertEquals(1, requests.size());
    }

    @Test void timeoutLeavesSubmissionUnknownAndDoesNotIssueSecondPost() {
        client.close(); client = new AgentJenkinsClient(json, Duration.ofMillis(150));
        replies.put(job + "buildWithParameters", new Reply(201, "{}", target.baseUri() + "queue/item/12/", 700));
        assertThrows(AgentJenkinsClient.SubmissionUnknown.class, () -> client.submit(target, parameters));
        assertTrue(requests.size() <= 1); // 连接阶段超时也不假定远端未接收。
    }

    @Test void limitsLargeResponsesAndRejectsRedirects() {
        replies.put(job + "api/json", new Reply(200, "x".repeat(1024 * 1024 + 1), null, 0));
        assertThrows(AgentJenkinsClient.ClientFailure.class, () -> client.probe(target));
        replies.put(job + "api/json", new Reply(302, "{}", "/other", 0));
        assertThrows(AgentJenkinsClient.ClientFailure.class, () -> client.probe(target));
        assertTrue(requests.stream().noneMatch(request -> request.path.equals("/other")));
    }

    @Test void rejectsUnsafeInstanceJobAndParameterInputBeforeHttp() {
        for (String url : List.of("file:///tmp", "https://user:secret@example.com/", "https://example.com/..", "https://example.com/?token=x")) {
            assertThrows(IllegalArgumentException.class, () -> new AgentJenkinsClient.Target(URI.create(url), List.of("app"), "user", "token"));
        }
        assertThrows(IllegalArgumentException.class, () -> new AgentJenkinsClient.Target(target.baseUri(), List.of(".."), "user", "token"));
        assertThrows(IllegalArgumentException.class, () -> client.submit(target, Map.of("bad name", "value")));
        assertTrue(requests.isEmpty());
    }

    private final String pending = job + "27/wfapi/pendingInputActions";
    private final String proceed = job + "27/input/Release_1/proceedEmpty";

    private Map<String, Object> releaseAction() {
        return new LinkedHashMap<>(Map.of("id", "Release_1", "message", "是否发布？",
                "proceedText", "Proceed", "inputs", List.of(), "proceedUrl", proceed));
    }

    @Test void checksBothPluginLinkFormatsButPostsOnlyToBoundEmptyInput() {
        for (String link : List.of(proceed, job + "27/wfapi/inputSubmit?inputId=Release_1",
                target.jobUri("27/input/Release_1/proceedEmpty").toString())) {
            requests.clear();
            var action = releaseAction();
            action.put("proceedUrl", link);
            reply(pending, List.of(action));
            replies.put(proceed, new Reply(200, "", null, 0));
            var input = client.pendingReleaseInput(target, 27);
            assertEquals(InputStatus.READY, input.status());
            assertEquals("Release_1", input.id());
            assertEquals(InputReceipt.ACCEPTED, client.confirmTestRelease(target, 27, input.id()));
            assertEquals(List.of(pending, pending, proceed), requests.stream().map(Request::path).toList());
            assertEquals(List.of("GET", "GET", "POST"), requests.stream().map(Request::method).toList());
            assertEquals("", requests.getLast().body());
            assertTrue(requests.getLast().authorization().startsWith("Basic "));
        }
    }

    @Test void rejectsUnverifiedPromptsParametersAndForeignLinksWithoutPosting() {
        for (var replacement : List.of(
                Map.of("message", "是否执行 SQL？"), Map.of("message", "是否强制覆盖？"),
                Map.of("proceedText", "强制发布"), Map.of("proceedText", "独立执行脚本"),
                Map.of("message", "是否发布？请回滚"), Map.of("id", "../other"),
                Map.of("inputs", List.of(Map.of("name", "version"))), Map.of("inputs", "[]"),
                Map.of("parameters", List.of(1)), Map.of("proceedUrl", "https://other.invalid" + proceed),
                Map.of("proceedUrl", proceed.replace("27/", "28/")),
                Map.of("proceedUrl", proceed.replace("app/", "other/")),
                Map.of("proceedUrl", proceed.replace("proceedEmpty", "abort")),
                Map.of("proceedUrl", job + "27/wfapi/inputSubmit?inputId=Other"),
                Map.of("proceedUrl", proceed + "?other=true"))) {
            var action = releaseAction();
            action.putAll(replacement);
            reply(pending, List.of(action));
            assertEquals(InputStatus.MANUAL, client.pendingReleaseInput(target, 27).status(), replacement.toString());
            assertEquals(InputReceipt.CHANGED, client.confirmTestRelease(target, 27, "Release_1"));
        }
        for (String field : List.of("inputs", "id", "message", "proceedUrl")) {
            var action = releaseAction();
            action.remove(field);
            reply(pending, List.of(action));
            assertEquals(InputStatus.MANUAL, client.pendingReleaseInput(target, 27).status());
        }
        reply(pending, List.of(releaseAction(), releaseAction()));
        assertEquals(InputStatus.MANUAL, client.pendingReleaseInput(target, 27).status());
        reply(pending, List.of(releaseAction()));
        assertEquals(InputReceipt.CHANGED, client.confirmTestRelease(target, 27, "PreviouslySeen"));
        reply(pending, List.of());
        assertEquals(InputStatus.NONE, client.pendingReleaseInput(target, 27).status());
        assertEquals(InputReceipt.CHANGED, client.confirmTestRelease(target, 27, "Release_1"));
        assertTrue(requests.stream().allMatch(r -> pending.equals(r.path()) && "GET".equals(r.method())));
    }

    @Test void neverFollowsConfirmationRedirectsOrTreatsAccessFailureAsAnEmptyQueue() {
        for (var failure : List.of(new Reply(403, "", null, 0), new Reply(404, "", null, 0),
                new Reply(302, "", "/login", 0), new Reply(200, "<html>login</html>", null, 0),
                new Reply(200, "{}", null, 0))) {
            replies.put(pending, failure);
            assertEquals(InputStatus.UNAVAILABLE, client.pendingReleaseInput(target, 27).status());
        }
        replies.put(pending, new Reply(503, "", null, 0));
        assertThrows(AgentJenkinsClient.ClientFailure.class, () -> client.pendingReleaseInput(target, 27));
        reply(pending, List.of(releaseAction()));
        replies.put(proceed, new Reply(403, "", null, 0));
        assertEquals(InputReceipt.REJECTED, client.confirmTestRelease(target, 27, "Release_1"));
        for (var ambiguous : List.of(new Reply(302, "", "/login", 0), new Reply(200, "login", null, 0),
                new Reply(500, "", null, 0))) {
            replies.put(proceed, ambiguous);
            assertEquals(InputReceipt.UNCERTAIN, client.confirmTestRelease(target, 27, "Release_1"));
        }
        assertTrue(requests.stream().noneMatch(r -> "/login".equals(r.path())));
        assertEquals(4, requests.stream().filter(r -> "POST".equals(r.method())).count());
    }

    @Test void verifyingBeforeConfirmationRequiresTheExactRunningBuildAndAllParameters() {
        var details = new HashMap<>(build(27, 55, parameters));
        details.put("building", true);
        String path = job + "27/api/json";
        reply(path, details);
        assertTrue(client.matchesRunningTestBuild(target, 27, 55, parameters));
        assertFalse(client.matchesRunningTestBuild(target, 27, 56, parameters));
        var extra = new HashMap<>(parameters);
        extra.put("FORCE_DEPLOY", "true");
        for (Object bad : List.of(actions(extra), actions(Map.of("REQUEST_ID", "request-1")),
                List.of(actions(parameters).getFirst(), actions(parameters).getFirst()))) {
            details.put("actions", bad);
            reply(path, details);
            assertFalse(client.matchesRunningTestBuild(target, 27, 55, parameters));
        }
        details.put("actions", actions(parameters));
        details.put("building", false);
        reply(path, details);
        assertFalse(client.matchesRunningTestBuild(target, 27, 55, parameters));
        details.put("url", target.jobUri("28/").toString());
        reply(path, details);
        assertThrows(AgentJenkinsClient.ClientFailure.class,
                () -> client.matchesRunningTestBuild(target, 27, 55, parameters));
        assertTrue(requests.stream().allMatch(r -> "GET".equals(r.method())));
    }

    private List<Object> actions(Map<String, String> values) {
        return List.of(Map.of("parameters", values.entrySet().stream().map(entry -> Map.of("name", entry.getKey(), "value", entry.getValue())).toList()));
    }
    private Map<String, Object> build(int number, int queue, Map<String, String> values) {
        return Map.of("number", number, "queueId", queue, "url", target.jobUri(number + "/").toString(), "actions", actions(values));
    }
    private void reply(String path, Object body) { replies.put(path, new Reply(200, json.writeValueAsString(body), null, 0)); }
    private record Reply(int status, String body, String location, long delay) { }
    private record Request(String method, String path, String body, String authorization) { }
}
