package cn.aslight.workhub.service.test;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * REQ-e28a2785 T-23：TestHub 只读客户端——地址校验、登录、分页读列表、登出。
 * 凭据不进 URL、不进异常信息；分页里的 next 换了主机就不跟。
 */
class TestHubClientTest {
    private static final String BASE = "http://testhub.internal:8000";
    private static final String CASES_PATH = "/api/ai-all-in-one/generated-cases/";

    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = mock(HttpClient.class);
    private final TestHubClient client = new TestHubClient(mapper, http);
    private final List<HttpRequest> requests = new ArrayList<>();
    /** 按调用顺序要给的应答；放一个 IOException 表示这次调用连不上。 */
    private final Queue<Object> replies = new ArrayDeque<>();

    @BeforeEach
    void stubNetwork() throws Exception {
        when(http.send(any(HttpRequest.class), any())).thenAnswer(invocation -> {
            HttpRequest request = invocation.getArgument(0);
            requests.add(request);
            Object next = replies.remove();
            if (next instanceof IOException failure) throw failure;
            return next;
        });
    }

    private void reply(int status, String body) {
        HttpResponse<byte[]> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.body()).thenReturn(body.getBytes(StandardCharsets.UTF_8));
        replies.add(response);
    }

    @Test
    void baseUrlMustBePlainHttpOrHttps() {
        assertEquals(URI.create("http://10.10.12.140:8000/"), TestHubClient.base("http://10.10.12.140:8000"));
        assertEquals(URI.create("https://testhub/b/"), TestHubClient.base(" https://testhub/b/// "));

        for (String bad : List.of("ftp://testhub/", "http://user:secret@testhub/", "http://testhub/?x=1", "http://testhub/#top",
                "testhub", "http://", "")) {
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () -> TestHubClient.base(bad), "应拒绝：" + bad);
            assertTrue(ex.getMessage().startsWith("TestHub 地址"), "拒绝理由是固定文案");
            assertFalse(ex.getMessage().contains("secret"), "报错里不能带地址里嵌的凭据");
        }
        verifyNoInteractions(http);
    }

    @Test
    void loginPostsCredentialsInTheBodyAndNeverEchoesThem() throws Exception {
        reply(200, "{\"access\":\"access-1\",\"refresh\":\"refresh-1\"}");

        TestHubClient.Session session = client.login(TestHubClient.base(BASE), "admin", "s3cret!");

        assertEquals("access-1", session.accessToken());
        assertEquals("refresh-1", session.refreshToken());
        HttpRequest request = requests.get(0);
        assertEquals("POST", request.method());
        assertEquals(URI.create(BASE + "/api/auth/login/"), request.uri(), "凭据不在地址里");
        assertTrue(request.headers().firstValue("Content-Type").orElse("").contains("json"));
        assertFalse(request.headers().firstValue("Authorization").isPresent());

        reply(401, "{\"detail\":\"账号或密码不对 s3cret!\"}");
        IllegalArgumentException rejected = assertThrows(IllegalArgumentException.class,
                () -> client.login(TestHubClient.base(BASE), "admin", "s3cret!"));
        assertEquals("TestHub 登录失败，请检查地址、账号和密码", rejected.getMessage(), "不把对方返回的原文带出来");

        reply(200, "{\"detail\":\"ok\"}");
        assertThrows(IllegalArgumentException.class, () -> client.login(TestHubClient.base(BASE), "admin", "s3cret!"));

        replies.add(new IOException("Connection refused: admin/s3cret!"));
        IllegalArgumentException offline = assertThrows(IllegalArgumentException.class,
                () -> client.login(TestHubClient.base(BASE), "admin", "s3cret!"));
        assertEquals("连不上 TestHub，请检查地址和网络", offline.getMessage());

        reply(200, "not json");
        IllegalArgumentException broken = assertThrows(IllegalArgumentException.class,
                () -> client.login(TestHubClient.base(BASE), "admin", "s3cret!"));
        assertEquals("TestHub 返回的数据不是预期的格式", broken.getMessage());
    }

    @Test
    void generatedCasesFollowPaginationOnTheSameHostAndReadFieldsLeniently() throws Exception {
        String page1 = """
                {"count":3,"next":"http://testhub.internal:8000%s?page_size=100&page=2","results":[
                  {"id":1,"title":"登录","preconditions":"已开通","steps":[{"step_number":2,"action":"点登录","expected":"进首页"},{"step_number":1,"action":"输密码","expected":"无提示"}],
                   "expected_result":"进入首页","data_requirements":"一个账号","priority":"紧急","case_type":"功能"},
                  {"title":"没有编号的坏数据"}]}
                """.formatted(CASES_PATH);
        String page2 = """
                {"next":null,"results":[
                  {"id":7,"title":"退款","steps":[],"expectedResult":"退款成功","priority":"high","test_type":"api",
                   "data_requirements":[{"name":"account","type":"string","description":"有权限的测试账号"},
                                        {"name":"partner_bill","type":"业务数据","description":"一笔可用的账单"}]},
                  {"id":8,"title":"文字形式","dataRequirements":"一个账号"}]}
                """;
        reply(200, page1);
        reply(200, page2);

        List<TestHubClient.RawCase> cases = client.generatedCases(TestHubClient.base(BASE), "access-1", "7");

        assertEquals(3, cases.size(), "没有编号的那条不算");
        TestHubClient.RawCase first = cases.get(0);
        assertEquals(1L, first.id());
        assertEquals("紧急", first.priority());
        assertEquals("功能", first.caseType());
        assertEquals("一个账号", first.dataRequirements(), "本来就是文字的原样保留");
        assertEquals(2, first.steps().size());
        assertEquals("输密码", first.steps().get(0).action(), "步骤按序号重排");
        TestHubClient.RawCase second = cases.get(1);
        assertEquals("退款", second.title());
        assertEquals("api", second.caseType(), "驼峰和下划线的字段名都认");
        // TestHub 真实返回里测试数据要求是对象数组：拼成每行一条，不能悄悄读成空
        assertEquals("- account（string）：有权限的测试账号\n- partner_bill（业务数据）：一笔可用的账单", second.dataRequirements());
        assertEquals("一个账号", cases.get(2).dataRequirements(), "驼峰的字段名也认");

        // 数组里的每一项不是都齐全：字符串项原样，只有说明或只有名字的也能读
        assertEquals("- 造数\n- name（int）\n- 只有说明\n- x：系统造数", TestHubClient.dataRequirements(mapper.readTree(
                "{\"data_requirements\":[\"造数\",{\"name\":\"name\",\"type\":\"int\"},{\"description\":\"只有说明\"},"
                        + "{\"name\":\"x\",\"source\":\"系统造数\"},17]}")));
        assertNull(TestHubClient.dataRequirements(mapper.readTree("{\"data_requirements\":[17]}")));
        assertNull(TestHubClient.dataRequirements(mapper.readTree("{\"id\":1}")));

        HttpRequest firstRequest = requests.get(0);
        assertEquals("GET", firstRequest.method());
        assertEquals(BASE + CASES_PATH + "?page_size=100&page=1&project=7", firstRequest.uri().toString());
        assertEquals("Bearer access-1", firstRequest.headers().firstValue("Authorization").orElse(""));
        assertEquals(BASE + CASES_PATH + "?page_size=100&page=2", requests.get(1).uri().toString());
    }

    @Test
    void aNextPageOnAnotherHostIsNotFollowedSoTheTokenStaysHome() throws Exception {
        String page1 = "{\"next\":\"http://evil.example%s?page=2\",\"results\":[{\"id\":1,\"title\":\"一\"}]}".formatted(CASES_PATH);
        reply(200, page1);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> client.generatedCases(TestHubClient.base(BASE), "access-1", ""));

        assertEquals("TestHub 返回的数据不是预期的格式", ex.getMessage());
        assertEquals(1, requests.size(), "没有向陌生的主机发请求");
    }

    @Test
    void logoutIsBestEffortAndSkippedWithoutAToken() throws Exception {
        client.logout(TestHubClient.base(BASE), null);
        verifyNoInteractions(http);

        replies.add(new IOException("gone"));
        assertDoesNotThrow(() -> client.logout(TestHubClient.base(BASE), "refresh-1"));
        assertEquals(BASE + "/api/auth/logout/", requests.get(0).uri().toString());
    }
}
