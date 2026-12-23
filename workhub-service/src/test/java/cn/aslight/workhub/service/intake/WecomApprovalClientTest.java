package cn.aslight.workhub.service.intake;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WecomApprovalClientTest {
    private static final String TOKEN = """
            {"errcode":0,"access_token":"token+/=","expires_in":7200}
            """;
    private static final String DETAIL = """
            {"errcode":0,"info":{"sp_no":"001","template_id":"dev"}}
            """;

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = mock(HttpClient.class);
    private final WecomApprovalClient client = new WecomApprovalClient(mapper, http);
    private final Queue<CompletableFuture<HttpResponse<byte[]>>> responses = new ArrayDeque<>();
    private final List<HttpRequest> requests = new ArrayList<>();

    @BeforeEach
    void mockNetwork() {
        when(http.sendAsync(any(HttpRequest.class), any())).thenAnswer(invocation -> {
            HttpRequest request = invocation.getArgument(0);
            assertEquals("https", request.uri().getScheme());
            assertEquals("qyapi.weixin.qq.com", request.uri().getAuthority());
            assertTrue(request.timeout().isPresent());
            requests.add(request);
            return responses.remove();
        });
    }

    @Test
    void listAndDetailUseNewCursorFilterAndSharedToken() {
        json(TOKEN);
        json("""
                {"errcode":0,"sp_no_list":["001","002"],"new_next_cursor":"after+/="}
                """);
        json("""
                {"errcode":0,"sp_no_list":[],"new_next_cursor":"after+/="}
                """);
        json(DETAIL);

        var first = client.list("corp", "a&b", "dev", 100, 200, null, 5);
        assertEquals(List.of("001", "002"), first.codes());
        assertEquals("after+/=", first.nextCursor());
        var second = client.list("corp", "a&b", "dev", 100, 200, first.nextCursor(), 5);
        assertNull(second.nextCursor());
        assertTrue(second.codes().isEmpty());
        assertEquals("dev", client.detail("corp", "a&b", "001").path("template_id").asText());

        assertEquals(4, requests.size());
        assertEquals("/cgi-bin/gettoken", requests.getFirst().uri().getPath());
        assertEquals("corpid=corp&corpsecret=a%26b", requests.getFirst().uri().getRawQuery());
        assertEquals("/cgi-bin/oa/getapprovalinfo", requests.get(1).uri().getPath());
        assertEquals("access_token=token%2B%2F%3D", requests.get(1).uri().getRawQuery());
        assertEquals(mapper.readTree("""
                {"starttime":"100","endtime":"200","new_cursor":"","size":5,
                 "filters":[{"key":"template_id","value":"dev"}]}
                """), requestBody(1));
        assertEquals("after+/=", requestBody(2).path("new_cursor").asText());
        assertEquals("/cgi-bin/oa/getapprovaldetail", requests.get(3).uri().getPath());
        assertEquals("001", requestBody(3).path("sp_no").asText());
    }

    @Test
    void invalidRangeOrMissingConfigurationDoesNotContactWecom() {
        assertThrows(IllegalArgumentException.class, () -> client.list("c", "s", "dev", 0, 31 * 86400 + 1, null));
        assertThrows(IllegalArgumentException.class, () -> client.list("c", "s", "dev", 1, 2, null, 101));
        assertThrows(IllegalArgumentException.class, () -> client.detail("c", "", "001"));
        assertThrows(IllegalArgumentException.class, () -> client.download("c", "s", "m", 0));
        assertTrue(requests.isEmpty());
    }

    @Test
    void syncMayRequestUpToOneHundredCodesPerPage() throws Exception {
        json(TOKEN);
        json("{\"errcode\":0,\"sp_no_list\":[\"001\"],\"new_next_cursor\":\"\"}");

        var page = client.list("corp", "s", "dev", 1, 2, null, 100);

        assertEquals(List.of("001"), page.codes());
        assertNull(page.nextCursor());
        assertEquals(100, requestBody(1).path("size").asInt());
    }

    @Test
    void changedCredentialFetchesFreshTokenAndWrongNumberIsRejected() {
        json(TOKEN);
        json(DETAIL);
        json(TOKEN);
        json(DETAIL);
        client.detail("c", "old", "001");
        assertThrows(IllegalArgumentException.class, () -> client.detail("c", "new", "002"));
        assertEquals("corpid=c&corpsecret=new", requests.get(2).uri().getRawQuery());
    }

    @Test
    void expiredMediaTokenIsRefreshedAndFilenameIsSanitized() {
        json(TOKEN);
        reply(200, Map.of(), " \n{\"errcode\":42001}");
        json(TOKEN.replace("token+/=", "renewed"));
        reply(200, Map.of("Content-Disposition", List.of("attachment; filename=\"../../sample.xlsx\"")), "data");

        var file = client.download("c", "s", "m+&/=", 100);
        assertEquals("sample.xlsx", file.filename());
        assertEquals("application/octet-stream", file.contentType());
        assertArrayEquals("data".getBytes(StandardCharsets.UTF_8), file.bytes());
        assertEquals(4, requests.size());
        assertEquals("/cgi-bin/media/get", requests.get(3).uri().getPath());
        assertEquals("access_token=renewed&media_id=m%2B%26%2F%3D", requests.get(3).uri().getRawQuery());
    }

    @Test
    void retriesOnlyOnceAndDoesNotEchoProviderError() {
        json(TOKEN);
        json("{\"errcode\":40014}");
        json(TOKEN);
        json("{\"errcode\":42001,\"errmsg\":\"private URL\"}");
        var error = assertThrows(IllegalArgumentException.class, () -> client.detail("c", "s", "001"));
        assertFalse(error.getMessage().contains("private"));
        assertEquals(4, requests.size());
    }

    @Test
    void rejectsRedirectEmptyOversizeAndErrorDocumentEvenWhenLabeledBinary() {
        json(TOKEN);
        reply(302, Map.of("Location", List.of("https://example.invalid/")), "moved");
        reply(200, Map.of(), "");
        reply(200, Map.of(), "x".repeat(101));
        reply(200, Map.of("Content-Type", List.of("application/octet-stream")), "\ufeff {\"errcode\":40007}");
        reply(200, Map.of("Content-Type", List.of("application/json")), "{\"download_url\":\"https://example.invalid/\"}");
        for (int i = 0; i < 5; i++) {
            assertThrows(IllegalArgumentException.class, () -> client.download("c", "s", "m", 100));
        }
        assertEquals(6, requests.size());
    }

    @Test
    void onlyExplicitMediaErrorAllowsOmissionAndHeadReadsNoOriginalBytes() {
        json(TOKEN);
        reply(200, Map.of("Content-Type", List.of("application/octet-stream")),
                "{\"errcode\":830002,\"errmsg\":\"media download too large, private\"}");
        var error = assertThrows(WecomApprovalClient.MediaTooLarge.class,
                () -> client.download("c", "s", "file-id", 3));
        assertTrue(error.getMessage().contains("830002"));
        assertFalse(error.getMessage().contains("private"));
        reply(206, Map.of("Content-Range", List.of("bytes 0-0/2257156858"),
                "Content-Disposition", List.of("attachment; filename=\"../sample.zip\"")), "");
        assertEquals("sample.zip", client.mediaFilename("c", "s", "file-id"));
        assertEquals("HEAD", requests.getLast().method());
        assertEquals("bytes=0-0", requests.getLast().headers().firstValue("Range").orElseThrow());
        assertEquals(3, requests.size());
    }

    @Test
    void nameProbeRequiresValidatedPartialHeaderAndNeverFallsBackToGet() {
        json(TOKEN);
        for (String range : List.of("bytes 1-1/100", "bytes 0-0/0", "bytes 0-0/100")) {
            reply(206, Map.of("Content-Range", List.of(range),
                    "Content-Disposition", List.of("attachment; filename=\"private-media-id.zip\"")), "");
            assertNull(client.mediaFilename("c", "s", "private-media-id"));
        }
        reply(302, Map.of("Location", List.of("https://example.invalid/")), "");
        assertNull(client.mediaFilename("c", "s", "file-id"));
        responses.add(CompletableFuture.failedFuture(new IOException("private URL")));
        assertNull(client.mediaFilename("c", "s", "file-id"));
        assertEquals(6, requests.size());
        assertTrue(requests.stream().skip(1).allMatch(r -> r.method().equals("HEAD")));
    }

    @Test
    void ignoresErrorLikeFieldsInsideARealFileAndRejectsLookalikeCodesAndOtherOperations() {
        json(TOKEN);
        json("{\"errcode\":830002,\"errmsg\":\"private\"}");
        var detail = assertThrows(IllegalArgumentException.class, () -> client.detail("c", "s", "001"));
        assertFalse(detail instanceof WecomApprovalClient.MediaTooLarge);
        assertTrue(detail.getMessage().contains("审批详情") && detail.getMessage().contains("830002"));
        for (String raw : List.of("\"830002\"", "830002.1", "4295797298", "40007", "48002", "45009", "999999")) {
            json("{\"errcode\":" + raw + ",\"errmsg\":\"media download too large, private\"}");
            var failure = assertThrows(IllegalArgumentException.class, () -> client.download("c", "s", "file-id", 100));
            assertFalse(failure instanceof WecomApprovalClient.TooLarge);
            assertFalse(failure.getMessage().contains("private"));
            assertTrue(failure.getMessage().contains("下载企微附件"));
        }
        String body = "{\"errcode\":830002}";
        reply(200, Map.of("Content-Disposition", List.of("attachment; filename=\"sample.json\"")), body);
        assertArrayEquals(body.getBytes(StandardCharsets.UTF_8), client.download("c", "s", "file-id", 100).bytes());
    }

    /** 超过读取上限与网络故障分开报：附件放不下不是临时问题，调用方据此不重试。 */
    @Test
    void oversizeAttachmentIsReportedAsTooLarge() {
        json(TOKEN);
        reply(200, Map.of(), "x".repeat(101));
        var error = assertThrows(WecomApprovalClient.TooLarge.class, () -> client.download("c", "s", "m", 100));
        assertEquals("企微返回的数据超过大小上限", error.getMessage());
        assertEquals(2, requests.size(), "超限不重试");
    }

    @Test
    void capacityErrorOfTheLimitingReaderIsTooLargeButOtherIOErrorsAreNot() {
        json(TOKEN);
        responses.add(CompletableFuture.failedFuture(
                new ExecutionException(new IOException("body exceeds capacity: 100"))));
        assertThrows(WecomApprovalClient.TooLarge.class, () -> client.download("c", "s", "m", 100));

        responses.add(CompletableFuture.failedFuture(new ExecutionException(new IOException("connection reset"))));
        var error = assertThrows(IllegalArgumentException.class, () -> client.download("c", "s", "m", 100));
        assertFalse(error instanceof WecomApprovalClient.TooLarge);
        assertEquals("企微请求失败，请检查网络或超时", error.getMessage());
    }

    @Test
    void rateLimitAndNetworkFailureDoNotLeakSecretsOrTriggerRetries() {
        json(TOKEN);
        json("{\"errcode\":45009,\"errmsg\":\"private URL\"}");
        reply(429, Map.of(), "");
        responses.add(CompletableFuture.failedFuture(new IOException("private URL")));
        for (int i = 0; i < 3; i++) {
            var error = assertThrows(IllegalArgumentException.class, () -> client.detail("c", "s", "001"));
            assertFalse(error.getMessage().contains("private"));
            assertNull(error.getCause());
            if (i < 2) {
                assertTrue(error.getMessage().contains("频繁"));
            }
        }
        assertEquals(4, requests.size());
    }

    private void json(String body) {
        reply(200, Map.of("Content-Type", List.of("application/json")), body);
    }

    @SuppressWarnings("unchecked")
    private void reply(int status, Map<String, List<String>> headers, String body) {
        HttpResponse<byte[]> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.headers()).thenReturn(HttpHeaders.of(headers, (key, value) -> true));
        when(response.body()).thenReturn(body.getBytes(StandardCharsets.UTF_8));
        responses.add(CompletableFuture.completedFuture(response));
    }

    private JsonNode requestBody(int index) {
        HttpRequest request = requests.get(index);
        assertEquals("POST", request.method());
        var body = HttpResponse.BodySubscribers.ofByteArray();
        request.bodyPublisher().orElseThrow().subscribe(new Flow.Subscriber<ByteBuffer>() {
            public void onSubscribe(Flow.Subscription subscription) { body.onSubscribe(subscription); }
            public void onNext(ByteBuffer item) { body.onNext(List.of(item)); }
            public void onError(Throwable ex) { body.onError(ex); }
            public void onComplete() { body.onComplete(); }
        });
        return mapper.readTree(body.getBody().toCompletableFuture().join());
    }
}
