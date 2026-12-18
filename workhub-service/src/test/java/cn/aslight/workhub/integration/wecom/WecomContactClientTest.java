package cn.aslight.workhub.integration.wecom;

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
import java.util.concurrent.Flow;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WecomContactClientTest {
    private static final String TOKEN = """
            {"errcode":0,"access_token":"token+/=","expires_in":7200}
            """;
    private static final String MATCHED = """
            {"errcode":0,"errmsg":"ok","userid":"zhangsan"}
            """;

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = mock(HttpClient.class);
    private final WecomContactClient client = new WecomContactClient(mapper, http);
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
    void mobileLookupPostsToGetuseridAndReusesTheCachedToken() throws Exception {
        json(TOKEN);
        json(MATCHED);
        json("{\"errcode\":0,\"errmsg\":\"ok\",\"userid\":\"lisi\"}");

        assertEquals("zhangsan", client.useridByMobile("corp", "a&b", "13800138000"));
        assertEquals("lisi", client.useridByMobile("corp", "a&b", "13900139000"));

        assertEquals(3, requests.size());
        assertEquals("/cgi-bin/gettoken", requests.getFirst().uri().getPath());
        assertEquals("corpid=corp&corpsecret=a%26b", requests.getFirst().uri().getRawQuery());
        assertEquals("/cgi-bin/user/getuserid", requests.get(1).uri().getPath());
        assertEquals("access_token=token%2B%2F%3D", requests.get(1).uri().getRawQuery());
        assertEquals(mapper.readTree("{\"mobile\":\"13800138000\"}"), requestBody(1));
        assertEquals(mapper.readTree("{\"mobile\":\"13900139000\"}"), requestBody(2));
    }

    @Test
    void emailLookupSendsMailboxTypeAndBlankUseridMeansNotMatched() throws Exception {
        json(TOKEN);
        json("{\"errcode\":0,\"errmsg\":\"ok\",\"userid\":\"\"}");
        json(MATCHED);

        assertNull(client.useridByEmail("corp", "s", "a@b.com", 1));
        assertEquals("zhangsan", client.useridByEmail("corp", "s", "a@b.com", 2));

        assertEquals("/cgi-bin/user/get_userid_by_email", requests.get(1).uri().getPath());
        assertEquals(mapper.readTree("{\"email\":\"a@b.com\",\"email_type\":1}"), requestBody(1));
        assertEquals(mapper.readTree("{\"email\":\"a@b.com\",\"email_type\":2}"), requestBody(2));
    }

    @Test
    void mobileOrEmailOutsideTheAddressBookIsNotMatchedRatherThanAnError() {
        json(TOKEN);
        json("{\"errcode\":46004,\"errmsg\":\"user not found\"}");
        json("{\"errcode\":46004,\"errmsg\":\"user not found\"}");

        assertNull(client.useridByMobile("corp", "s", "13800138000"));
        assertNull(client.useridByEmail("corp", "s", "a@b.com", 1));

        assertEquals(3, requests.size());
    }

    @Test
    void expiredTokenIsRefreshedOnce() {
        json(TOKEN);
        json("{\"errcode\":42001}");
        json(TOKEN.replace("token+/=", "renewed"));
        json(MATCHED);

        assertEquals("zhangsan", client.useridByMobile("corp", "s", "13800138000"));

        assertEquals(4, requests.size());
        assertEquals("corpid=corp&corpsecret=s", requests.get(2).uri().getRawQuery());
        assertEquals("access_token=renewed", requests.get(3).uri().getRawQuery());
    }

    @Test
    void tokenIsRefreshedOnlyOnceAndProviderDetailsAreNotEchoed() {
        json(TOKEN);
        json("{\"errcode\":40014}");
        json(TOKEN.replace("token+/=", "renewed"));
        json("{\"errcode\":42001,\"errmsg\":\"private\"}");

        var error = assertThrows(IllegalArgumentException.class, () -> client.useridByMobile("corp", "s", "13800138000"));

        assertFalse(error.getMessage().contains("private"));
        assertEquals(4, requests.size());
    }

    @Test
    void errorCodesBecomeAdminFacingMessages() {
        json(TOKEN);
        json("{\"errcode\":40001,\"errmsg\":\"secret\"}");
        json("{\"errcode\":60020}");
        json("{\"errcode\":60011}");
        json("{\"errcode\":48002}");
        json("{\"errcode\":45009,\"errmsg\":\"secret\"}");
        json("{\"errcode\":60111,\"errmsg\":\"secret\"}");
        json("{\"errmsg\":\"no code\"}");

        assertTrue(messageOf("corp", "s").contains("凭据无效"));
        assertTrue(messageOf("corp", "s").contains("可信 IP"));
        assertTrue(messageOf("corp", "s").contains("通讯录查看权限"));
        assertTrue(messageOf("corp", "s").contains("通讯录查看权限"));
        assertTrue(messageOf("corp", "s").contains("频繁"));
        assertTrue(messageOf("corp", "s").contains("60111"));
        assertTrue(messageOf("corp", "s").contains("数据异常"));
    }

    @Test
    void transportFailuresDoNotLeakRequestDetailsOrRetry() {
        json(TOKEN);
        reply(429, Map.of(), "");
        reply(500, Map.of(), "");
        responses.add(CompletableFuture.failedFuture(new IOException("private url")));

        assertTrue(messageOf("corp", "s").contains("频繁"));
        assertEquals("企微请求失败，请稍后重试", messageOf("corp", "s"));
        assertEquals("企微请求失败，请稍后重试", messageOf("corp", "s"));
        assertEquals(4, requests.size());
    }

    @Test
    void changedCredentialFetchesFreshTokenAndBlankCredentialIsRejected() {
        json(TOKEN);
        json(MATCHED);
        json(TOKEN.replace("token+/=", "fresh"));
        json(MATCHED);

        assertEquals("zhangsan", client.useridByMobile("corp", "old", "13800138000"));
        assertTrue(messageOf("corp", " ").contains("未配置"));
        assertEquals("zhangsan", client.useridByMobile("corp", "new", "13800138000"));

        assertEquals(4, requests.size());
        assertEquals("corpid=corp&corpsecret=new", requests.get(2).uri().getRawQuery());
    }

    private String messageOf(String corpId, String secret) {
        var error = assertThrows(IllegalArgumentException.class, () -> client.useridByMobile(corpId, secret, "13800138000"));
        assertFalse(error.getMessage().contains("secret"));
        assertNull(error.getCause());
        return error.getMessage();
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
