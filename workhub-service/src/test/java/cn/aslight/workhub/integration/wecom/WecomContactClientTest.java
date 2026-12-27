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

    @Test
    void directoryCallsFetchDepartmentsAndMembersWithOneToken() {
        json(TOKEN);
        json("""
                {"errcode":0,"errmsg":"ok","department":[
                  {"id":1,"name":"总部","parentid":0,"order":10},
                  {"id":2,"name":"研发","parentid":1,"order":1}]}
                """);
        json("""
                {"errcode":0,"errmsg":"ok","userlist":[
                  {"userid":"zhangsan","name":"张三","department":[1,2],"main_department":2,"position":"工程师","status":1},
                  {"userid":"lisi","name":"李四","department":[3],"position":"","status":5},
                  {"userid":"","name":"没有userid的脏数据"}]}
                """);

        var departments = client.departments("corp", "s");
        var members = client.members("corp", "s");

        assertEquals(List.of(new WecomContactClient.Department(1L, "总部", null, 10),
                new WecomContactClient.Department(2L, "研发", 1L, 1)), departments);
        assertEquals(2, members.size());
        assertEquals(new WecomContactClient.Member("zhangsan", "张三", "工程师", 1, 2L, List.of(1L, 2L)), members.get(0));
        assertTrue(members.get(0).employed());
        assertFalse(members.get(1).employed(), "退出企业的成员不算在职");
        assertNull(members.get(1).position(), "空串的职务归一成 null");
        assertNull(members.get(1).mainDepartmentId());
        assertEquals(3, requests.size(), "取令牌一次，拉部门和成员各一次");
        assertEquals("/cgi-bin/department/list", requests.get(1).uri().getPath());
        assertEquals("access_token=token%2B%2F%3D&id=1", requests.get(1).uri().getRawQuery());
        assertEquals("/cgi-bin/user/list", requests.get(2).uri().getPath());
        assertEquals("access_token=token%2B%2F%3D&department_id=1&fetch_child=1", requests.get(2).uri().getRawQuery());
    }

    @Test
    void loginCodeBecomesUseridAndOpenidOnlyMeansOutOfScope() {
        json(TOKEN);
        json("{\"errcode\":0,\"errmsg\":\"ok\",\"userid\":\"zhangsan\"}");
        json("{\"errcode\":0,\"errmsg\":\"ok\",\"openid\":\"OPENID\"}");
        json("{\"errcode\":40029,\"errmsg\":\"invalid code\"}");

        assertEquals("zhangsan", client.useridByLoginCode("corp", "s", "CODE+/="));
        assertNull(client.useridByLoginCode("corp", "s", "outside"), "不在应用范围的人只有 openid");
        assertTrue(messageOf("corp", "s").contains("登录凭证无效"));
        assertEquals("/cgi-bin/auth/getuserinfo", requests.get(1).uri().getPath());
        assertEquals("access_token=token%2B%2F%3D&code=CODE%2B%2F%3D", requests.get(1).uri().getRawQuery());
    }

    @Test
    void directoryWithoutPermissionNamesTheAdminAction() {
        json(TOKEN);
        json("{\"errcode\":48002,\"errmsg\":\"api forbidden, hint: secret\"}");

        var error = assertThrows(IllegalArgumentException.class, () -> client.departments("corp", "s"));

        assertTrue(error.getMessage().contains("通讯录查看权限"));
        assertFalse(error.getMessage().contains("secret"));
    }

    @Test
    void departmentIdsAloneOrEmptyNamesMustNotOverwriteTheDirectory() {
        json(TOKEN);
        for (String data : List.of(
                "{\"errcode\":0,\"department_id\":[{\"id\":2,\"parentid\":1}]}",
                "{\"errcode\":0,\"department\":[]}",
                "{\"errcode\":0,\"department\":[{\"id\":2,\"parentid\":1}]}",
                "{\"errcode\":0,\"department\":[{\"id\":0,\"name\":\"研发\"}]}")) {
            json(data);
            assertThrows(IllegalArgumentException.class, () -> client.departments("corp", "s"));
        }
    }

    @Test
    void directoryResponseWithoutExpectedArrayIsRejected() {
        json(TOKEN);
        json("{\"errcode\":0,\"errmsg\":\"ok\"}");
        json("{\"errcode\":0,\"errmsg\":\"ok\",\"userlist\":{}}");

        assertTrue(assertThrows(IllegalArgumentException.class, () -> client.departments("corp", "s")).getMessage().contains("数据异常"));
        assertTrue(assertThrows(IllegalArgumentException.class, () -> client.members("corp", "s")).getMessage().contains("数据异常"),
                "返回结构变了不能当成零人，否则会被当成全员离开");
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
