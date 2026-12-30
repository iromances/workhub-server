package cn.aslight.workhub.mcp.kubernetes;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KubernetesApiClientTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);

    private final ObjectMapper json = new ObjectMapper();
    private KubernetesStubServer stub;
    private KubernetesConnection connection;

    @BeforeEach
    void setUp() throws Exception {
        stub = new KubernetesStubServer();
        connection = stub.connection();
    }

    @AfterEach
    void tearDown() {
        stub.close();
    }

    @Test
    void getJsonSendsTheBearerTokenOnlyToTheRegisteredClusterPath() throws Exception {
        stub.ok("/version", "{\"gitVersion\":\"v1.28.9\"}");

        try (KubernetesApiClient client = new KubernetesApiClient(connection, TIMEOUT, json)) {
            JsonNode version = client.getJson("/version");
            assertEquals("v1.28.9", version.path("gitVersion").asText());
        }

        KubernetesStubServer.Recorded recorded = stub.requestsTo("/version").getFirst();
        assertEquals("GET", recorded.method());
        assertEquals("Bearer " + KubernetesStubServer.TOKEN, recorded.authorization());
        assertEquals(KubernetesStubServer.path("/version"), recorded.path());
    }

    @Test
    void encodesQueryValuesAsUtf8() {
        assertEquals("app%3Dol-gateway", KubernetesApiClient.encode("app=ol-gateway"));
        assertEquals("%E4%B8%AD%E6%96%87", KubernetesApiClient.encode("中文"));
    }

    @Test
    void refusesPathsThatWouldLeaveTheRegisteredBaseAddress() throws Exception {
        try (KubernetesApiClient client = new KubernetesApiClient(connection, TIMEOUT, json)) {
            for (String path : new String[]{"//evil.example.com/api", "https://evil.example.com/api", "/api/../secret",
                    "/api/v1#fragment", "api/v1", "/api/v1/pods?x=1#y"}) {
                assertThrows(IllegalArgumentException.class, () -> client.getJson(path), path);
            }
            assertTrue(stub.requests.isEmpty(), "非法路径不应该发出任何请求");
        }
    }

    @Test
    void turnsApiErrorsIntoStatusReasonAndMessage() throws Exception {
        String pod = "/api/v1/namespaces/test-ol/pods/ol-gateway-abc";
        stub.json(KubernetesStubServer.path(pod), 403, "{\"kind\":\"Status\",\"reason\":\"Forbidden\","
                + "\"message\":\"pods is forbidden: User \\\"reader\\\" cannot get resource\"}");

        try (KubernetesApiClient client = new KubernetesApiClient(connection, TIMEOUT, json)) {
            KubernetesApiException ex = assertThrows(KubernetesApiException.class, () -> client.getJson(pod));
            assertEquals(403, ex.status());
            assertEquals("Forbidden", ex.reason());
            assertTrue(ex.hasReason("Forbidden"));
            assertEquals("K8s API 请求失败（HTTP 403：Forbidden）", ex.getMessage());
        }
    }

    @Test
    void retriesOnceOnTransientFailuresButNotOnClientErrors() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        stub.handler(KubernetesStubServer.path("/flaky"), recorded -> attempts.incrementAndGet() == 1
                ? KubernetesStubServer.Reply.json(503, "{\"kind\":\"Status\",\"reason\":\"ServiceUnavailable\"}")
                : KubernetesStubServer.Reply.json(200, "{\"ok\":true}"));
        stub.json(KubernetesStubServer.path("/missing"), 404, "{\"kind\":\"Status\",\"reason\":\"NotFound\"}");

        try (KubernetesApiClient client = new KubernetesApiClient(connection, TIMEOUT, json)) {
            assertTrue(client.getJson("/flaky").path("ok").asBoolean());
            assertEquals(2, attempts.get());

            KubernetesApiException notFound = assertThrows(KubernetesApiException.class, () -> client.getJson("/missing"));
            assertEquals(404, notFound.status());
        }
        assertEquals(1, stub.requestsTo("/missing").size(), "4xx 不重试");
    }

    @Test
    void neverFollowsRedirects() throws Exception {
        stub.handler(KubernetesStubServer.path("/redirect-me"),
                recorded -> KubernetesStubServer.Reply.redirect(stub.url("/k8s/clusters/other/api")));

        try (KubernetesApiClient client = new KubernetesApiClient(connection, TIMEOUT, json)) {
            KubernetesApiException ex = assertThrows(KubernetesApiException.class, () -> client.getJson("/redirect-me"));
            assertEquals(302, ex.status());
        }
        assertTrue(stub.requests.stream().noneMatch(request -> request.path().equals("/k8s/clusters/other/api")),
                "重定向目标不应该被请求");
    }

    @Test
    void readsTextTruncatedToTheRequestedBytes() throws Exception {
        String log = "/api/v1/namespaces/test-ol/pods/ol-gateway-abc/log?tailLines=3";
        stub.text(KubernetesStubServer.path(log), 200, "line-1\nline-2\nline-3\n");

        try (KubernetesApiClient client = new KubernetesApiClient(connection, TIMEOUT, json)) {
            KubernetesApiClient.LogText full = client.getText(log, 1000);
            assertEquals("line-1\nline-2\nline-3\n", full.text());
            assertFalse(full.truncated());

            // "line-1\nline-2" 正好 13 个字节
            KubernetesApiClient.LogText cut = client.getText(log, 13);
            assertEquals("line-1\nline-2", cut.text());
            assertTrue(cut.truncated());
        }
    }

    @Test
    void givesUpWhenTheResponseExceedsTwoMebibytes() throws Exception {
        stub.handler(KubernetesStubServer.path("/huge"),
                recorded -> KubernetesStubServer.Reply.json(200, "{\"items\":[\"" + "x".repeat(3 * 1024 * 1024) + "\"]}"));

        try (KubernetesApiClient client = new KubernetesApiClient(connection, Duration.ofSeconds(10), json)) {
            IOException ex = assertThrows(IOException.class, () -> client.getJson("/huge"));
            assertEquals("K8s API 响应超过 2 MiB 上限", ex.getMessage());
        }
    }

    @Test
    void timesOutInsteadOfHanging() throws Exception {
        stub.handler(KubernetesStubServer.path("/slow"), recorded -> {
            try {
                Thread.sleep(1500);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            return KubernetesStubServer.Reply.json(200, "{\"ok\":true}");
        });

        try (KubernetesApiClient client = new KubernetesApiClient(connection, Duration.ofMillis(300), json)) {
            IOException ex = assertThrows(IOException.class, () -> client.getJson("/slow"));
            assertInstanceOf(HttpTimeoutException.class, ex);
            assertEquals("K8s API 请求超时", ex.getMessage());
        }
        assertEquals(2, stub.requestsTo("/slow").size(), "超时后重试一次");
    }

    @Test
    void trustsOnlyThePinnedCertificate() throws Exception {
        stub.ok("/version", "{\"gitVersion\":\"v1.28.9\"}");

        try (KubernetesApiClient pinned = new KubernetesApiClient(stub.connection(KubernetesStubServer.caCertPem()),
                TIMEOUT, json)) {
            assertEquals("v1.28.9", pinned.getJson("/version").path("gitVersion").asText());
        }
        // 运行环境的默认信任库不认识这张自签证书
        try (KubernetesApiClient unpinned = new KubernetesApiClient(stub.connection(null), TIMEOUT, json)) {
            assertThrows(IOException.class, () -> unpinned.getJson("/version"));
        }
        // CA 写错时直接建不出连接
        assertThrows(IOException.class,
                () -> new KubernetesApiClient(stub.connection("not-a-certificate"), TIMEOUT, json));
    }

    @Test
    void reportsConnectionFailuresAsIoErrors() throws Exception {
        KubernetesConnection elsewhere = new KubernetesConnection("https://127.0.0.1:1/k8s/clusters/c-1",
                KubernetesStubServer.caCertPem(), KubernetesStubServer.TOKEN);
        try (KubernetesApiClient client = new KubernetesApiClient(elsewhere, TIMEOUT, json)) {
            assertThrows(IOException.class, () -> client.getJson("/version"));
        }
    }
}
